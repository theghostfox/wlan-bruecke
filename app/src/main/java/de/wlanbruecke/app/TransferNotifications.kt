package de.wlanbruecke.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat

/** Gemeinsame Benachrichtigungen für Upload, Download und Foto-Sicherung. */
class TransferNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var lastProgressAt = 0L

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Übertragungen", NotificationManager.IMPORTANCE_LOW)
        )
    }

    /** percent null zeigt einen Balken ohne festen Stand. */
    fun progress(
        id: Int,
        title: String,
        text: String,
        percent: Int?,
        cancel: PendingIntent? = null
    ): Notification = base(id, title, text, openTab = null)
        .setOngoing(true)
        .setProgress(100, percent ?: 0, percent == null)
        .apply { if (cancel != null) addAction(0, "Abbrechen", cancel) }
        .build()

    /** Aktualisiert höchstens einmal pro Sekunde; mehr verwirft Android ohnehin. */
    fun update(id: Int, force: Boolean, build: () -> Notification) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressAt < 1_000) return
        lastProgressAt = now
        manager.notify(id, build())
    }

    fun result(id: Int, title: String, text: String, openTab: Int) {
        manager.notify(
            id,
            base(id, title, text, openTab)
                .setAutoCancel(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .build()
        )
    }

    fun remove(id: Int) = manager.cancel(id)

    private fun base(id: Int, title: String, text: String, openTab: Int?): NotificationCompat.Builder {
        val intent = Intent(context, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (openTab != null) intent.putExtra(BridgeBackgroundService.EXTRA_OPEN_TAB, openTab)
        val open = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
    }

    companion object {
        private const val CHANNEL = "bridge_upload_channel"
        const val UPLOAD = 1003
        const val UPLOAD_RESULT = 1004
        const val DOWNLOAD = 1005
        const val DOWNLOAD_RESULT = 1006
        const val BACKUP = 1007
    }
}

/** Stand einer laufenden Übertragung; percent zählt über alle Dateien zusammen. */
data class TransferProgress(
    val current: Int,
    val total: Int,
    val fileName: String,
    val percent: Int?,
    val waitingForPc: Boolean = false
) {
    val notificationText: String
        get() = if (waitingForPc) "Warte auf PC…" else fileName

    /** Ob sich mehr geändert hat als der Prozentwert. */
    fun isNewStep(previous: TransferProgress?): Boolean =
        previous?.copy(percent = null) != copy(percent = null)

    companion object {
        /** index zählt ab 0; ohne bekannte Größe gibt es keinen Prozentwert. */
        fun percentOf(index: Int, total: Int, done: Long, size: Long): Int? {
            if (size <= 0) return null
            val fraction = (done.toDouble() / size).coerceIn(0.0, 1.0)
            return ((index + fraction) * 100 / total.coerceAtLeast(1)).toInt()
        }
    }
}

data class TransferSummary(val success: Int, val total: Int, val error: String?, val detail: String = "")
