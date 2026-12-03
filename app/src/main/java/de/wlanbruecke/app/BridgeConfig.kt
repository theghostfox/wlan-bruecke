package de.wlanbruecke.app

import android.content.Context
import android.net.Uri

data class PairingData(
    val baseUrl: String,
    val token: String
)

class BridgeConfig(context: Context) {
    private val prefs = context.getSharedPreferences("wlan_bruecke_prefs", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BASE_URL, normalizeBaseUrl(value)).apply()

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value.trim()).apply()

    var lastSession: String
        get() = prefs.getString(KEY_LAST_SESSION, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SESSION, value).apply()

    var autoAck: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ACK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ACK, value).apply()

    var backgroundServiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_BG_SERVICE, false)
        set(value) = prefs.edit().putBoolean(KEY_BG_SERVICE, value).apply()

    val isPaired: Boolean
        get() = baseUrl.isNotBlank() && token.isNotBlank()

    fun savePairing(data: PairingData) {
        prefs.edit()
            .putString(KEY_BASE_URL, normalizeBaseUrl(data.baseUrl))
            .putString(KEY_TOKEN, data.token.trim())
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

        fun normalizeBaseUrl(raw: String): String {
            var trimmed = raw.trim().trimEnd('/')
            if (trimmed.isNotEmpty() && !trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                trimmed = "http://$trimmed"
            }
            return trimmed
        }

        fun parsePairingUrl(raw: String): PairingData? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return null
            val uri = Uri.parse(cleaned)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val token = uri.getQueryParameter("token")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            return PairingData(
                baseUrl = "$scheme://$host$portPart",
                token = token
            )
        }
    }
}
