package de.wlanbruecke.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class EventConnectionTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(Dispatchers.IO)
    private val serverSockets = LinkedBlockingQueue<WebSocket>()
    private val events = LinkedBlockingQueue<String>()

    @Volatile
    private var newAddress: PairingData? = null

    private val connection = EventConnection(
        client = BridgeClient(),
        deviceName = "Test-Handy",
        scope = scope,
        firstRetryMs = 100,
        maxRetryMs = 400,
        relocate = { newAddress },
        onConnected = { events += "connected" },
        onOutboxUpdated = { events += "outbox" },
        onDisconnected = { events += "disconnected" }
    )

    @After
    fun tearDown() {
        connection.stop()
        scope.cancel()
    }

    private fun acceptSocket() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets += webSocket
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
    }

    private fun pc(token: String = "t") = PairingData(server.url("/").toString().trimEnd('/'), token)
    private fun nextEvent() = events.poll(5, TimeUnit.SECONDS)

    @Test
    fun `server shutdown is noticed at once and connection returns`() {
        acceptSocket()
        acceptSocket()
        connection.start(pc())
        assertEquals("connected", nextEvent())

        serverSockets.poll(5, TimeUnit.SECONDS)!!.close(1012, null)
        assertEquals("disconnected", nextEvent())
        assertEquals("connected", nextEvent())

        serverSockets.poll(5, TimeUnit.SECONDS)!!.send("""{"event":"outbox_updated"}""")
        assertEquals("outbox", nextEvent())
    }

    @Test
    fun `switching the pc does not lose or duplicate the connection`() {
        repeat(3) { acceptSocket() }
        connection.start(pc("alt"))
        assertEquals("connected", nextEvent())
        connection.start(pc("neu"))
        assertEquals("connected", nextEvent())

        assertNull("Alte Verbindung darf nichts auslösen", events.poll(1, TimeUnit.SECONDS))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `pc is found again at a new address`() {
        acceptSocket()
        newAddress = pc()
        connection.start(PairingData("http://127.0.0.1:1", "t"))
        assertEquals("disconnected", nextEvent())
        assertEquals("connected", nextEvent())
    }

    @Test
    fun `stop ends retries`() {
        server.enqueue(MockResponse().setResponseCode(403))
        connection.start(pc())
        assertEquals("disconnected", nextEvent())
        connection.stop()
        assertNull(events.poll(1, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)
        assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
    }
}
