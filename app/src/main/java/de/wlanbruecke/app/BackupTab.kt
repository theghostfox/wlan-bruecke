package de.wlanbruecke.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
fun BackupTab(
    settings: BackupSettings,
    state: BackupState,
    pending: Int?,
    deviceName: String,
    onEnabledChange: (Boolean) -> Unit,
    onVideosChange: (Boolean) -> Unit,
    onAllAlbumsChange: (Boolean) -> Unit,
    onOnlyNewChange: (Boolean) -> Unit,
    onBackupNow: () -> Unit
) {
    val context = LocalContext.current
    var access by remember { mutableStateOf(PhotoAccess.level(context)) }
    var batteryRestricted by remember { mutableStateOf(isBatteryRestricted(context)) }
    var askScope by rememberSaveable { mutableStateOf(false) }

    // Beides kann sich in den Systemeinstellungen ändern, während die App offen ist.
    LifecycleResumeEffect(Unit) {
        access = PhotoAccess.level(context)
        batteryRestricted = isBatteryRestricted(context)
        onPauseOrDispose { }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        access = PhotoAccess.level(context)
        if (access == PhotoAccess.Level.FULL) askScope = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "Neue Fotos automatisch sichern",
                hint = "Überträgt Aufnahmen im Heim-WLAN von selbst auf den PC",
                checked = settings.enabled,
                onCheckedChange = { wanted ->
                    when {
                        !wanted -> onEnabledChange(false)
                        access == PhotoAccess.Level.FULL -> askScope = true
                        else -> permissionLauncher.launch(PhotoAccess.permissionsToRequest())
                    }
                }
            )
        }

        if (access == PhotoAccess.Level.PARTIAL || (settings.enabled && access != PhotoAccess.Level.FULL)) {
            HintCard(
                text = "Die Sicherung braucht Zugriff auf alle Fotos. Bitte in den App-Berechtigungen " +
                    "unter „Fotos und Videos“ die Option „Immer alle zulassen“ wählen.",
                button = "Berechtigungen öffnen",
                onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)
                        )
                    )
                }
            )
        }

        if (settings.enabled) {
            StatusCard(settings, state, pending, onBackupNow)

            if (batteryRestricted) {
                HintCard(
                    text = "Android bremst Apps im Ruhezustand. Mit dieser Ausnahme sichert die App " +
                        "auch, wenn das Handy unbenutzt herumliegt.",
                    button = "Ausnahme erlauben",
                    onClick = { requestBatteryException(context) }
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchRow("Auch Videos", "", settings.videos, onVideosChange)
                SwitchRow(
                    title = "Alle Alben",
                    hint = "Auch Screenshots, WhatsApp und andere, nicht nur die Kamera",
                    checked = settings.allAlbums,
                    onCheckedChange = onAllAlbumsChange
                )
                SwitchRow(
                    title = "Nur neue Aufnahmen",
                    hint = "Aus: Auch alles bisher Aufgenommene wird gesichert",
                    checked = settings.onlyNew,
                    onCheckedChange = onOnlyNewChange
                )
            }
        }

        Text(
            text = "Am PC liegen die Aufnahmen unter „WLAN-Bruecke\\Foto-Sicherung\\$deviceName“, nach " +
                "Monaten sortiert. Es sind unveränderte Originale samt Datum und Ort. Auf dem Handy " +
                "wird nichts gelöscht, und am PC Gelöschtes kommt nicht von selbst zurück.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (askScope) {
        fun choose(onlyNew: Boolean) {
            askScope = false
            onOnlyNewChange(onlyNew)
            onEnabledChange(true)
        }
        AlertDialog(
            onDismissRequest = { askScope = false },
            title = { Text("Was soll gesichert werden?") },
            text = {
                Text(
                    "Bei „Alle“ überträgt die App auch alle bisherigen Aufnahmen. Je nach Menge dauert " +
                        "das beim ersten Mal lange, am besten hängt das Handy dabei am Ladegerät."
                )
            },
            confirmButton = { Button(onClick = { choose(onlyNew = false) }) { Text("Alle") } },
            dismissButton = {
                TextButton(onClick = { choose(onlyNew = true) }) { Text("Nur neue ab jetzt") }
            }
        )
    }
}

@Composable
private fun StatusCard(
    settings: BackupSettings,
    state: BackupState,
    pending: Int?,
    onBackupNow: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.running) {
                Text("Sichere ${state.done} von ${state.total}", style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(
                    progress = { state.done.toFloat() / state.total.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    state.fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                return@Column
            }
            Text(
                text = when (pending) {
                    null -> "Bereit"
                    0 -> "Alles gesichert"
                    1 -> "1 Aufnahme wartet"
                    else -> "$pending Aufnahmen warten"
                },
                style = MaterialTheme.typography.titleMedium
            )
            state.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (settings.lastRunAt > 0) {
                Text(
                    "Zuletzt vollständig: " + DateUtils.getRelativeTimeSpanString(settings.lastRunAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            FilledTonalButton(onClick = onBackupNow) { Text("Jetzt sichern") }
        }
    }
}

@Composable
private fun HintCard(text: String, button: String, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            FilledTonalButton(onClick = onClick) { Text(button) }
        }
    }
}

@Composable
fun SwitchRow(title: String, hint: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (hint.isNotEmpty()) {
                Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun isBatteryRestricted(context: Context): Boolean =
    !context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

@SuppressLint("BatteryLife") // Betrifft nur Regeln des Play Store, dort erscheint die App nicht.
private fun requestBatteryException(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.fromParts("package", context.packageName, null)
            )
        )
    }
}
