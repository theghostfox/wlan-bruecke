package de.wlanbruecke.app

import android.content.Context
import android.os.Build
import android.provider.Settings
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** fingerprint ist leer, wenn der PC mit "https": false läuft. */
data class PairingData(
    val baseUrl: String,
    val token: String,
    val fingerprint: String = ""
)

class BridgeConfig(private val context: Context) {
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

    /** Dateien vom PC ohne Antippen speichern. */
    var autoSave: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SAVE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SAVE, value).apply()

    /** Name dieses Handys am PC. Bleibt fest, denn der Sicherungsordner heißt danach. */
    val deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null) ?: readDeviceName().also {
            prefs.edit().putString(KEY_DEVICE_NAME, it).apply()
        }

    private fun readDeviceName(): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?.trim()?.take(40)?.ifBlank { null } ?: Build.MODEL

    // --- Foto-Sicherung ---

    var backupEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKUP, false)
        set(value) = prefs.edit().putBoolean(KEY_BACKUP, value).apply()

    var backupVideos: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_VIDEOS, true)
        set(value) = prefs.edit().putBoolean(KEY_BACKUP_VIDEOS, value).apply()

    /** Auch Screenshots, WhatsApp-Bilder usw., nicht nur die Kamera. */
    var backupAllAlbums: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_ALL_ALBUMS, false)
        set(value) = prefs.edit().putBoolean(KEY_BACKUP_ALL_ALBUMS, value).apply()

    /** Unix-Zeit in Sekunden; nur später hinzugekommene Aufnahmen. 0 heißt: alle. */
    var backupSince: Long
        get() = prefs.getLong(KEY_BACKUP_SINCE, 0)
        set(value) = prefs.edit().putLong(KEY_BACKUP_SINCE, value).apply()

    /** Kennung der Sicherung am PC, zu der die Merkliste auf dem Handy gehört. */
    var backupId: String
        get() = prefs.getString(KEY_BACKUP_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BACKUP_ID, value).apply()

    var lastBackupAt: Long
        get() = prefs.getLong(KEY_LAST_BACKUP, 0)
        set(value) = prefs.edit().putLong(KEY_LAST_BACKUP, value).apply()

    /** Ob der Hintergrunddienst gebraucht wird, egal wofür. */
    val needsService: Boolean
        get() = isPaired && (backgroundServiceEnabled || backupEnabled)

    // --- Schon gespeicherte Dateien ---

    fun wasSaved(version: String): Boolean = version in savedVersions()

    fun rememberSaved(version: String) {
        val versions = (savedVersions() - version + version).takeLast(MAX_SAVED)
        prefs.edit().putString(KEY_SAVED, versions.joinToString("\n")).apply()
    }

    private fun savedVersions(): List<String> =
        prefs.getString(KEY_SAVED, "").orEmpty().split("\n").filter { it.isNotEmpty() }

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
            .putBoolean(KEY_BACKUP, false)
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

        private const val KEY_AUTO_SAVE = "auto_save"
        private const val KEY_SAVED = "saved_versions"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_BACKUP = "backup_enabled"
        private const val KEY_BACKUP_VIDEOS = "backup_videos"
        private const val KEY_BACKUP_ALL_ALBUMS = "backup_all_albums"
        private const val KEY_BACKUP_SINCE = "backup_since"
        private const val KEY_BACKUP_ID = "backup_id"
        private const val KEY_LAST_BACKUP = "last_backup"
        private const val MAX_SAVED = 500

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
