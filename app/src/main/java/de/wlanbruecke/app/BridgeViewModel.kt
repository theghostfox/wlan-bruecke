package de.wlanbruecke.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UploadProgress(
    val current: Int,
    val total: Int,
    val currentFile: String
)

data class BridgeUiState(
    val baseUrl: String = "",
    val token: String = "",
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
    val uploadProgress: UploadProgress? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

class BridgeViewModel(application: Application) : AndroidViewModel(application) {
    private val config = BridgeConfig(application)
    private val client = BridgeClient()

    private val _uiState = MutableStateFlow(
        BridgeUiState(
            baseUrl = config.baseUrl,
            token = config.token,
            isPaired = config.isPaired,
            sessionName = config.lastSession,
            autoAck = config.autoAck,
            backgroundServiceEnabled = config.backgroundServiceEnabled
        )
    )
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    private val connection = EventConnection(
        client = client,
        scope = viewModelScope,
        firstRetryMs = 4_000,
        maxRetryMs = 30_000,
        onConnected = {
            _uiState.update { it.copy(wsConnected = true) }
            refreshAll()
        },
        onOutboxUpdated = {
            viewModelScope.launch(Dispatchers.IO) { loadOutboxInternal() }
        },
        onDisconnected = {
            _uiState.update { it.copy(wsConnected = false, isOnline = false) }
        }
    )
    private var inForeground: Boolean = false

    init {
        viewModelScope.launch {
            BridgeBackgroundService.isRunning.collect { running ->
                if (!running && !config.backgroundServiceEnabled) {
                    _uiState.update { it.copy(backgroundServiceEnabled = false) }
                }
            }
        }
    }

    fun onForeground() {
        inForeground = true
        if (_uiState.value.isPaired) {
            refreshAll()
            connectIfForeground()
            if (config.backgroundServiceEnabled && !BridgeBackgroundService.isRunning.value) {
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
        val appContext = getApplication<Application>()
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
        if (enabled) {
            BridgeBackgroundService.start(appContext)
        } else {
            BridgeBackgroundService.stop(appContext)
        }
    }

    fun updateSessionName(name: String) {
        config.lastSession = name
        _uiState.update { it.copy(sessionName = name) }
    }

    fun toggleAutoAck(enabled: Boolean) {
        config.autoAck = enabled
        _uiState.update { it.copy(autoAck = enabled) }
    }

    fun clearMessages() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun applyPairingUrl(rawUrl: String): Boolean {
        val parsed = BridgeConfig.parsePairingUrl(rawUrl)
        if (parsed == null) {
            _uiState.update {
                it.copy(errorMessage = "Ungültiger QR-Code. Erwartet wird http://<IP>:8765/?token=...")
            }
            return false
        }
        config.savePairing(parsed)
        _uiState.update {
            it.copy(
                baseUrl = config.baseUrl,
                token = config.token,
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

    fun applyManualConfig(rawUrl: String, rawToken: String) {
        val normalized = BridgeConfig.normalizeBaseUrl(rawUrl)
        val trimmedToken = rawToken.trim()
        if (normalized == null || trimmedToken.isEmpty()) {
            _uiState.update {
                it.copy(errorMessage = "Bitte gültige PC-Adresse (z. B. 192.168.178.20:8765) und Token angeben.")
            }
            return
        }
        config.savePairing(PairingData(normalized, trimmedToken))
        _uiState.update {
            it.copy(
                baseUrl = config.baseUrl,
                token = config.token,
                isPaired = true,
                statusMessage = "Verbindungsdaten gespeichert.",
                errorMessage = null
            )
        }
        refreshAll()
        connectIfForeground()
        restartBackgroundService()
    }

    fun unpair() {
        BridgeBackgroundService.stop(getApplication())
        closeWebSocket()
        config.clearPairing()
        _uiState.update {
            BridgeUiState(
                sessionName = config.lastSession,
                autoAck = config.autoAck,
                statusMessage = "Kopplung entfernt."
            )
        }
    }

    fun refreshAll() {
        val state = _uiState.value
        if (!state.isPaired) return
        viewModelScope.launch(Dispatchers.IO) {
            val pingResult = client.ping(state.baseUrl, state.token)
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
        val state = _uiState.value
        if (!state.isPaired) return
        client.fetchOutbox(state.baseUrl, state.token).onSuccess { items ->
            _uiState.update { it.copy(outboxItems = items, isOnline = true) }
        }
    }

    private fun connectIfForeground() {
        if (inForeground) config.pairing?.let { connection.start(it) }
    }

    /** Übergibt dem laufenden Dienst nach einer neuen Kopplung den neuen PC. */
    private fun restartBackgroundService() {
        if (config.backgroundServiceEnabled) BridgeBackgroundService.start(getApplication())
    }

    private fun closeWebSocket() {
        connection.stop()
        _uiState.update { it.copy(wsConnected = false) }
    }

    fun uploadUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val state = _uiState.value
        if (!state.isPaired) {
            _uiState.update {
                it.copy(errorMessage = "Bitte zuerst mit dem PC koppeln (QR-Code scannen).")
            }
            return
        }

        val session = state.sessionName.trim()
        val appContext = getApplication<Application>()

        viewModelScope.launch(Dispatchers.IO) {
            var successCount = 0
            var lastError: String? = null

            uris.forEachIndexed { index, uri ->
                val name = client.resolveDisplayName(appContext, uri)
                _uiState.update {
                    it.copy(
                        uploadProgress = UploadProgress(index + 1, uris.size, name),
                        errorMessage = null
                    )
                }
                val res = client.uploadUri(
                    context = appContext,
                    baseUrl = state.baseUrl,
                    token = state.token,
                    uri = uri,
                    session = session
                )
                res.onSuccess { successCount++ }
                    .onFailure { lastError = it.message }
            }

            if (successCount > 0) {
                client.endSession(state.baseUrl, state.token, session, successCount)
            }

            _uiState.update {
                it.copy(
                    uploadProgress = null,
                    statusMessage = if (successCount > 0) {
                        "$successCount von ${uris.size} Datei(en) an PC übertragen."
                    } else null,
                    errorMessage = if (successCount < uris.size) {
                        "Fehler bei ${uris.size - successCount} Datei(en): ${lastError ?: "Unbekannt"}"
                    } else null
                )
            }
        }
    }

    fun sendText(text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val state = _uiState.value
        if (!state.isPaired) {
            _uiState.update { it.copy(errorMessage = "Bitte zuerst mit dem PC koppeln.") }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            client.uploadText(state.baseUrl, state.token, cleaned)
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

    fun downloadItem(item: OutboxItem) = downloadItems(listOf(item))

    fun downloadAllFiles() = downloadItems(_uiState.value.outboxItems.filter { it.kind != "text" })

    private fun downloadItems(items: List<OutboxItem>) {
        val state = _uiState.value
        val pending = items.filter { it.id !in state.busyItemIds }
        if (!state.isPaired || pending.isEmpty()) return
        val appContext = getApplication<Application>()
        val ids = pending.map { it.id }.toSet()
        _uiState.update { it.copy(busyItemIds = it.busyItemIds + ids) }

        viewModelScope.launch(Dispatchers.IO) {
            val saved = mutableListOf<String>()
            var lastError: String? = null
            for (item in pending) {
                client.downloadOutboxStream(state.baseUrl, state.token, item.id) { stream ->
                    MediaSaver.saveStream(appContext, item, stream)
                }.onSuccess { target ->
                    saved += target
                    if (_uiState.value.autoAck) {
                        client.ackOutbox(state.baseUrl, state.token, item.id).onFailure {
                            lastError = "Gespeichert, aber am PC nicht abgehakt: ${it.message}"
                        }
                    }
                }.onFailure { lastError = "Download fehlgeschlagen: ${it.message}" }
                _uiState.update { it.copy(busyItemIds = it.busyItemIds - item.id) }
            }
            loadOutboxInternal()
            _uiState.update {
                it.copy(
                    statusMessage = when {
                        saved.isEmpty() -> null
                        pending.size == 1 -> "Gespeichert: ${saved.single()}"
                        else -> "${saved.size} von ${pending.size} Datei(en) auf dem Handy gespeichert."
                    },
                    errorMessage = lastError
                )
            }
        }
    }

    fun ackItem(item: OutboxItem) {
        val state = _uiState.value
        if (!state.isPaired || item.id in state.busyItemIds) return

        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(busyItemIds = it.busyItemIds + item.id) }
            client.ackOutbox(state.baseUrl, state.token, item.id)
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
