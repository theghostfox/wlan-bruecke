package de.wlanbruecke.app

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedTlsTest {
    private val certificate = HeldCertificate.Builder().commonName("WLAN-Bruecke").build()
    private val server = MockWebServer().apply {
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        useHttps(tls.sslSocketFactory(), false)
        enqueue(MockResponse().setBody("""{"device":"PC","outbox_count":3}"""))
    }

    @After
    fun tearDown() = server.shutdown()

    private fun ping(fingerprint: String) =
        BridgeClient().ping(PairingData("https://127.0.0.1:${server.port}", "geheim", fingerprint))

    @Test
    fun `paired certificate is accepted`() {
        val fingerprint = PinnedTrustManager.fingerprintOf(certificate.certificate)
        assertEquals(PingResult("PC", 3), ping(fingerprint).getOrThrow())
    }

    @Test
    fun `other device never sees the token`() {
        val other = HeldCertificate.Builder().commonName("WLAN-Bruecke").build()
        val result = ping(PinnedTrustManager.fingerprintOf(other.certificate))
        assertTrue(BridgeClient.isRetryable(result.exceptionOrNull()!!))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `missing fingerprint does not mean trust`() {
        assertTrue(ping("").isFailure)
        assertEquals(0, server.requestCount)
    }
}
