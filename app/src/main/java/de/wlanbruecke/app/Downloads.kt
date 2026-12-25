package de.wlanbruecke.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DownloadState(
    val progress: TransferProgress? = null,
    val busyIds: Set<String> = emptySet()
)

/**
 * Holt Dateien vom PC und speichert sie auf dem Handy, eine nach der anderen.
 *
 * Gilt für den ganzen Prozess, weil sowohl die App als auch der Hintergrund-Empfang
 * Aufträge geben und dieselbe Datei nicht doppelt laden dürfen. Damit Android den
 * Prozess nicht beendet, läuft daneben immer ein Vordergrunddienst: der
 * Hintergrund-Empfang selbst oder, bei geöffneter App gestartet, [DownloadService].
 */
object Downloads {
    private class Order(val item: OutboxItem, val automatic: Boolean)

    private val RETRY_MANUAL_MS = listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)

    private const val MAX_AUTOMATIC_FAILURES = 3

    // Kurz: Kommt der PC wieder, stößt der Hintergrund-Empfang ohnehin alles neu an.
    private val RETRY_AUTOMATIC_MS = listOf(2_000L, 5_000L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = BridgeClient()
    private val queue = ArrayDeque<Order>()
    private val automaticFailures = HashMap<String, Int>()
    private var worker: Job? = null
    private var finished = 0
    private var total = 0

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private val _summary = MutableStateFlow<TransferSummary?>(null)
    val summary: StateFlow<TransferSummary?> = _summary.asStateFlow()

    fun consumeSummary() {
        _summary.value = null
    }

    fun enqueue(context: Context, items: List<OutboxItem>, automatic: Boolean) {
        val app = context.applicationContext
        synchronized(queue) {
            val fresh = items.filter {
                it.kind != "text" && it.id !in _state.value.busyIds &&
                    // Was dauerhaft scheitert, etwa bei vollem Speicher, nicht endlos versuchen.
                    !(automatic && (automaticFailures[it.version] ?: 0) >= MAX_AUTOMATIC_FAILURES)
            }
            if (fresh.isEmpty()) return
            fresh.forEach { queue += Order(it, automatic) }
            total += fresh.size
            _state.update { it.copy(busyIds = it.busyIds + fresh.map { item -> item.id }) }
            if (worker == null) startWorker(app)
        }
        if (BridgeBackgroundService.isAppInForeground) DownloadService.start(app)
    }

    fun cancel() {
        synchronized(queue) {
            queue.clear()
            worker?.cancel()
        }
        client.cancelCalls(BridgeClient.TAG_DOWNLOAD)
    }

    /** Nur mit gehaltenem queue-Lock aufrufen. */
    private fun startWorker(app: Context) {
        val job = scope.launch { run(app) }
        worker = job
        job.invokeOnCompletion {
            synchronized(queue) {
                finished = 0
                total = queue.size
                worker = null
                _state.value = DownloadState(busyIds = queue.map { it.item.id }.toSet())
                TransferNotifications(app).remove(TransferNotifications.DOWNLOAD)
                if (queue.isNotEmpty()) startWorker(app)
            }
        }
    }

    private suspend fun run(app: Context) {
        val config = BridgeConfig(app)
        val finder = PcFinder(app, config, client)
        val notifications = TransferNotifications(app)
        val saved = mutableListOf<String>()
        var failed = 0
        var lastError: String? = null

        while (true) {
            val order = synchronized(queue) { queue.removeFirstOrNull() } ?: break
            val result = save(app, config, finder, notifications, order)
            result.getOrNull()?.let { saved += it }
            synchronized(queue) { finished++ }
            _state.update { it.copy(busyIds = it.busyIds - order.item.id) }

            val error = result.exceptionOrNull() ?: continue
            if (order.automatic && error is BridgeException) countFailure(order.item, error)
            if (!BridgeClient.isRetryable(error)) {
                failed++
                lastError = error.message
                continue
            }
            // PC ist weg. Automatisches kommt von selbst wieder und braucht keine Meldung.
            val given = synchronized(queue) { (queue + order).also { queue.clear() } }
            val manual = given.count { !it.automatic }
            if (manual > 0) {
                failed += manual
                lastError = error.message
            }
            break
        }
        finish(
            notifications,
            TransferSummary(saved.size, saved.size + failed, lastError, saved.firstOrNull().orEmpty())
        )
    }

    /** Verbindungsabbrüche zählen nicht mit, die gehen von selbst vorbei. */
    private fun countFailure(item: OutboxItem, error: BridgeException) = synchronized(queue) {
        val before = automaticFailures[item.version] ?: 0
        automaticFailures[item.version] = if (error.retryable) before + 1 else MAX_AUTOMATIC_FAILURES
    }

    /** Liefert den Speicherort, oder null, wenn die Datei schon früher gespeichert wurde. */
    private suspend fun save(
        app: Context,
        config: BridgeConfig,
        finder: PcFinder,
        notifications: TransferNotifications,
        order: Order
    ): Result<String?> {
        val item = order.item
        val alreadySaved = order.automatic && config.wasSaved(item.version)
        val waits = (if (order.automatic) RETRY_AUTOMATIC_MS else RETRY_MANUAL_MS).iterator()

        while (true) {
            val pc = config.pairing
                ?: return Result.failure(IllegalStateException("Nicht mehr gekoppelt"))
            val base = progressFor(item)
            publish(app, notifications, base)
            val result: Result<String?> = if (alreadySaved) {
                Result.success(null)
            } else {
                client.downloadOutboxStream(pc, item.id, BridgeClient.TAG_DOWNLOAD) { stream ->
                    MediaSaver.saveStream(app, item, ProgressStream(stream) { done ->
                        val percent = TransferProgress.percentOf(base.current - 1, base.total, done, item.size)
                        publish(app, notifications, base.copy(percent = percent))
                    })
                }
            }
            currentCoroutineContext().ensureActive()

            val error = result.exceptionOrNull()
            if (error == null) {
                if (!alreadySaved) config.rememberSaved(item.version)
                // Wer automatisch speichert, muss abhaken, sonst käme die Datei immer wieder.
                if (config.autoAck || config.autoSave) client.ackOutbox(pc, item.id)
                return result
            }
            if (!BridgeClient.isRetryable(error) || !waits.hasNext()) return result
            publish(app, notifications, base.copy(waitingForPc = true))
            val waitMs = waits.next()
            if (finder.relocate(pc) == null) delay(waitMs)
        }
    }

    private fun progressFor(item: OutboxItem): TransferProgress = synchronized(queue) {
        TransferProgress(finished + 1, total, item.name, percent = finished * 100 / total.coerceAtLeast(1))
    }

    private fun publish(app: Context, notifications: TransferNotifications, progress: TransferProgress) {
        val previous = _state.value.progress
        if (previous == progress) return
        _state.update { it.copy(progress = progress) }
        notifications.update(TransferNotifications.DOWNLOAD, force = progress.isNewStep(previous)) {
            notification(app, notifications, progress)
        }
    }

    fun notification(app: Context, notifications: TransferNotifications, progress: TransferProgress?) =
        notifications.progress(
            id = TransferNotifications.DOWNLOAD,
            title = progress?.let { "Empfange ${it.current} von ${it.total}" } ?: "Übertragung vom PC",
            text = progress?.notificationText.orEmpty(),
            percent = progress?.percent,
            cancel = PendingIntent.getService(
                app,
                302,
                Intent(app, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )

    private fun finish(notifications: TransferNotifications, summary: TransferSummary) {
        if (summary.total == 0) return
        _summary.value = summary
        if (BridgeBackgroundService.isAppInForeground) return
        notifications.result(
            TransferNotifications.DOWNLOAD_RESULT,
            title = when {
                summary.error != null -> "Download unvollständig"
                summary.success == 1 -> "Datei vom PC gespeichert"
                else -> "${summary.success} Dateien vom PC gespeichert"
            },
            text = summary.error ?: if (summary.success == 1) summary.detail else "z. B. ${summary.detail}",
            openTab = 1
        )
    }
}
