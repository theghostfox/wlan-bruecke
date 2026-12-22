package de.wlanbruecke.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** percent bezieht sich auf alle Dateien zusammen; null, wenn die Größe unbekannt ist. */
data class UploadProgress(
    val current: Int,
    val total: Int,
    val currentFile: String,
    val percent: Int?,
    val waitingForPc: Boolean = false
)

data class UploadSummary(val success: Int, val total: Int, val error: String?)

/**
 * Lädt Dateien als Vordergrunddienst hoch, damit die Übertragung weiterläuft, wenn die
 * App geschlossen wird. Bricht die Verbindung ab, wird die Datei erneut gesendet.
 */
class UploadService : Service() {
    private class Batch(val uris: List<Uri>, val session: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = BridgeClient()
    private val queue = ArrayDeque<Batch>()
    private lateinit var config: BridgeConfig
    private lateinit var finder: PcFinder
    private lateinit var notifications: NotificationManager
    private var worker: Job? = null
    private var lastStartId = 0
    private var lastNotifiedAt = 0L

    override fun onCreate() {
        super.onCreate()
        config = BridgeConfig(this)
        finder = PcFinder(this, config, client)
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Übertragungen zum PC", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Auch der Abbruch zählt: stopSelf(id) wirkt nur mit der neuesten Id.
        synchronized(queue) { lastStartId = startId }
        if (intent?.action == ACTION_CANCEL) {
            cancelAll()
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this,
            NOTIF_ID_PROGRESS,
            progressNotification(_progress.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val clip = intent?.clipData
        val uris = List(clip?.itemCount ?: 0) { clip!!.getItemAt(it).uri }
        synchronized(queue) {
            if (uris.isNotEmpty()) {
                queue += Batch(uris, intent?.getStringExtra(EXTRA_SESSION).orEmpty())
            }
            if (worker?.isActive != true) startWorker()
        }
        return START_NOT_STICKY
    }

    /** Android 15 begrenzt solche Dienste auf 6 Stunden pro Tag und verlangt dann das Ende. */
    override fun onTimeout(startId: Int, fgsType: Int) = cancelAll()

    override fun onDestroy() {
        cancelAll()
        scope.cancel()
        super.onDestroy()
    }

    private fun cancelAll() {
        synchronized(queue) {
            queue.clear()
            worker?.cancel()
        }
        client.cancelUploads()
        // Läuft kein Upload, räumt niemand sonst den Dienst ab.
        if (worker == null) stopSelf()
    }

    /** Nur mit gehaltenem queue-Lock aufrufen. */
    private fun startWorker() {
        val job = scope.launch { processQueue() }
        worker = job
        job.invokeOnCompletion { onWorkerDone(job) }
    }

    private fun onWorkerDone(job: Job) = synchronized(queue) {
        if (worker !== job) return@synchronized // Ein neuer Auftrag hat schon übernommen.
        worker = null
        _progress.value = null
        if (queue.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(lastStartId)
        } else {
            startWorker()
        }
    }

    private suspend fun processQueue() {
        val wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wlanbruecke:upload")
        wakeLock.setReferenceCounted(false)
        try {
            while (true) {
                val batch = synchronized(queue) { queue.removeFirstOrNull() } ?: break
                wakeLock.acquire(WAKE_LOCK_MS)
                finish(upload(batch))
            }
        } finally {
            wakeLock.release()
        }
    }

    private suspend fun upload(batch: Batch): UploadSummary {
        val total = batch.uris.size
        var success = 0
        var lastError: String? = null

        batch.uris.forEachIndexed { index, uri ->
            uploadWithRetry(uri, batch.session, index, total)
                .onSuccess { success++ }
                .onFailure { lastError = it.message ?: "Unbekannter Fehler" }
        }
        if (success > 0) config.pairing?.let { client.endSession(it, batch.session, success) }
        return UploadSummary(success, total, lastError)
    }

    private suspend fun uploadWithRetry(
        uri: Uri,
        session: String,
        index: Int,
        total: Int
    ): Result<UploadResult> {
        // Bleibt über alle Versuche gleich, damit der PC keine Duplikate anlegt.
        val uploadId = UUID.randomUUID().toString()
        val file = client.describe(this, uri)
        val base = UploadProgress(index + 1, total, file.name, percent = index * 100 / total)
        val waits = RETRY_DELAYS_MS.iterator()

        while (true) {
            val pc = config.pairing
                ?: return Result.failure(IllegalStateException("Nicht mehr gekoppelt"))
            publish(base)
            val result = client.uploadFile(this, pc, file, session, uploadId) { sent ->
                val percent = if (file.size > 0) {
                    ((index + (sent.toDouble() / file.size).coerceAtMost(1.0)) * 100 / total).toInt()
                } else null
                publish(base.copy(percent = percent))
            }
            coroutineContext.ensureActive()

            val error = result.exceptionOrNull() ?: return result
            if (!BridgeClient.isRetryable(error) || !waits.hasNext()) return result
            publish(base.copy(waitingForPc = true))
            val waitMs = waits.next()
            if (finder.relocate(pc) == null) delay(waitMs)
        }
    }

    private fun publish(progress: UploadProgress) {
        if (_progress.value == progress) return
        val stateChanged = _progress.value?.copy(percent = null) != progress.copy(percent = null)
        _progress.value = progress
        // Android verwirft zu häufige Aktualisierungen von Benachrichtigungen.
        val now = SystemClock.elapsedRealtime()
        if (stateChanged || now - lastNotifiedAt > 1_000) {
            lastNotifiedAt = now
            notifications.notify(NOTIF_ID_PROGRESS, progressNotification(progress))
        }
    }

    private fun finish(summary: UploadSummary) {
        _summary.value = summary
        if (BridgeBackgroundService.isAppInForeground) return
        val title = if (summary.success == summary.total) "Übertragung fertig" else "Übertragung unvollständig"
        val text = "${summary.success} von ${summary.total} Datei(en) an PC übertragen." +
            summary.error?.let { " $it" }.orEmpty()
        notifications.notify(
            NOTIF_ID_RESULT,
            baseNotification(title, text)
                .setAutoCancel(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .build()
        )
    }

    private fun progressNotification(progress: UploadProgress?): Notification {
        val title = progress?.let { "Sende ${it.current} von ${it.total}" } ?: "Übertragung an PC"
        val text = if (progress?.waitingForPc == true) "Warte auf PC…" else progress?.currentFile.orEmpty()
        val cancel = PendingIntent.getService(
            this,
            301,
            Intent(this, UploadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return baseNotification(title, text)
            .setOngoing(true)
            .setProgress(100, progress?.percent ?: 0, progress?.percent == null)
            .addAction(0, "Abbrechen", cancel)
            .build()
    }

    private fun baseNotification(title: String, text: String): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            this,
            300,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
    }

    companion object {
        private const val CHANNEL = "bridge_upload_channel"
        private const val NOTIF_ID_PROGRESS = 1003
        private const val NOTIF_ID_RESULT = 1004
        private const val ACTION_CANCEL = "de.wlanbruecke.app.action.CANCEL_UPLOAD"
        private const val EXTRA_SESSION = "session"
        private const val WAKE_LOCK_MS = 60 * 60 * 1000L
        private val RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)

        private val _progress = MutableStateFlow<UploadProgress?>(null)
        val progress: StateFlow<UploadProgress?> = _progress.asStateFlow()

        private val _summary = MutableStateFlow<UploadSummary?>(null)
        val summary: StateFlow<UploadSummary?> = _summary.asStateFlow()

        fun consumeSummary() {
            _summary.value = null
        }

        fun start(context: Context, uris: List<Uri>, session: String) {
            val intent = Intent(context, UploadService::class.java)
                .putExtra(EXTRA_SESSION, session)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri(null, uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            try {
                // Übergibt das Leserecht an den Dienst, es überlebt so die Activity.
                ContextCompat.startForegroundService(context, intent)
            } catch (_: SecurityException) {
                // Manche Apps erlauben keine Weitergabe. Dann klappt es, solange die App offen ist.
                intent.flags = 0
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, UploadService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
