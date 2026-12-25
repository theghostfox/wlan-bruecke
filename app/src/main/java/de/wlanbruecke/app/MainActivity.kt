package de.wlanbruecke.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val viewModel: BridgeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Öffnet man die App aus der Übersicht erneut, liefert Android den alten
        // Teilen-Intent noch einmal; er darf nicht zum zweiten Upload führen.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) {
            handleIncomingIntent(intent)
        }

        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                WlanBrueckeApp(viewModel = viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        BridgeBackgroundService.isAppInForeground = true
        viewModel.onForeground()
    }

    override fun onStop() {
        super.onStop()
        BridgeBackgroundService.isAppInForeground = false
        viewModel.onBackground()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(
                    intent,
                    Intent.EXTRA_STREAM,
                    Uri::class.java
                )
                if (streamUri != null) {
                    viewModel.uploadUris(listOf(streamUri))
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!sharedText.isNullOrBlank()) {
                        viewModel.sendText(sharedText)
                    }
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = IntentCompat.getParcelableArrayListExtra(
                    intent,
                    Intent.EXTRA_STREAM,
                    Uri::class.java
                )
                if (!uris.isNullOrEmpty()) {
                    viewModel.uploadUris(uris)
                }
            }
        }

        val targetTab = intent.getIntExtra(BridgeBackgroundService.EXTRA_OPEN_TAB, -1)
        if (targetTab in 0..2) {
            viewModel.requestTab(targetTab)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WlanBrueckeApp(viewModel: BridgeViewModel) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showSettingsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(state.requestedTab) {
        state.requestedTab?.let { tab ->
            selectedTab = tab
            viewModel.consumeRequestedTab()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.setBackgroundService(true)
        } else {
            Toast.makeText(
                context,
                "Ohne Benachrichtigungs-Freigabe kann der Dienst keine Meldungen anzeigen.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    var pendingDownload by remember { mutableStateOf<(() -> Unit)?>(null) }
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingDownload?.invoke()
        } else {
            Toast.makeText(context, "Ohne Speicher-Freigabe ist kein Download möglich.", Toast.LENGTH_LONG).show()
        }
        pendingDownload = null
    }

    /** Bis Android 9 braucht das Speichern in Bilder/Downloads eine Freigabe. */
    fun withStoragePermission(action: () -> Unit) {
        if (MediaSaver.canSave(context)) {
            action()
        } else {
            pendingDownload = action
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    val askNotificationsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(state.isPaired) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && viewModel.shouldAskForNotifications()) {
            askNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun onToggleBackgroundService(enable: Boolean) {
        if (!enable) {
            viewModel.setBackgroundService(false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        viewModel.setBackgroundService(true)
    }

    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (!contents.isNullOrBlank()) {
            viewModel.applyPairingUrl(contents)
        }
    }

    fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("QR-Code aus dem Windows-Tray-Fenster scannen")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrLauncher.launch(options)
    }

    val mediaPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.uploadUris(uris)
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.uploadUris(uris)
    }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { tree ->
        if (tree != null) viewModel.uploadFolder(tree)
    }

    /** Einige abgespeckte Android-Versionen haben keinen Datei-Dialog. */
    fun openPicker(launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "Dieses Handy hat keine Datei-Auswahl.", Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("WLAN-Brücke", fontWeight = FontWeight.SemiBold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val dotColor = when {
                                !state.isPaired -> Color.Gray
                                state.isOnline -> Color(0xFF22C55E)
                                else -> Color(0xFFEF4444)
                            }
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Spacer(Modifier.width(6.dp))
                            val subtitle = when {
                                !state.isPaired -> "Nicht gekoppelt"
                                state.isOnline -> {
                                    val live = if (state.wsConnected) " · Live" else ""
                                    "${state.pcName.ifBlank { "PC" }}$live"
                                }
                                else -> "PC offline"
                            }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { launchQrScanner() }) {
                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = "QR-Code scannen")
                    }
                    if (state.isPaired) {
                        IconButton(onClick = { viewModel.refreshAll() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Aktualisieren")
                        }
                    }
                    if (state.isPaired) {
                        IconButton(onClick = { showSettingsDialog = true }) {
                            Icon(Icons.Rounded.Settings, contentDescription = "Einstellungen")
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
        ) {
            state.uploadProgress?.let { prog ->
                TransferProgressCard("Sende", prog, onCancel = { viewModel.cancelUpload() })
            }

            state.downloadProgress?.let { prog ->
                TransferProgressCard("Empfange", prog, onCancel = { viewModel.cancelDownload() })
            }

            state.errorMessage?.let { msg ->
                StatusBanner(
                    text = msg,
                    isError = true,
                    onDismiss = { viewModel.clearMessages() }
                )
            }

            state.statusMessage?.let { msg ->
                StatusBanner(
                    text = msg,
                    isError = false,
                    onDismiss = { viewModel.clearMessages() }
                )
            }

            if (!state.isPaired) {
                PairingOnboarding(
                    onScanQr = { launchQrScanner() },
                    onManualPair = { raw -> viewModel.applyPairingUrl(raw) }
                )
            } else {
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("An PC") }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = {
                            BadgedBox(
                                badge = {
                                    if (state.outboxItems.isNotEmpty()) {
                                        Badge { Text("${state.outboxItems.size}") }
                                    }
                                }
                            ) {
                                Text("Vom PC  ")
                            }
                        }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = { Text("Sicherung") }
                    )
                }

                if (selectedTab == 0) {
                    SendToPcTab(
                        sessionName = state.sessionName,
                        onSessionChange = { viewModel.updateSessionName(it) },
                        onPickPhotos = {
                            mediaPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        },
                        onPickFiles = { openPicker { filePicker.launch(arrayOf("*/*")) } },
                        onPickFolder = { openPicker { folderPicker.launch(null) } },
                        onSendText = { viewModel.sendText(it) },
                        readClipboard = { readFromClipboard(context) }
                    )
                } else if (selectedTab == 2) {
                    BackupTab(
                        settings = state.backup,
                        state = state.backupState,
                        pending = state.backupPending,
                        deviceName = state.deviceName,
                        onEnabledChange = { viewModel.setBackupEnabled(it) },
                        onVideosChange = { viewModel.setBackupVideos(it) },
                        onAllAlbumsChange = { viewModel.setBackupAllAlbums(it) },
                        onOnlyNewChange = { viewModel.setBackupOnlyNew(it) },
                        onBackupNow = { viewModel.backupNow() }
                    )
                } else {
                    OutboxTab(
                        items = state.outboxItems,
                        busyIds = state.busyItemIds,
                        autoSave = state.autoSave,
                        autoAck = state.autoAck,
                        backgroundServiceEnabled = state.backgroundServiceEnabled,
                        onToggleAutoSave = { enabled ->
                            if (enabled) {
                                withStoragePermission { viewModel.setAutoSave(true) }
                            } else {
                                viewModel.setAutoSave(false)
                            }
                        },
                        onToggleAutoAck = { viewModel.toggleAutoAck(it) },
                        onToggleBackgroundService = { onToggleBackgroundService(it) },
                        onDownloadAll = { withStoragePermission { viewModel.downloadAllFiles() } },
                        onDownloadItem = { item -> withStoragePermission { viewModel.downloadItem(item) } },
                        onAckItem = { viewModel.ackItem(it) },
                        onCopyText = { text ->
                            copyToClipboard(context, text)
                            Toast.makeText(context, "In Zwischenablage kopiert", Toast.LENGTH_SHORT).show()
                        },
                        onOpenUrl = { url ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }
                        }
                    )
                }
            }
        }
    }

    if (showSettingsDialog) {
        SettingsDialog(
            currentUrl = state.baseUrl,
            onDismiss = { showSettingsDialog = false },
            onSave = { url ->
                viewModel.changeAddress(url)
                showSettingsDialog = false
            },
            onUnpair = {
                viewModel.unpair()
                showSettingsDialog = false
            }
        )
    }
}

