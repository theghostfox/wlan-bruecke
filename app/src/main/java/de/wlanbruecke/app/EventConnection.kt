package de.wlanbruecke.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * Hält die Live-Verbindung zum PC offen und verbindet nach Abbrüchen neu, mit
 * wachsendem Abstand, damit ein ausgeschalteter PC nicht dauerhaft Akku kostet.
 *
 * Meldungen eines bereits ersetzten Sockets werden ignoriert. Sonst würde das
 * verspätete "geschlossen" der alten Verbindung die neue verwerfen.
 *
 * Vor jedem neuen Versuch sucht relocate den PC unter einer neuen Adresse; null heißt,
 * es bleibt bei der alten.
 */
class EventConnection(
    private val client: BridgeClient,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val firstRetryMs: Long,
    private val maxRetryMs: Long,
    private val relocate: suspend (PairingData) -> PairingData? = { null },
    private val onConnected: () -> Unit,
    private val onOutboxUpdated: () -> Unit,
    private val onDisconnected: () -> Unit
) {
    private var pc: PairingData? = null
    private var socket: WebSocket? = null
    private var retryJob: Job? = null
    private var nextRetryMs = firstRetryMs

    /** Verbindet sofort; eine bestehende Verbindung zum selben PC bleibt unverändert. */
    @Synchronized
    fun start(target: PairingData) {
        if (socket != null && pc == target) return
        stop()
        pc = target
        nextRetryMs = firstRetryMs
        connect(target)
    }

    @Synchronized
    fun stop() {
        pc = null
        retryJob?.cancel()
        retryJob = null
        socket?.close(NORMAL_CLOSURE, null)
        socket = null
    }

    private fun connect(target: PairingData) {
        socket = client.openEventSocket(target, deviceName, Listener())
    }

    @Synchronized
    private fun retryAfterDelay() {
        val target = pc ?: return
        val waitMs = nextRetryMs
        nextRetryMs = (nextRetryMs * 2).coerceAtMost(maxRetryMs)
        retryJob = scope.launch {
            val moved = relocate(target)
            if (moved == null) delay(waitMs)
            synchronized(this@EventConnection) {
                if (pc !== target || socket != null) return@launch
                val next = moved ?: target
                pc = next
                connect(next)
            }
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@EventConnection) {
                if (webSocket !== socket) return
                nextRetryMs = firstRetryMs
            }
            onConnected()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching { JSONObject(text).optString("event") }.getOrNull()
            if (event == "outbox_updated") onOutboxUpdated()
        }

        // Ohne diese Antwort bemerkt OkHttp das Beenden des PC-Programms erst
        // beim nächsten Ping, also bis zu 50 Sekunden später.
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
            handleClosed(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = handleClosed(webSocket)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            handleClosed(webSocket)

        private fun handleClosed(webSocket: WebSocket) {
            synchronized(this@EventConnection) {
                if (webSocket !== socket) return
                socket = null
            }
            onDisconnected()
            retryAfterDelay()
        }
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
    }
}
