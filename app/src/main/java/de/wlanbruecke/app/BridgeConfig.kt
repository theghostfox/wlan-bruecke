package de.wlanbruecke.app

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class PairingData(
    val baseUrl: String,
    val token: String
)

class BridgeConfig(context: Context) {
    private val prefs = context.getSharedPreferences("wlan_bruecke_prefs", Context.MODE_PRIVATE)

    val baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, "") ?: ""

    val token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""

    var lastSession: String
        get() = prefs.getString(KEY_LAST_SESSION, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SESSION, value).apply()

    var autoAck: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ACK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ACK, value).apply()

    var backgroundServiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_BG_SERVICE, false)
        set(value) = prefs.edit().putBoolean(KEY_BG_SERVICE, value).apply()

    /** Der gekoppelte PC oder null. */
    val pairing: PairingData?
        get() = PairingData(baseUrl, token).takeIf { it.baseUrl.isNotBlank() && it.token.isNotBlank() }

    val isPaired: Boolean
        get() = pairing != null

    fun savePairing(data: PairingData) {
        prefs.edit()
            .putString(KEY_BASE_URL, data.baseUrl)
            .putString(KEY_TOKEN, data.token)
            .apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_TOKEN)
            .putBoolean(KEY_BG_SERVICE, false)
            .apply()
    }

    companion object {
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_LAST_SESSION = "last_session"
        private const val KEY_AUTO_ACK = "auto_ack"
        private const val KEY_BG_SERVICE = "bg_service_enabled"

        private const val DEFAULT_PORT = 8765

        /**
         * Prüft und vereinheitlicht eine eingegebene PC-Adresse; null, wenn ungültig.
         * Bei "192.168.178.20" werden http:// und der Standard-Port ergänzt.
         */
        fun normalizeBaseUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            val full = when {
                trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                Regex(":\\d+$").containsMatchIn(trimmed) -> "http://$trimmed"
                else -> "http://$trimmed:$DEFAULT_PORT"
            }
            val url = full.toHttpUrlOrNull() ?: return null
            return url.newBuilder().encodedPath("/").query(null).fragment(null).build()
                .toString().trimEnd('/')
        }

        fun parsePairingUrl(raw: String): PairingData? {
            val token = raw.trim().toHttpUrlOrNull()?.queryParameter("token")?.trim()
            if (token.isNullOrEmpty()) return null
            return normalizeBaseUrl(raw)?.let { PairingData(it, token) }
        }
    }
}