@Composable
private fun TransferProgressCard(verb: String, progress: TransferProgress, onCancel: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "$verb ${progress.current} / ${progress.total}: ${progress.fileName}",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(8.dp))
            val percent = progress.percent
            if (percent == null || progress.waitingForPc) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = when {
                        progress.waitingForPc -> "Warte auf PC…"
                        percent != null -> "$percent %"
                        else -> "Größe unbekannt"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onCancel) { Text("Abbrechen") }
            }
        }
    }
}

@Composable
private fun StatusBanner(text: String, isError: Boolean, onDismiss: () -> Unit) {
    val bg = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val fg = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = "Schließen", tint = fg)
        }
    }
}

@Composable
private fun PairingOnboarding(
    onScanQr: () -> Unit,
    onManualPair: (String) -> Boolean
) {
    var pairingLink by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "Mit Windows-PC koppeln",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Klicke auf deinem PC doppelt auf das blaue WLAN-Brücke-Symbol im System-Tray und scanne den angezeigten QR-Code.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Button(
                    onClick = onScanQr,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("QR-Code scannen")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Alternative: Kopplungs-Link einfügen", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = pairingLink,
                    onValueChange = { pairingLink = it },
                    label = { Text("https://192.168.x.x:8765/?token=…&fp=…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                FilledTonalButton(
                    onClick = {
                        if (onManualPair(pairingLink)) pairingLink = ""
                    }
                ) {
                    Text("Verbinden")
                }
            }
        }
    }
}

