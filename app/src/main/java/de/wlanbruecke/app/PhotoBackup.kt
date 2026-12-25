package de.wlanbruecke.app

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.InputStream
import java.security.MessageDigest

/** Welche Freigaben die Sicherung braucht und hat. */
object PhotoAccess {
    enum class Level { NONE, PARTIAL, FULL }

    fun permissionsToRequest(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        // Ohne diese Freigabe schwärzt Android den Ort in den Originalen.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    fun level(context: Context): Level {
        val images = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return when {
            has(context, images) -> Level.FULL
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                has(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> Level.PARTIAL
            else -> Level.NONE
        }
    }

    fun mayReadLocation(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            has(context, Manifest.permission.ACCESS_MEDIA_LOCATION)

    private fun has(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

/** Merkt sich, welche Aufnahmen schon am PC liegen. */
private class BackupIndex(context: Context) : SQLiteOpenHelper(context, "foto-sicherung.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) = db.execSQL("CREATE TABLE done (key TEXT PRIMARY KEY)")
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun keys(): Set<String> = readableDatabase.rawQuery("SELECT key FROM done", null).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    fun add(key: String) {
        writableDatabase.insertWithOnConflict(
            "done", null, ContentValues().apply { put("key", key) }, SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    fun clear() {
        writableDatabase.delete("done", null, null)
    }
}

data class BackupState(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val fileName: String = "",
    val error: String? = null
)

/** Überträgt neue Aufnahmen als unveränderte Originale zum PC. */
class PhotoBackup(
    private val context: Context,
    private val config: BridgeConfig,
    private val client: BridgeClient
) {
    private class Shot(val key: String, val file: LocalFile)

    private val index = BackupIndex(context)
    private val notifications = TransferNotifications(context)

    fun countPending(): Int = pendingShots().size

    fun close() = index.close()

    suspend fun run(pc: PairingData) {
        if (PhotoAccess.level(context) != PhotoAccess.Level.FULL) {
            _state.value = BackupState(error = "Zugriff auf alle Fotos fehlt")
            return
        }
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wlanbruecke:backup")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(WAKE_LOCK_MS)
        var error: String? = null
        try {
            error = backUp(pc)
            if (error == null) config.lastBackupAt = System.currentTimeMillis()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Etwa eine mittendrin entzogene Freigabe; der Dienst soll weiterlaufen.
            error = e.message ?: "Unerwarteter Fehler"
        } finally {
            // Auch bei Abbruch, sonst zeigte die App für immer "läuft".
            _state.value = BackupState(error = error)
            notifications.remove(TransferNotifications.BACKUP)
            wakeLock.release()
        }
    }

    /** Liefert null, wenn alles gesichert ist, sonst den Grund. */
    private suspend fun backUp(pc: PairingData): String? {
        val device = config.deviceName
        val backupId = client.checkBackup(pc, device, emptyList())
            .getOrElse { return it.message ?: "PC nicht erreichbar" }.backupId
        if (backupId != config.backupId) {
            // Neuer PC oder dort zurückgesetzt: alles neu abgleichen. Vorhandenes erkennt
            // der PC an der Prüfsumme, es wird also nichts doppelt übertragen.
            index.clear()
            config.backupId = backupId
        }

        val shots = pendingShots()
        var done = 0
        var unreadable = 0
        for (group in shots.chunked(CHECK_GROUP)) {
            val hashed = group.mapNotNull { shot ->
                currentCoroutineContext().ensureActive()
                publish(done, shots.size, shot.file.name)
                hash(shot).also { if (it == null) unreadable++ }
            }
            val missing = client.checkBackup(pc, device, hashed.map { it.second })
                .getOrElse { return it.message ?: "PC nicht erreichbar" }.missing

            for ((shot, sha256) in hashed) {
                if (!config.backupEnabled) return null
                publish(done, shots.size, shot.file.name)
                if (sha256 in missing) {
                    val error = upload(pc, device, shot, sha256).exceptionOrNull()
                    if (error != null) {
                        if (BridgeClient.isRetryable(error)) return error.message ?: "Verbindung verloren"
                        unreadable++
                        continue
                    }
                }
                index.add(shot.key)
                done++
            }
        }
        return if (unreadable > 0) "$unreadable Aufnahme(n) waren nicht lesbar" else null
    }

    private suspend fun upload(
        pc: PairingData, device: String, shot: Shot, sha256: String
    ): Result<UploadResult> {
        val fields = UploadFields(uploadId = "backup-$sha256", device = device, backupSha256 = sha256)
        for (waitMs in RETRY_DELAYS_MS) {
            val result = client.uploadFile(context, pc, shot.file, fields)
            currentCoroutineContext().ensureActive()
            val error = result.exceptionOrNull() ?: return result
            if (!BridgeClient.isRetryable(error)) return result
            delay(waitMs)
        }
        return client.uploadFile(context, pc, shot.file, fields)
    }

    /** Liest die Datei einmal ganz; die Größe stimmt danach auch, wenn Android sie falsch meldet. */
    private fun hash(shot: Shot): Pair<Shot, String>? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = context.contentResolver.openInputStream(shot.file.uri)!!.use { it.copyInto(digest) }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        Shot(shot.key, shot.file.copy(size = size)) to hex
    }.getOrNull()

    private fun InputStream.copyInto(digest: MessageDigest): Long {
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) return total
            digest.update(buffer, 0, count)
            total += count
        }
    }

    private fun publish(done: Int, total: Int, fileName: String) {
        val isNew = !_state.value.running
        _state.value = BackupState(running = true, done = done, total = total, fileName = fileName)
        notifications.update(TransferNotifications.BACKUP, force = isNew) {
            notifications.progress(
                id = TransferNotifications.BACKUP,
                title = "Sichere Fotos: $done von $total",
                text = fileName,
                percent = done * 100 / total.coerceAtLeast(1)
            )
        }
    }

    private fun pendingShots(): List<Shot> {
        if (PhotoAccess.level(context) != PhotoAccess.Level.FULL) return emptyList()
        val done = index.keys()
        val shots = query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "i").toMutableList()
        if (config.backupVideos) shots += query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "v")
        return shots.filter { it.key !in done }
    }

    @Suppress("DEPRECATION") // DATA nur bis Android 9, dort gibt es RELATIVE_PATH noch nicht.
    private fun query(collection: Uri, kind: String): List<Shot> {
        val pathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            MediaStore.MediaColumns.DATA
        }
        // Was vom PC kam, muss nicht dorthin zurück.
        val conditions = mutableListOf("${MediaStore.MediaColumns.DATE_ADDED} >= ?", "$pathColumn NOT LIKE ?")
        val arguments = mutableListOf(config.backupSince.toString(), "%WLAN-Bruecke%")
        if (!config.backupAllAlbums) {
            // Samsung legt auch Screenshots unter DCIM ab.
            conditions += listOf("$pathColumn LIKE ?", "$pathColumn NOT LIKE ?")
            arguments += listOf("%DCIM/%", "%DCIM/Screenshots%")
        }

        val exact = PhotoAccess.mayReadLocation(context)
        val shots = mutableListOf<Shot>()
        context.contentResolver.query(
            collection,
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                DATE_TAKEN
            ),
            conditions.joinToString(" AND "),
            arguments.toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val size = cursor.getLong(2)
                val modified = cursor.getLong(3)
                var uri = ContentUris.withAppendedId(collection, id)
                if (exact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    uri = MediaStore.setRequireOriginal(uri)
                }
                shots += Shot(
                    // Größe und Datum gehören dazu, damit bearbeitete Fotos neu gesichert werden.
                    key = "$kind:$id:$size:$modified",
                    file = LocalFile(
                        uri = uri,
                        name = cursor.getString(1) ?: "$kind$id",
                        size = size,
                        takenAtMs = cursor.getLong(4).takeIf { it > 0 } ?: (modified * 1000)
                    )
                )
            }
        }
        return shots
    }

    companion object {
        private const val DATE_TAKEN = "datetaken"
        private const val CHECK_GROUP = 20
        private const val WAKE_LOCK_MS = 3 * 60 * 60 * 1000L
        private val RETRY_DELAYS_MS = listOf(2_000L, 5_000L)

        private val _state = MutableStateFlow(BackupState())
        val state: StateFlow<BackupState> = _state.asStateFlow()
    }
}
