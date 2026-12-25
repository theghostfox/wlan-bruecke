package de.wlanbruecke.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class BridgeBackgroundService : Service() {

    private lateinit var config: BridgeConfig
    private lateinit var notificationManager: NotificationManager
    private lateinit var connectivityManager: ConnectivityManager

    private val client = BridgeClient()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val finder by lazy { PcFinder(this, config, client) }
    private val connection by lazy {
        EventConnection(
            client = client,
            scope = serviceScope,
            deviceName = config.deviceName,
            firstRetryMs = 15_000,
            maxRetryMs = 120_000,
            relocate = { finder.relocate(it) },
            onConnected = {
                connected = true
                updateStatusNotification("Mit dem PC verbunden")
                checkOutboxAndNotify()
                requestBackup()
            },
            onOutboxUpdated = { checkOutboxAndNotify() },
            onDisconnected = {
                connected = false
                updateStatusNotification("PC nicht erreichbar · neuer Versuch…")
            }
        )
    }

    @Volatile
    private var connected = false

    // CONFLATED: Während einer Sicherung reicht es, sich "danach noch einmal" zu merken.
    private val backupRequests = Channel<Unit>(Channel.CONFLATED)
    private val backup by lazy { PhotoBackup(applicationContext, config, client) }
    private var newPhotoJob: Job? = null
    private val photoObserver = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            // Abwarten: Serienbilder und Videos sind nicht sofort fertig geschrieben.
            newPhotoJob?.cancel()
            newPhotoJob = serviceScope.launch {
                delay(NEW_PHOTO_DELAY_MS)
                requestBackup()
            }
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var statusText = "Warte auf WLAN…"

    private val wifiNetworks: MutableSet<Network> = ConcurrentHashMap.newKeySet()

    private val knownItemIds = HashSet<String>()

    override fun onCreate() {
        super.onCreate()
        config = BridgeConfig(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        createNotificationChannels()
        serviceScope.launch {
            for (request in backupRequests) {
                val pc = config.pairing
                if (config.backupEnabled && pc != null) backup.run(pc)
            }
        }
        for (uri in listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )) contentResolver.registerContentObserver(uri, true, photoObserver)
    }

    /** Sichert neue Aufnahmen, sobald der PC verbunden ist. */
    private fun requestBackup() {
        if (config.backupEnabled && connected) backupRequests.trySend(Unit)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            config.backgroundServiceEnabled = false
            config.backupEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }

        // Muss vor jedem stopSelf() stehen: Nach startForegroundService() beendet
        // Android die App, wenn startForeground() ausbleibt. Startet das System den
        // Dienst selbst neu, kann es den Vordergrund ab Android 12 auch verweigern.
        val promoted = runCatching { promoteToForeground() }.isSuccess
        if (!promoted) {
            stopSelf()
            return START_NOT_STICKY
        }

        val pc = config.pairing
        if (pc == null || !config.needsService) {
            stopSelf()
            return START_NOT_STICKY
        }

        _isRunning.value = true
        if (networkCallback == null) {
            registerWifiCallback()
        } else if (wifiNetworks.isNotEmpty()) {
            connection.start(pc)
        }
        // Vom Nutzer angestoßen: auch versuchen, wenn gerade keine Verbindung steht.
        if (intent?.action == ACTION_BACKUP_NOW) backupRequests.trySend(Unit)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isRunning.value = false
        contentResolver.unregisterContentObserver(photoObserver)
        unregisterWifiCallback()
        connection.stop()
        serviceScope.cancel()
        client.cancelCalls(BridgeClient.TAG_BACKUP)
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildServiceNotification()
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID_SERVICE, notification, fgType)
    }

    private fun createNotificationChannels() {
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            "Hintergrund-Verbindung",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Zeigt an, ob der Empfangsdienst im Heim-WLAN aktiv ist."
            setShowBadge(false)
        }

        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            "Neue Dateien vom PC",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Benachrichtigt über neue Dateien und Texte aus dem Ordner An-Handy."
        }

        notificationManager.createNotificationChannel(serviceChannel)
        notificationManager.createNotificationChannel(incomingChannel)
    }

    private fun buildServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, 1)
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BridgeBackgroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("WLAN-Brücke aktiv")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Stoppen", stopPendingIntent)
            .build()
    }

    private fun updateStatusNotification(text: String) {
        statusText = text
        if (!_isRunning.value) return
        notificationManager.notify(NOTIF_ID_SERVICE, buildServiceNotification())
    }

    private fun registerWifiCallback() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            // Wird beim Registrieren auch für ein bereits verbundenes WLAN aufgerufen.
            override fun onAvailable(network: Network) {
                wifiNetworks += network
                config.pairing?.let { connection.start(it) }
            }

            override fun onLost(network: Network) {
                wifiNetworks -= network
                if (wifiNetworks.isEmpty()) {
                    connection.stop()
                    connected = false
                    updateStatusNotification("Warte auf WLAN…")
                }
            }
        }
        networkCallback = callback
        runCatching { connectivityManager.registerNetworkCallback(request, callback) }
    }

    private fun unregisterWifiCallback() {
        networkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun checkOutboxAndNotify() {
        val pc = config.pairing ?: return
        if (!config.backgroundServiceEnabled) return // läuft nur für die Foto-Sicherung

        serviceScope.launch {
            client.fetchOutbox(pc).onSuccess { items ->
                val newItems = synchronized(knownItemIds) {
                    val fresh = items.filter { it.id !in knownItemIds }.toMutableList()
                    knownItemIds.clear()
                    items.mapTo(knownItemIds) { it.id }
                    fresh
                }

                val statusLine = if (items.isEmpty()) {
                    "Verbunden · Postausgang leer"
                } else {
                    "Verbunden · ${items.size} Element(e) vom PC bereit"
                }
                updateStatusNotification(statusLine)

                if (isAppInForeground) return@onSuccess // dort kümmert sich die App darum

                val saveNow = config.autoSave && MediaSaver.canSave(this@BridgeBackgroundService)
                if (saveNow) {
                    Downloads.enqueue(this@BridgeBackgroundService, items, automatic = true)
                    // Dateien melden sich, wenn sie gespeichert sind; hier nur noch Texte.
                    newItems.removeAll { it.kind != "text" }
                }
                if (newItems.isNotEmpty()) {
                    showIncomingNotification(newItems, items.size)
                }
            }
        }
    }

    private fun showIncomingNotification(newItems: List<OutboxItem>, totalCount: Int) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, 1)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            200,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (newItems.size == 1) {
            if (newItems.first().kind == "text") "Neuer Text vom PC" else "Neue Datei vom PC"
        } else {
            "${newItems.size} neue Elemente vom PC"
        }

        val first = newItems.first()
        val body = if (newItems.size == 1) {
            if (first.kind == "text") {
                first.text.orEmpty().take(120)
            } else {
                first.name
            }
        } else {
            val previewNames = newItems.take(3).joinToString(", ") {
                if (it.kind == "text") "Zwischenablage" else it.name
            }
            if (totalCount > 3) "$previewNames … ($totalCount gesamt)" else previewNames
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_INCOMING)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        notificationManager.notify(NOTIF_ID_INCOMING, notification)
    }

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        private const val ACTION_START = "de.wlanbruecke.app.action.START_BG"
        private const val ACTION_BACKUP_NOW = "de.wlanbruecke.app.action.BACKUP_NOW"
        private const val NEW_PHOTO_DELAY_MS = 20_000L
        private const val ACTION_STOP = "de.wlanbruecke.app.action.STOP_BG"

        private const val CHANNEL_SERVICE = "bridge_service_channel"
        private const val CHANNEL_INCOMING = "bridge_incoming_channel"
        private const val NOTIF_ID_SERVICE = 1001
        private const val NOTIF_ID_INCOMING = 1002

        @Volatile
        var isAppInForeground: Boolean = false

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, BridgeBackgroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** Startet die Foto-Sicherung sofort, auch ohne neue Aufnahme. */
        fun backupNow(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, BridgeBackgroundService::class.java).setAction(ACTION_BACKUP_NOW)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeBackgroundService::class.java))
        }
    }
}
