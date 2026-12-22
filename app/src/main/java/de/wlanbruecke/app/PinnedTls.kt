package de.wlanbruecke.app

import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Akzeptiert ausschließlich das Zertifikat, dessen Fingerabdruck im QR-Code stand.
 *
 * Der PC hat ein selbst signiertes Zertifikat ohne öffentliche Prüfstelle. Name und
 * IP-Adresse spielen deshalb keine Rolle, der Fingerabdruck dafür umso mehr: Unter
 * derselben Adresse kann in einem fremden WLAN ein anderes Gerät antworten. Die
 * Verbindung bricht dann ab, bevor das Token gesendet wird.
 */
class PinnedTrustManager(private val fingerprint: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val certificate = chain?.firstOrNull() ?: throw CertificateException("Kein Zertifikat")
        if (fingerprintOf(certificate) != fingerprint) {
            throw CertificateException("Zertifikat gehört nicht zum gekoppelten PC")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Nicht vorgesehen")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        fun fingerprintOf(certificate: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }
    }
}

fun OkHttpClient.pinnedTo(fingerprint: String): OkHttpClient {
    val trustManager = PinnedTrustManager(fingerprint)
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(trustManager), SecureRandom())
    return newBuilder()
        .sslSocketFactory(context.socketFactory, trustManager)
        .hostnameVerifier { _, _ -> true } // Der Fingerabdruck ist bereits eindeutig.
        .build()
}
