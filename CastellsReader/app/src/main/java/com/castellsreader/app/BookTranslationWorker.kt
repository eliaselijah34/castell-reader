package com.castellsreader.app

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

object TranslationScheduler {
    private fun name(bookId: String) = "translate_$bookId"

    /** Arranca (o continúa) la traducción de un libro. Con [replace] cancela la ejecución en curso. */
    fun enqueue(context: Context, bookId: String, replace: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<BookTranslationWorker>()
            .setInputData(workDataOf(BookTranslationWorker.KEY_BOOK_ID to bookId))
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            name(bookId),
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun cancel(context: Context, bookId: String) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(name(bookId))
    }
}

/**
 * Traduce un libro entero, capítulo a capítulo, en segundo plano.
 * La cola vive en la base de datos: se empieza por el capítulo que el usuario está leyendo y se continúa
 * hacia delante (después, desde el principio). Si el worker se interrumpe, el siguiente retoma lo que falte.
 */
class BookTranslationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0)

    private fun notificationId() = 4000 + (inputData.getString(KEY_BOOK_ID).orEmpty().hashCode() and 0x3FF)

    private fun ensureChannel() {
        NotificationManagerCompat.from(applicationContext).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Traducción de libros")
                .build()
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        applicationContext, 0,
        Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun foregroundInfo(done: Int, total: Int): ForegroundInfo {
        ensureChannel()
        val text = if (total > 0) "Capítulo $done de $total traducido" else "Preparando la traducción…"
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Castell's Reader · traduciendo")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(total, done, total == 0)
            .setContentIntent(openAppIntent())
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(notificationId(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId(), notification)
        }
    }

    private suspend fun showProgress(done: Int, total: Int) {
        try {
            setForeground(foregroundInfo(done, total))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sin permiso de notificaciones o con restricciones de segundo plano se sigue trabajando igualmente.
        }
    }

    private fun notifyFinished(title: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            ensureChannel()
            val n = NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Traducción terminada")
                .setContentText(title)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build()
            NotificationManagerCompat.from(applicationContext).notify(notificationId() + 1024, n)
        } catch (e: SecurityException) {
            // sin permiso de notificaciones: no pasa nada
        }
    }

    override suspend fun doWork(): Result {
        val bookId = inputData.getString(KEY_BOOK_ID) ?: return Result.failure()
        val dao = ReaderDatabase.get(applicationContext).readerDao()
        val book = dao.getBook(bookId) ?: return Result.success()

        dao.resetWorking(bookId) // restos de una ejecución anterior interrumpida
        showProgress(0, 0)

        val translator = try {
            OfflineTranslator(book.sourceLanguage, book.targetLanguage)
        } catch (e: IllegalArgumentException) {
            dao.setError(bookId, e.message ?: "Idiomas no compatibles.")
            return Result.failure()
        }

        try {
            val wifiOnly = Prefs.wifiOnly(applicationContext)
            try {
                val needed = setOf(book.sourceLanguage, book.targetLanguage) + (if ("en" in setOf(book.sourceLanguage, book.targetLanguage)) emptySet() else setOf("en"))
                val missing = needed - (try { ModelManager.downloaded() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptySet() })
                if (missing.isNotEmpty()) {
                    val blocker = NetworkCheck.downloadBlocker(applicationContext, wifiOnly)
                    if (blocker != null) {
                        dao.setError(bookId, "Falta descargar el modelo de idioma. $blocker Después pulsa «Reintentar».")
                        return Result.failure()
                    }
                }
                withTimeout(DOWNLOAD_TIMEOUT_MS) { translator.ensureModel(wifiOnly) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dao.setError(
                    bookId,
                    "No se pudo descargar el modelo de idioma. Conéctate a Internet (la descarga solo se hace una vez) y pulsa «Reintentar»."
                )
                return Result.failure()
            }
            dao.setError(bookId, null)

            val total = dao.totalCount(bookId)
            while (true) {
                currentCoroutineContext().ensureActive()
                val current = dao.getBook(bookId) ?: return Result.success() // libro borrado
                if (current.sourceLanguage != book.sourceLanguage || current.targetLanguage != book.targetLanguage) {
                    return Result.success() // idiomas cambiados: otro worker se encarga
                }
                val id = dao.nextPendingFrom(bookId, current.priorityIndex)
                    ?: dao.nextPendingAny(bookId)
                    ?: break
                if (dao.markWorking(id) == 0) continue
                val chapter = dao.getChapterById(id) ?: continue

                try {
                    val title = translator.translateTitle(chapter.title)
                    val text = translator.translateText(chapter.originalText)
                    dao.saveTranslation(id, title, text, book.sourceLanguage, book.targetLanguage)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    dao.resetWorking(bookId)
                    dao.setError(bookId, "Error al traducir «${chapter.title}»: ${e.message ?: "fallo desconocido"}. Pulsa «Reintentar».")
                    return Result.failure()
                }
                showProgress(total - dao.remainingCount(bookId), total)
            }
            notifyFinished(book.title)
            return Result.success()
        } finally {
            translator.close()
            withContext(NonCancellable) {
                // Si los idiomas cambiaron, otro worker ya reinició la cola: no se toca su trabajo.
                val b = dao.getBook(bookId)
                if (b != null && b.sourceLanguage == book.sourceLanguage && b.targetLanguage == book.targetLanguage) {
                    dao.resetWorking(bookId)
                }
            }
        }
    }

    companion object {
        const val KEY_BOOK_ID = "book_id"
        private const val CHANNEL = "translation"
        private const val DOWNLOAD_TIMEOUT_MS = 30L * 60 * 1000
    }
}
