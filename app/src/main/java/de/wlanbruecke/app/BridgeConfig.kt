package de.wlanbruecke.app

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** fingerprint ist leer, wenn der PC mit "https": false läuft. */
data class PairingData(
    val baseUrl: String,
    val token: String,
    val fingerprint: String = ""
)

class BridgeConfig(context: Context) {
    private val prefs = context.getSharedPreferences("wlan_bruecke_prefs", Context.MODE_PRIVATE)

    val baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, "") ?: ""

    var lastSession: String
        get() = prefs.getString(KEY_LAST_SESSION, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SESSION, value).apply()

    var autoAck: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ACK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ACK, value).apply()

    var backgroundServiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_BG_SERVICE, false)
        set(value) = prefs.edit().putBoolean(KEY_BG_SERVICE, value).apply()

    var askedForNotifications: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, value).apply()

    /** Der gekoppelte PC oder null. */
    val pairing: PairingData?
        get() = PairingData(
            baseUrl = baseUrl,
            token = prefs.getString(KEY_TOKEN, "") ?: "",
            fingerprint = prefs.getString(KEY_FINGERPRINT, "") ?: ""
        ).takeIf { it.baseUrl.isNotBlank() && it.token.isNotBlank() }

    val isPaired: Boolean
        get() = pairing != null

    fun savePairing(data: PairingData) {
        prefs.edit()
            .putString(KEY_BASE_URL, data.baseUrl)
            .putString(KEY_TOKEN, data.token)
            .putString(KEY_FINGERPRINT, data.fingerprint)
            .apply()
    }

    /** Übernimmt eine neue Adresse, falls inzwischen nicht neu gekoppelt wurde. */
    fun updateAddress(from: PairingData, to: PairingData) {
        if (pairing == from) savePairing(to)
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_TOKEN)
            .remove(KEY_FINGERPRINT)
            .putBoolean(KEY_BG_SERVICE, false)
            .apply()
    }

    companion object {
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_FINGERPRINT = "fingerprint"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        private const val KEY_LAST_SESSION = "last_session"
        private const val KEY_AUTO_ACK = "auto_ack"
        private const val KEY_BG_SERVICE = "bg_service_enabled"

        private const val DEFAULT_PORT = 8765

        /**
         * Prüft und vereinheitlicht eine eingegebene PC-Adresse; null, wenn ungültig.
         * Bei "192.168.178.20" werden https:// und der Standard-Port ergänzt.
         */
        fun normalizeBaseUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            val full = when {
                trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                Regex(":\\d+$").containsMatchIn(trimmed) -> "https://$trimmed"
                else -> "https://$trimmed:$DEFAULT_PORT"
            }
            val url = full.toHttpUrlOrNull() ?: return null
            return url.newBuilder().encodedPath("/").query(null).fragment(null).build()
                .toString().trimEnd('/')
        }

        /**
         * Kopplung mit neuer Adresse oder null, wenn sie ungültig ist. Die Verschlüsselung
         * bleibt, wie sie war: Auch ein eingetipptes "http://" darf sie nicht abschalten.
         */
        fun withAddress(pc: PairingData, raw: String): PairingData? {
            val scheme = if (pc.fingerprint.isEmpty()) "http" else "https"
            val withoutScheme = raw.trim().removePrefix("http://").removePrefix("https://")
            val address = normalizeBaseUrl(withoutScheme) ?: return null
            return pc.copy(baseUrl = address.replaceFirst("https", scheme))
        }

        fun parsePairingUrl(raw: String): PairingData? {
            val url = raw.trim().toHttpUrlOrNull() ?: return null
            val token = url.queryParameter("token")?.trim().orEmpty()
            val fingerprint = url.queryParameter("fp")?.trim().orEmpty()
            // https ohne Fingerabdruck könnte die App nie als "ihren" PC erkennen.
            if (token.isEmpty() || (url.isHttps && fingerprint.isEmpty())) return null
            return normalizeBaseUrl(raw)?.let { PairingData(it, token, fingerprint) }
        }
    }
}