@Composable
private fun SendToPcTab(
    sessionName: String,
    onSessionChange: (String) -> Unit,
    onPickPhotos: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onSendText: (String) -> Unit,
    readClipboard: () -> String
) {
    var textToSend by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Fotos & Dateien an PC", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = sessionName,
                    onValueChange = onSessionChange,
                    label = { Text("Optional: Serien- / Unterordnername") },
                    placeholder = { Text("z. B. Buch-04") },
                    singleLine = true,
                    trailingIcon = {
                        if (sessionName.isNotEmpty()) {
                            IconButton(onClick = { onSessionChange("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Leeren")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onPickPhotos,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.PhotoLibrary, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Fotos")
                    }
                    FilledTonalButton(
                        onClick = onPickFiles,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Dateien")
                    }
                }
                OutlinedButton(onClick = onPickFolder, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Folder, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Ganzen Ordner")
                }
                Text(
                    text = "Tipp: Du kannst Fotos und Links auch direkt aus der Galerie oder dem Browser über „Teilen → WLAN-Brücke“ senden.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Text / Link in PC-Zwischenablage", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = textToSend,
                    onValueChange = { textToSend = it },
                    placeholder = { Text("Text oder Link eingeben…") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (textToSend.isNotBlank()) {
                                onSendText(textToSend)
                                textToSend = ""
                            }
                        },
                        enabled = textToSend.isNotBlank()
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("An PC senden")
                    }
                    OutlinedButton(
                        onClick = {
                            val clip = readClipboard()
                            if (clip.isNotBlank()) textToSend = clip
                        }
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Einfügen")
                    }
                }
            }
        }
    }
}

@Composable
private fun OutboxTab(
    items: List<OutboxItem>,
    busyIds: Set<String>,
    autoSave: Boolean,
    autoAck: Boolean,
    backgroundServiceEnabled: Boolean,
    onToggleAutoSave: (Boolean) -> Unit,
    onToggleAutoAck: (Boolean) -> Unit,
    onToggleBackgroundService: (Boolean) -> Unit,
    onDownloadAll: () -> Unit,
    onDownloadItem: (OutboxItem) -> Unit,
    onAckItem: (OutboxItem) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val fileCount = items.count { it.kind != "text" }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchRow(
                    title = "Automatisch speichern",
                    hint = "Dateien vom PC landen ohne Antippen auf dem Handy",
                    checked = autoSave,
                    onCheckedChange = onToggleAutoSave
                )
                SwitchRow(
                    title = "Hintergrund-Empfang im WLAN",
                    hint = "Empfängt auch bei geschlossener App",
                    checked = backgroundServiceEnabled,
                    onCheckedChange = onToggleBackgroundService
                )
                if (!autoSave) {
                    SwitchRow(
                        title = "Nach dem Speichern am PC abhaken",
                        hint = "Verschiebt die Datei am PC in „Gesendet“",
                        checked = autoAck,
                        onCheckedChange = onToggleAutoAck
                    )
                }
            }
        }

        if (fileCount > 1) {
            item {
                Button(
                    onClick = onDownloadAll,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.DoneAll, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Alle $fileCount Dateien herunterladen")
                }
            }
        }

        if (items.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Keine wartenden Dateien im PC-Ordner „An-Handy“.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else {
            items(items, key = { it.id }) { item ->
                val isBusy = item.id in busyIds
                OutboxItemCard(
                    item = item,
                    isBusy = isBusy,
                    onDownload = { onDownloadItem(item) },
                    onAck = { onAckItem(item) },
                    onCopyText = onCopyText,
                    onOpenUrl = onOpenUrl
                )
            }
        }
    }
}

@Composable
private fun OutboxItemCard(
    item: OutboxItem,
    isBusy: Boolean,
    onDownload: () -> Unit,
    onAck: () -> Unit,
    onCopyText: (String) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (item.kind == "text") {
                val content = item.text.orEmpty()
                Text("Zwischenablage vom PC", style = MaterialTheme.typography.labelMedium)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(10.dp)
                ) {
                    Text(text = content, style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    text = item.createdAt,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onCopyText(content) }, enabled = !isBusy) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Kopieren")
                    }
                    if (content.startsWith("http://") || content.startsWith("https://")) {
                        FilledTonalButton(onClick = { onOpenUrl(content) }, enabled = !isBusy) {
                            Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Öffnen")
                        }
                    }
                    OutlinedButton(onClick = onAck, enabled = !isBusy) {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Erledigt")
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (item.kind == "image") Icons.Rounded.Image else Icons.Rounded.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = listOf(item.folder, formatBytes(item.size), item.createdAt.replace('T', ' '))
                                .filter { it.isNotEmpty() }.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = onDownload, enabled = !isBusy) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Speichern")
                    }
                    OutlinedButton(onClick = onAck, enabled = !isBusy) {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Erledigt")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    currentUrl: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onUnpair: () -> Unit
) {
    var url by remember { mutableStateOf(currentUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("PC-Verbindung") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Server-Adresse") },
                    placeholder = { Text("192.168.178.20") },
                    singleLine = true
                )
                Text(
                    "Eine neue IP-Adresse findet die App im WLAN normalerweise selbst.",
                    style = MaterialTheme.typography.bodySmall
                )
                TextButton(onClick = onUnpair) {
                    Text("Kopplung trennen", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(url) }) {
                Text("Speichern")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Abbrechen")
            }
        }
    )
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("WLAN-Brücke", text))
}

private fun readFromClipboard(context: Context): String {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip ?: return ""
    if (clip.itemCount == 0) return ""
    return clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.GERMANY, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.GERMANY, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
