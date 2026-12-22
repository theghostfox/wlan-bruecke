package de.wlanbruecke.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeConfigTest {
    @Test
    fun `address gets scheme and default port`() {
        assertEquals("http://192.168.178.20:8765", BridgeConfig.normalizeBaseUrl(" 192.168.178.20 "))
        assertEquals("http://mein-pc:9000", BridgeConfig.normalizeBaseUrl("mein-pc:9000/"))
        assertEquals("https://pc.example", BridgeConfig.normalizeBaseUrl("https://pc.example/"))
    }

    @Test
    fun `invalid address is rejected instead of crashing later`() {
        listOf("", "mein pc", "http://", "192.168.178.20:99999").forEach {
            assertNull(it, BridgeConfig.normalizeBaseUrl(it))
        }
    }

    @Test
    fun `pairing link is parsed`() {
        assertEquals(
            PairingData("http://192.168.178.20:8765", "a_b-c"),
            BridgeConfig.parsePairingUrl(" http://192.168.178.20:8765/?token=a_b-c\n")
        )
        listOf("", "WIFI:S:x;;", "http://192.168.178.20:8765/", "http://x/?token=").forEach {
            assertNull(it, BridgeConfig.parsePairingUrl(it))
        }
    }
}
