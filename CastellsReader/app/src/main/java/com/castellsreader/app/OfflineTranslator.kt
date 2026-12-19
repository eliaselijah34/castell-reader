package com.castellsreader.app

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await

object NetworkCheck {
    /** Devuelve un mensaje si ahora mismo no se puede descargar un modelo (sin red, o sin Wi‑Fi cuando se exige), o null si se puede. */
    fun downloadBlocker(context: Context, wifiOnly: Boolean): String? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return "No hay conexión a Internet."
        }
        if (wifiOnly && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            return "Conéctate a una red Wi‑Fi o desactiva «Descargar solo con Wi‑Fi» en Ajustes."
        }
        return null
    }
}

object Prefs {
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("castells_reader", Context.MODE_PRIVATE)
    fun wifiOnly(c: Context): Boolean = sp(c).getBoolean("wifi_only", true)
    fun setWifiOnly(c: Context, v: Boolean) = sp(c).edit().putBoolean("wifi_only", v).apply()
}

/** Traductor local basado en ML Kit. Tras descargar el modelo funciona sin Internet. */
class OfflineTranslator(source: String, target: String) {
    private val translator: Translator

    init {
        val src = TranslateLanguage.fromLanguageTag(source)
            ?: throw IllegalArgumentException("Idioma de origen no compatible: $source")
        val tgt = TranslateLanguage.fromLanguageTag(target)
            ?: throw IllegalArgumentException("Idioma de destino no compatible: $target")
        if (src == tgt) throw IllegalArgumentException("El idioma de origen y de destino son el mismo.")
        translator = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
        )
    }

    /** Descarga los modelos necesarios si faltan (única parte que requiere conexión). */
    suspend fun ensureModel(wifiOnly: Boolean) {
        val cond = DownloadConditions.Builder().apply { if (wifiOnly) requireWifi() }.build()
        translator.downloadModelIfNeeded(cond).await()
    }

    suspend fun translateTitle(title: String): String =
        if (title.any { it.isLetter() }) translator.translate(title).await() else title

    /** Traduce párrafo a párrafo (los párrafos se separan por línea en blanco) conservando la estructura. */
    suspend fun translateText(text: String): String {
        val out = ArrayList<String>()
        var consecutiveFailures = 0
        for (paragraph in text.split("\n\n")) {
            currentCoroutineContext().ensureActive()
            val p = paragraph.trim()
            if (p.isEmpty()) continue
            if (p.none { it.isLetter() }) { // "* * *", números sueltos, separadores…
                out.add(p)
                continue
            }
            val pieces = TextProcessing.packSentences(p, MAX_PIECE)
            val translated = ArrayList<String>(pieces.size)
            for (piece in pieces) {
                try {
                    translated.add(translator.translate(piece).await())
                    consecutiveFailures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Un fragmento aislado que falla se deja en el idioma original; si fallan varios seguidos, es un fallo real.
                    consecutiveFailures++
                    if (consecutiveFailures >= 3) throw e
                    translated.add(piece)
                }
            }
            out.add(translated.joinToString(" "))
        }
        return out.joinToString("\n\n")
    }

    fun close() = translator.close()

    companion object {
        private const val MAX_PIECE = 1800
    }
}

/** Gestión de los modelos de idioma descargados en el dispositivo. */
object ModelManager {
    private val mgr get() = RemoteModelManager.getInstance()

    fun allLanguages(): List<String> = TranslateLanguage.getAllLanguages()

    suspend fun downloaded(): Set<String> =
        mgr.getDownloadedModels(TranslateRemoteModel::class.java).await().map { it.language }.toSet()

    suspend fun download(code: String, wifiOnly: Boolean) {
        val model = TranslateRemoteModel.Builder(code).build()
        val cond = DownloadConditions.Builder().apply { if (wifiOnly) requireWifi() }.build()
        mgr.download(model, cond).await()
    }

    suspend fun delete(code: String) {
        mgr.deleteDownloadedModel(TranslateRemoteModel.Builder(code).build()).await()
    }

    fun displayName(code: String): String {
        val loc = Locale.forLanguageTag(code)
        return loc.getDisplayLanguage(Locale.forLanguageTag("es")).replaceFirstChar { it.uppercase() }.ifBlank { code }
    }
}

object LanguageDetector {
    /** Devuelve un código soportado por la traducción, o null si no se pudo determinar. */
    suspend fun detect(sample: String): String? {
        if (sample.length < 40) return null
        val client = LanguageIdentification.getClient()
        return try {
            val code = client.identifyLanguage(sample.take(1500)).await()
            if (code == "und") null else TranslateLanguage.fromLanguageTag(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } finally {
            client.close()
        }
    }
}
