package com.castellsreader.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private val dao by lazy { ReaderDatabase.get(this).readerDao() }

    private var pageReady = false
    private var lastLibraryJson = "[]"
    private var statusJob: Job? = null

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importUri(uri)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF10141A.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportZoom(false)
            settings.textZoom = 100
            if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                WebView.setWebContentsDebuggingEnabled(true)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    assetLoader.shouldInterceptRequest(request.url)

                // La app es local: no se permite navegar a ninguna otra página.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

                @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    recreate()
                    return true
                }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF10141A.toInt())
            addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(window.CastellsReader && CastellsReader.back()) === true") { handled ->
                    if (handled != "true") finish()
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        // Biblioteca en vivo: cualquier cambio en la base de datos (progreso de traducción incluido) se refleja en la interfaz.
        lifecycleScope.launch {
            dao.observeSummaries().collect { list ->
                val arr = JSONArray()
                list.forEach { b ->
                    arr.put(
                        JSONObject()
                            .put("id", b.id).put("title", b.title)
                            .put("src", b.sourceLanguage).put("tgt", b.targetLanguage)
                            .put("last", b.lastChapter).put("total", b.total).put("done", b.done)
                            .put("error", b.error ?: JSONObject.NULL)
                    )
                }
                lastLibraryJson = arr.toString()
                if (pageReady) call("onLibrary", lastLibraryJson)
            }
        }
        // Retoma traducciones que quedaron a medias (reinicio del teléfono, proceso cerrado…).
        lifecycleScope.launch {
            dao.booksNeedingWork().forEach { TranslationScheduler.enqueue(this@MainActivity, it) }
        }
    }

    // ---------------------------------------------------------------- utilidades JS

    private fun call(fn: String, jsonArgs: String) {
        val safe = jsonArgs.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        runOnUiThread {
            if (!isDestroyed) webView.evaluateJavascript("window.CastellsReader && CastellsReader.$fn($safe);", null)
        }
    }

    private fun toast(message: String) = call("onToast", JSONObject.quote(message))

    // ---------------------------------------------------------------- importación

    private fun importUri(uri: Uri) {
        lifecycleScope.launch {
            call("onImportState", JSONObject().put("state", "working").toString())
            try {
                val bookId = withContext(Dispatchers.IO) { doImport(uri) }
                call("onImportState", JSONObject().put("state", "done").put("id", bookId).toString())
                requestNotificationPermissionOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                call("onImportState", JSONObject().put("state", "error").put("message", "El libro es demasiado grande para este dispositivo.").toString())
            } catch (e: Exception) {
                call("onImportState", JSONObject().put("state", "error").put("message", e.message ?: "No se pudo importar el archivo.").toString())
            }
        }
    }

    private suspend fun doImport(uri: Uri): String {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "Libro"
        val bytes = contentResolver.openInputStream(uri)?.use { readLimited(it) }
            ?: throw IOException("No se pudo abrir el archivo.")
        val parsed = BookImporter.parse(bytes, name)

        // Detección del idioma con un fragmento del interior del libro (evita portadas y licencias).
        val longest = parsed.chapters.take(5).maxByOrNull { it.text.length }?.text.orEmpty()
        val sample = if (longest.length > 2500) longest.substring(500, 2000) else longest
        val src = LanguageDetector.detect(sample) ?: "en"
        val tgt = if (src == "es") "en" else "es"

        val id = UUID.randomUUID().toString()
        dao.insertBook(
            ReaderBook(id = id, title = parsed.title.take(200), sourceLanguage = src, targetLanguage = tgt),
            parsed.chapters.mapIndexed { i, c ->
                ReaderChapter(bookId = id, chapterIndex = i, title = c.title, originalText = c.text)
            }
        )
        TranslationScheduler.enqueue(this, id)
        return id
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_BOOK_BYTES) throw IllegalArgumentException("El archivo supera los 40 MB.")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val sp = getSharedPreferences("castells_reader", MODE_PRIVATE)
            if (!sp.getBoolean("asked_notifications", false)) {
                sp.edit().putBoolean("asked_notifications", true).apply()
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // ---------------------------------------------------------------- libro abierto

    private suspend fun openBookInternal(id: String) {
        val book = dao.getBook(id) ?: return
        dao.touch(id, System.currentTimeMillis())
        val chapters = JSONArray()
        dao.getChapterHeads(id).forEach { h ->
            chapters.put(JSONArray().put(h.chapterIndex).put(h.title).put(h.translatedTitle ?: JSONObject.NULL).put(h.status))
        }
        call(
            "onBookOpened",
            JSONObject()
                .put("id", book.id).put("title", book.title)
                .put("src", book.sourceLanguage).put("tgt", book.targetLanguage)
                .put("last", book.lastChapter)
                .put("error", book.error ?: JSONObject.NULL)
                .put("chapters", chapters)
                .toString()
        )
        // Estado de cada capítulo en vivo mientras el libro está abierto.
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            combine(dao.observeStatuses(id), dao.observeError(id)) { st, err -> st to err }.collect { (st, err) ->
                val arr = JSONArray()
                st.forEach { arr.put(it.status) }
                call("onStatuses", "${JSONObject.quote(id)}, $arr, ${if (err == null) "null" else JSONObject.quote(err)}")
            }
        }
        if (book.error == null && dao.pendingCount(id) > 0) TranslationScheduler.enqueue(this, id)
    }

    private suspend fun sendChapter(bookId: String, index: Int) {
        val c = dao.getChapter(bookId, index) ?: return
        call(
            "onChapter",
            JSONObject()
                .put("bookId", bookId).put("index", index)
                .put("title", c.title).put("translatedTitle", c.translatedTitle ?: JSONObject.NULL)
                .put("original", c.originalText).put("translated", c.translatedText ?: JSONObject.NULL)
                .put("status", c.status)
                .toString()
        )
    }

    private suspend fun sendSettings() {
        val downloaded = try { ModelManager.downloaded() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptySet() }
        val langs = JSONArray()
        ModelManager.allLanguages()
            .map { it to ModelManager.displayName(it) }
            .sortedBy { it.second }
            .forEach { (code, name) ->
                langs.put(JSONObject().put("code", code).put("name", name).put("downloaded", code in downloaded))
            }
        call("onSettings", JSONObject().put("wifiOnly", Prefs.wifiOnly(this)).put("languages", langs).toString())
    }

    // ---------------------------------------------------------------- puente JS → nativo

    inner class AndroidBridge {
        @JavascriptInterface
        fun ready() {
            runOnUiThread {
                pageReady = true
                call("onLibrary", lastLibraryJson)
                lifecycleScope.launch { sendSettings() }
            }
        }

        @JavascriptInterface
        fun pickBook() {
            runOnUiThread { pickFile.launch(arrayOf("text/plain", "application/epub+zip", "application/octet-stream")) }
        }

        @JavascriptInterface
        fun openBook(id: String) { lifecycleScope.launch { openBookInternal(id) } }

        @JavascriptInterface
        fun closeBook() { runOnUiThread { statusJob?.cancel(); statusJob = null } }

        @JavascriptInterface
        fun getChapter(id: String, index: Int) { lifecycleScope.launch { sendChapter(id, index) } }

        @JavascriptInterface
        fun prioritize(id: String, index: Int) { lifecycleScope.launch { dao.setPriority(id, index) } }

        @JavascriptInterface
        fun saveProgress(id: String, index: Int) {
            lifecycleScope.launch { dao.setProgress(id, index, System.currentTimeMillis()) }
        }

        @JavascriptInterface
        fun deleteBook(id: String) {
            lifecycleScope.launch {
                TranslationScheduler.cancel(this@MainActivity, id)
                dao.deleteBook(id)
            }
        }

        @JavascriptInterface
        fun setBookLanguages(id: String, src: String, tgt: String) {
            lifecycleScope.launch {
                if (src == tgt) {
                    toast("Elige un idioma de origen distinto al de destino.")
                    return@launch
                }
                dao.changeLanguages(id, src, tgt)
                TranslationScheduler.enqueue(this@MainActivity, id, replace = true)
                openBookInternal(id)
            }
        }

        @JavascriptInterface
        fun retry(id: String) {
            lifecycleScope.launch {
                dao.setError(id, null)
                TranslationScheduler.enqueue(this@MainActivity, id)
            }
        }

        @JavascriptInterface
        fun getSettings() { lifecycleScope.launch { sendSettings() } }

        @JavascriptInterface
        fun setWifiOnly(value: Boolean) { Prefs.setWifiOnly(this@MainActivity, value) }

        @JavascriptInterface
        fun downloadModel(code: String) {
            lifecycleScope.launch {
                val blocked = NetworkCheck.downloadBlocker(this@MainActivity, Prefs.wifiOnly(this@MainActivity))
                if (blocked != null) {
                    call("onModelState", "${JSONObject.quote(code)}, \"error\", ${JSONObject.quote(blocked)}")
                    return@launch
                }
                call("onModelState", "${JSONObject.quote(code)}, \"downloading\", null")
                try {
                    ModelManager.download(code, Prefs.wifiOnly(this@MainActivity))
                    call("onModelState", "${JSONObject.quote(code)}, \"ready\", null")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    call("onModelState", "${JSONObject.quote(code)}, \"error\", ${JSONObject.quote(e.message ?: "Fallo en la descarga")}")
                }
            }
        }

        @JavascriptInterface
        fun deleteModel(code: String) {
            lifecycleScope.launch {
                try {
                    ModelManager.delete(code)
                    call("onModelState", "${JSONObject.quote(code)}, \"deleted\", null")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    call("onModelState", "${JSONObject.quote(code)}, \"error\", ${JSONObject.quote(e.message ?: "No se pudo borrar")}")
                }
            }
        }
    }

    override fun onDestroy() {
        statusJob?.cancel()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.removeJavascriptInterface("AndroidBridge")
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val MAX_BOOK_BYTES = 40L * 1024 * 1024
    }
}
