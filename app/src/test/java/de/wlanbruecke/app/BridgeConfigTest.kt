package de.wlanbruecke.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeConfigTest {
    @Test
    fun `address gets scheme and default port`() {
        assertEquals("https://192.168.178.20:8765", BridgeConfig.normalizeBaseUrl(" 192.168.178.20 "))
        assertEquals("https://mein-pc:9000", BridgeConfig.normalizeBaseUrl("mein-pc:9000/"))
        assertEquals("https://pc.example", BridgeConfig.normalizeBaseUrl("https://pc.example/"))
    }

    @Test
    fun `invalid address is rejected instead of crashing later`() {
        listOf("", "mein pc", "http://", "192.168.178.20:99999").forEach {
            assertNull(it, BridgeConfig.normalizeBaseUrl(it))
        }
    }

    @Test
    fun `typed address never switches encryption off`() {
        val secure = PairingData("https://10.0.0.1:8765", "t", "fp")
        listOf("10.0.0.2", "http://10.0.0.2", "https://10.0.0.2:8765/").forEach {
            assertEquals(it, secure.copy(baseUrl = "https://10.0.0.2:8765"), BridgeConfig.withAddress(secure, it))
        }
        val plain = PairingData("http://10.0.0.1:8765", "t")
        assertEquals(plain.copy(baseUrl = "http://10.0.0.2:8765"), BridgeConfig.withAddress(plain, "10.0.0.2"))
        assertNull(BridgeConfig.withAddress(secure, "a b"))
    }

    @Test
    fun `pairing link is parsed`() {
        assertEquals(
            PairingData("https://192.168.178.20:8765", "a_b-c", "F-_1"),
            BridgeConfig.parsePairingUrl(" https://192.168.178.20:8765/?token=a_b-c&fp=F-_1\n")
        )
        assertEquals(
            PairingData("http://192.168.178.20:8765", "t"),
            BridgeConfig.parsePairingUrl("http://192.168.178.20:8765/?token=t")
        )
        listOf("", "WIFI:S:x;;", "http://192.168.178.20:8765/", "http://x/?token=", "https://x/?token=t").forEach {
            assertNull(it, BridgeConfig.parsePairingUrl(it))
        }
    }
}
