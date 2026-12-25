package de.wlanbruecke.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BackupSettings(
    val enabled: Boolean = false,
    val videos: Boolean = true,
    val allAlbums: Boolean = false,
    val onlyNew: Boolean = false,
    val lastRunAt: Long = 0
)

data class BridgeUiState(
    val baseUrl: String = "",
    val isPaired: Boolean = false,
    val isOnline: Boolean = false,
    val wsConnected: Boolean = false,
    val pcName: String = "",
    val sessionName: String = "",
    val autoAck: Boolean = true,
    val backgroundServiceEnabled: Boolean = false,
    val requestedTab: Int? = null,
    val outboxItems: List<OutboxItem> = emptyList(),
    val busyItemIds: Set<String> = emptySet(),
    val uploadProgress: TransferProgress? = null,
    val downloadProgress: TransferProgress? = null,
    val autoSave: Boolean = true,
    val deviceName: String = "",
    val backup: BackupSettings = BackupSettings(),
    val backupState: BackupState = BackupState(),
    val backupPending: Int? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

class BridgeViewModel(application: Application) : AndroidViewModel(application) {
    private val config = BridgeConfig(application)
    private val client = BridgeClient()
    private val finder = PcFinder(application, config, client)

    private val _uiState = MutableStateFlow(
        BridgeUiState(
            baseUrl = config.baseUrl,
            isPaired = config.isPaired,
            sessionName = config.lastSession,
            autoAck = config.autoAck,
            backgroundServiceEnabled = config.backgroundServiceEnabled,
            autoSave = config.autoSave,
            deviceName = config.deviceName,
            backup = readBackupSettings()
        )
    )
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    private val connection = EventConnection(
        client = client,
        scope = viewModelScope,
        deviceName = config.deviceName,
        firstRetryMs = 4_000,
        maxRetryMs = 30_000,
        relocate = { finder.relocate(it) },
        onConnected = {
            _uiState.update { it.copy(wsConnected = true, baseUrl = config.baseUrl) }
            refreshAll()
        },
        onOutboxUpdated = {
            viewModelScope.launch(Dispatchers.IO) { loadOutboxInternal() }
        },
        onDisconnected = {
            _uiState.update { it.copy(wsConnected = false, isOnline = false) }
        }
    )
    @Volatile
    private var inForeground: Boolean = false

    init {
        viewModelScope.launch {
            UploadService.progress.collect { progress ->
                _uiState.update { it.copy(uploadProgress = progress) }
            }
        }
        viewModelScope.launch {
            UploadService.summary.filterNotNull().collect { summary ->
                showUploadSummary(summary)
                UploadService.consumeSummary()
            }
        }
        viewModelScope.launch {
            Downloads.state.collect { state ->
                val finished = _uiState.value.busyItemIds.isNotEmpty() && state.busyIds.isEmpty()
                _uiState.update {
                    it.copy(downloadProgress = state.progress, busyItemIds = state.busyIds)
                }
                if (finished) launch(Dispatchers.IO) { loadOutboxInternal() }
            }
        }
        viewModelScope.launch {
            Downloads.summary.filterNotNull().collect { summary ->
                showDownloadSummary(summary)
                Downloads.consumeSummary()
            }
        }
        viewModelScope.launch {
            PhotoBackup.state.collect { state ->
                val finished = _uiState.value.backupState.running && !state.running
                _uiState.update { it.copy(backupState = state, backup = readBackupSettings()) }
                if (finished) refreshBackupCount()
            }
        }
        viewModelScope.launch {
            // "Stoppen" in der Benachrichtigung schaltet beides ab.
            BridgeBackgroundService.isRunning.collect {
                _uiState.update {
                    it.copy(
                        backgroundServiceEnabled = config.backgroundServiceEnabled,
                        backup = readBackupSettings()
                    )
                }
            }
        }
    }

    fun onForeground() {
        inForeground = true
        if (_uiState.value.isPaired) {
            refreshAll()
            connectIfForeground()
            refreshBackupCount()
            if (config.needsService && !BridgeBackgroundService.isRunning.value) {
                BridgeBackgroundService.start(getApplication())
            }
        }
    }

    fun onBackground() {
        inForeground = false
        closeWebSocket()
    }

    fun requestTab(index: Int) {
        _uiState.update { it.copy(requestedTab = index) }
    }

    fun consumeRequestedTab() {
        _uiState.update { it.copy(requestedTab = null) }
    }

    fun setBackgroundService(enabled: Boolean) {
        if (enabled && !_uiState.value.isPaired) {
            _uiState.update { it.copy(errorMessage = "Bitte zuerst mit dem PC koppeln.") }
            return
        }
        config.backgroundServiceEnabled = enabled
        _uiState.update {
            it.copy(
                backgroundServiceEnabled = enabled,
                statusMessage = if (enabled) {
                    "Hintergrund-Empfang im WLAN aktiviert."
                } else {
                    "Hintergrund-Empfang gestoppt."
                }
            )
        }
        applyServiceNeed()
    }

    /** Startet oder beendet den Dienst, je nachdem, ob ihn noch etwas braucht. */
    private fun applyServiceNeed() {
        val context = getApplication<Application>()
        if (config.needsService) BridgeBackgroundService.start(context) else BridgeBackgroundService.stop(context)
    }

    fun updateSessionName(name: String) {
        config.lastSession = name
        _uiState.update { it.copy(sessionName = name) }
    }

    fun toggleAutoAck(enabled: Boolean) {
        config.autoAck = enabled
        _uiState.update { it.copy(autoAck = enabled) }
    }

    fun setAutoSave(enabled: Boolean) {
        config.autoSave = enabled
        _uiState.update { it.copy(autoSave = enabled) }
        if (enabled) viewModelScope.launch(Dispatchers.IO) { loadOutboxInternal() }
    }

    // --- Foto-Sicherung ---

    private fun readBackupSettings() = BackupSettings(
        enabled = config.backupEnabled,
        videos = config.backupVideos,
        allAlbums = config.backupAllAlbums,
        onlyNew = config.backupSince > 0,
        lastRunAt = config.lastBackupAt
    )

    fun setBackupEnabled(enabled: Boolean) {
        config.backupEnabled = enabled
        applyServiceNeed()
        onBackupSettingsChanged()
    }

    fun setBackupVideos(enabled: Boolean) {
        config.backupVideos = enabled
        onBackupSettingsChanged()
    }

    fun setBackupAllAlbums(enabled: Boolean) {
        config.backupAllAlbums = enabled
        onBackupSettingsChanged()
    }

    fun setBackupOnlyNew(enabled: Boolean) {
        config.backupSince = if (enabled) System.currentTimeMillis() / 1000 else 0
        onBackupSettingsChanged()
    }

    fun backupNow() = BridgeBackgroundService.backupNow(getApplication())

    private fun onBackupSettingsChanged() {
        _uiState.update { it.copy(backup = readBackupSettings()) }
        refreshBackupCount()
        if (config.backupEnabled) backupNow()
    }

    fun refreshBackupCount() {
        viewModelScope.launch(Dispatchers.IO) {
            val backup = PhotoBackup(getApplication(), config, client)
            val pending = runCatching { backup.countPending() }.getOrNull()
            backup.close()
            _uiState.update { it.copy(backupPending = pending) }
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun applyPairingUrl(rawUrl: String): Boolean {
        val parsed = BridgeConfig.parsePairingUrl(rawUrl)
        if (parsed == null) {
            _uiState.update {
                it.copy(errorMessage = "Ungültiger Code. Bitte den aktuellen QR-Code aus dem Programm am PC verwenden.")
            }
            return false
        }
        config.savePairing(parsed)
        _uiState.update {
            it.copy(
                baseUrl = config.baseUrl,
                isPaired = true,
                statusMessage = "Kopplung gespeichert – verbinde…",
                errorMessage = null
            )
        }
        refreshAll()
        connectIfForeground()
        restartBackgroundService()
        return true
    }

    /** Ändert nur die Adresse; Token und Zertifikat bleiben die des gekoppelten PCs. */
    fun changeAddress(rawUrl: String): Boolean {
        val pc = config.pairing ?: return false
        val moved = BridgeConfig.withAddress(pc, rawUrl)
        if (moved == null) {
            _uiState.update { it.copy(errorMessage = "Bitte gültige PC-Adresse angeben, z. B. 192.168.178.20") }
            return false
        }
        config.savePairing(moved)
        _uiState.update {
            it.copy(baseUrl = moved.baseUrl, statusMessage = "Adresse gespeichert.", errorMessage = null)
        }
        refreshAll()
        connectIfForeground()
        restartBackgroundService()
        return true
    }

    fun unpair() {
        BridgeBackgroundService.stop(getApplication())
        closeWebSocket()
        config.clearPairing()
        _uiState.update {
            BridgeUiState(
                sessionName = config.lastSession,
                autoAck = config.autoAck,
                autoSave = config.autoSave,
                deviceName = config.deviceName,
                backup = readBackupSettings(),
                statusMessage = "Kopplung entfernt."
            )
        }
    }

    fun refreshAll() {
        val pc = config.pairing ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val pingResult = client.ping(pc)
            pingResult.onSuccess { ping ->
                _uiState.update {
                    it.copy(
                        isOnline = true,
                        pcName = ping.device,
                        // Nur die eigene Meldung löschen, nicht etwa einen Upload-Fehler.
                        errorMessage = it.errorMessage?.takeUnless { msg -> msg.startsWith(OFFLINE_PREFIX) }
                    )
                }
                loadOutboxInternal()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isOnline = false,
                        errorMessage = "$OFFLINE_PREFIX: ${err.message ?: "Offline"}"
                    )
                }
            }
        }
    }

    private fun loadOutboxInternal() {
        val pc = config.pairing ?: return
        client.fetchOutbox(pc).onSuccess { items ->
            _uiState.update { it.copy(outboxItems = items, isOnline = true) }
            // Im Hintergrund übernimmt das der Hintergrund-Empfang.
            if (inForeground && config.autoSave && MediaSaver.canSave(getApplication())) {
                Downloads.enqueue(getApplication(), items, automatic = true)
            }
        }
    }

    private fun connectIfForeground() {
        if (inForeground) config.pairing?.let { connection.start(it) }
    }

    /** Übergibt dem laufenden Dienst nach einer neuen Kopplung den neuen PC. */
    private fun restartBackgroundService() {
        if (config.needsService) BridgeBackgroundService.start(getApplication())
    }

    private fun closeWebSocket() {
        connection.stop()
        _uiState.update { it.copy(wsConnected = false) }
    }

    fun uploadUris(uris: List<Uri>) {
        if (uris.isEmpty() || !requirePairing()) return
        UploadService.start(getApplication(), uris, _uiState.value.sessionName.trim())
    }

    fun uploadFolder(tree: Uri) {
        if (!requirePairing()) return
        UploadService.startFolder(getApplication(), tree, _uiState.value.sessionName.trim())
    }

    private fun requirePairing(): Boolean {
        if (config.isPaired) return true
        _uiState.update { it.copy(errorMessage = "Bitte zuerst mit dem PC koppeln (QR-Code scannen).") }
        return false
    }

    fun cancelUpload() = UploadService.cancel(getApplication())

    private fun showUploadSummary(summary: TransferSummary) {
        if (summary.total == 0) {
            _uiState.update { it.copy(errorMessage = summary.error) }
            return
        }
        val failed = summary.total - summary.success
        _uiState.update {
            it.copy(
                statusMessage = if (summary.success > 0) {
                    "${summary.success} von ${summary.total} Datei(en) an PC übertragen."
                } else null,
                errorMessage = if (failed > 0) "Fehler bei $failed Datei(en): ${summary.error}" else null
            )
        }
    }

    /** Einmalig nach dem Koppeln, damit Übertragungen auch außerhalb der App sichtbar sind. */
    fun shouldAskForNotifications(): Boolean {
        if (!config.isPaired || config.askedForNotifications) return false
        config.askedForNotifications = true
        return true
    }

    fun sendText(text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val pc = config.pairing
        if (pc == null) {
            _uiState.update { it.copy(errorMessage = "Bitte zuerst mit dem PC koppeln.") }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            client.uploadText(pc, cleaned)
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            statusMessage = "Text in PC-Zwischenablage übertragen.",
                            errorMessage = null
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(errorMessage = "Text-Versand fehlgeschlagen: ${err.message}")
                    }
                }
        }
    }

    fun downloadItem(item: OutboxItem) = Downloads.enqueue(getApplication(), listOf(item), automatic = false)

    fun downloadAllFiles() =
        Downloads.enqueue(getApplication(), _uiState.value.outboxItems, automatic = false)

    fun cancelDownload() = Downloads.cancel()

    private fun showDownloadSummary(summary: TransferSummary) {
        _uiState.update {
            it.copy(
                statusMessage = when {
                    summary.success == 0 -> null
                    summary.total == 1 -> "Gespeichert: ${summary.detail}"
                    else -> "${summary.success} von ${summary.total} Datei(en) auf dem Handy gespeichert."
                },
                errorMessage = summary.error
            )
        }
    }

    fun ackItem(item: OutboxItem) {
        val pc = config.pairing ?: return
        if (item.id in _uiState.value.busyItemIds) return

        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(busyItemIds = it.busyItemIds + item.id) }
            client.ackOutbox(pc, item.id)
                .onSuccess {
                    loadOutboxInternal()
                    _uiState.update { it.copy(busyItemIds = it.busyItemIds - item.id) }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            busyItemIds = it.busyItemIds - item.id,
                            errorMessage = "Abhaken fehlgeschlagen: ${err.message}"
                        )
                    }
                }
        }
    }

    override fun onCleared() {
        closeWebSocket()
        super.onCleared()
    }

    private companion object {
        const val OFFLINE_PREFIX = "Keine Verbindung zum PC"
    }
}
