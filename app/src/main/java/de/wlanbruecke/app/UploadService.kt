package de.wlanbruecke.app

import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Lädt Dateien als Vordergrunddienst hoch, damit die Übertragung weiterläuft, wenn die
 * App geschlossen wird. Bricht die Verbindung ab, wird die Datei erneut gesendet.
 */
class UploadService : Service() {
    private class Batch(val uris: List<Uri>, val tree: Uri?, val session: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = BridgeClient()
    private val queue = ArrayDeque<Batch>()
    private lateinit var config: BridgeConfig
    private lateinit var finder: PcFinder
    private lateinit var notifications: TransferNotifications
    private var worker: Job? = null
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        config = BridgeConfig(this)
        finder = PcFinder(this, config, client)
        notifications = TransferNotifications(this)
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
            TransferNotifications.UPLOAD,
            progressNotification(_progress.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val clip = intent?.clipData
        val uris = List(clip?.itemCount ?: 0) { clip!!.getItemAt(it).uri }
        synchronized(queue) {
            if (uris.isNotEmpty() || intent?.data != null) {
                queue += Batch(uris, intent?.data, intent?.getStringExtra(EXTRA_SESSION).orEmpty())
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
        client.cancelCalls(BridgeClient.TAG_UPLOAD)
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
                try {
                    finish(upload(batch))
                } finally {
                    batch.tree?.let { releaseFolder(this, it) }
                }
            }
        } finally {
            wakeLock.release()
        }
    }

    private suspend fun upload(batch: Batch): TransferSummary {
        val files = runCatching {
            batch.tree?.let { FolderReader.list(this, it) } ?: batch.uris.map { client.describe(this, it) }
        }.getOrElse { return TransferSummary(0, 1, "Ordner nicht lesbar: ${it.message}") }
        if (files.isEmpty()) return TransferSummary(0, 0, "Der Ordner ist leer.")

        var success = 0
        var lastError: String? = null
        for ((index, file) in files.withIndex()) {
            val error = uploadWithRetry(file, batch.session, index, files.size).exceptionOrNull()
            if (error == null) {
                success++
                continue
            }
            lastError = error.message ?: "Unbekannter Fehler"
            // Bleibt der PC weg, hätte jede weitere Datei dieselbe lange Wartezeit.
            if (BridgeClient.isRetryable(error)) break
        }
        if (success > 0) config.pairing?.let { client.endSession(it, batch.session, success) }
        return TransferSummary(success, files.size, lastError)
    }

    private suspend fun uploadWithRetry(
        file: LocalFile,
        session: String,
        index: Int,
        total: Int
    ): Result<UploadResult> {
        // Bleibt über alle Versuche gleich, damit der PC keine Duplikate anlegt.
        val fields = UploadFields(session = session, uploadId = UUID.randomUUID().toString())
        val base = TransferProgress(index + 1, total, file.name, percent = index * 100 / total)
        val waits = RETRY_DELAYS_MS.iterator()

        while (true) {
            val pc = config.pairing
                ?: return Result.failure(IllegalStateException("Nicht mehr gekoppelt"))
            publish(base)
            val result = client.uploadFile(this, pc, file, fields) { sent ->
                publish(base.copy(percent = TransferProgress.percentOf(index, total, sent, file.size)))
            }
            currentCoroutineContext().ensureActive()

            val error = result.exceptionOrNull() ?: return result
            if (!BridgeClient.isRetryable(error) || !waits.hasNext()) return result
            publish(base.copy(waitingForPc = true))
            val waitMs = waits.next()
            if (finder.relocate(pc) == null) delay(waitMs)
        }
    }

    private fun publish(progress: TransferProgress) {
        val previous = _progress.value
        if (previous == progress) return
        _progress.value = progress
        notifications.update(TransferNotifications.UPLOAD, force = progress.isNewStep(previous)) {
            progressNotification(progress)
        }
    }

    private fun finish(summary: TransferSummary) {
        _summary.value = summary
        if (BridgeBackgroundService.isAppInForeground) return
        notifications.result(
            TransferNotifications.UPLOAD_RESULT,
            title = if (summary.error == null) "Übertragung fertig" else "Übertragung unvollständig",
            text = "${summary.success} von ${summary.total} Datei(en) an PC übertragen." +
                summary.error?.let { " $it" }.orEmpty(),
            openTab = 0
        )
    }

    private fun progressNotification(progress: TransferProgress?) = notifications.progress(
        id = TransferNotifications.UPLOAD,
        title = progress?.let { "Sende ${it.current} von ${it.total}" } ?: "Übertragung an PC",
        text = progress?.notificationText.orEmpty(),
        percent = progress?.percent,
        cancel = PendingIntent.getService(
            this,
            301,
            Intent(this, UploadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    )

    companion object {
        private const val ACTION_CANCEL = "de.wlanbruecke.app.action.CANCEL_UPLOAD"
        private const val EXTRA_SESSION = "session"
        private const val WAKE_LOCK_MS = 60 * 60 * 1000L
        private val RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)

        private val _progress = MutableStateFlow<TransferProgress?>(null)
        val progress: StateFlow<TransferProgress?> = _progress.asStateFlow()

        private val _summary = MutableStateFlow<TransferSummary?>(null)
        val summary: StateFlow<TransferSummary?> = _summary.asStateFlow()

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

        /** Lädt einen Ordner aus der Ordnerauswahl hoch, seine Struktur bleibt erhalten. */
        fun startFolder(context: Context, tree: Uri, session: String) {
            // Das Leserecht dauerhaft übernehmen; releaseFolder() gibt es am Ende zurück.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            ContextCompat.startForegroundService(
                context,
                Intent(context, UploadService::class.java)
                    .setData(tree)
                    .putExtra(EXTRA_SESSION, session)
            )
        }

        private fun releaseFolder(context: Context, tree: Uri) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, UploadService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
