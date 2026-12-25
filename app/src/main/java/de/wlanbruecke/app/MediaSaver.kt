package de.wlanbruecke.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Meldet nach jedem Lesen, wie viele Bytes bisher angekommen sind. */
class ProgressStream(source: InputStream, private val onProgress: (Long) -> Unit) : FilterInputStream(source) {
    private var done = 0L

    override fun read(): Int = super.read().also { if (it >= 0) report(1) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) report(it) }

    private fun report(count: Int) {
        done += count
        onProgress(done)
    }
}

object MediaSaver {

    /** Bis Android 9 ist dafür eine Freigabe nötig, danach nicht mehr. */
    fun canSave(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Einzelne Bilder und Videos kommen in ihre üblichen Ordner. Übertragene Ordner
     * bleiben dagegen zusammen unter Download, egal was sie enthalten.
     */
    fun saveStream(context: Context, item: OutboxItem, input: InputStream): String {
        val inFolder = item.folder.isNotEmpty()
        val isImage = !inFolder && item.mime.startsWith("image/")
        val isVideo = !inFolder && item.mime.startsWith("video/")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context, item, input, isImage, isVideo)
        } else {
            saveLegacy(context, item, input, isImage, isVideo)
        }
    }

    /** "/Urlaub/Tag 1" oder leer; ".." und Ähnliches fällt heraus. */
    fun subfolder(folder: String): String = folder.split('/', '\\')
        .map { it.trim() }
        .filter { part -> part.isNotEmpty() && part.any { it != '.' } }
        .joinToString("") { "/$it" }

    private fun saveViaMediaStore(
        context: Context,
        item: OutboxItem,
        input: InputStream,
        isImage: Boolean,
        isVideo: Boolean
    ): String {
        val resolver = context.contentResolver
        val (collection, relativePath, labelPrefix) = when {
            isImage -> Triple(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "${Environment.DIRECTORY_PICTURES}/WLAN-Bruecke",
                "Pictures/WLAN-Bruecke"
            )
            isVideo -> Triple(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "${Environment.DIRECTORY_MOVIES}/WLAN-Bruecke",
                "Movies/WLAN-Bruecke"
            )
            else -> Triple(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${Environment.DIRECTORY_DOWNLOADS}/WLAN-Bruecke${subfolder(item.folder)}",
                "Download/WLAN-Bruecke${subfolder(item.folder)}"
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw BridgeException("Zieldatei ließ sich auf dem Handy nicht anlegen", retryable = false)

        try {
            resolver.openOutputStream(uri)?.use { out ->
                copy(input, out)
            } ?: throw IOException("Ausgabestream konnte nicht geöffnet werden.")

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            return "$labelPrefix/${item.name}"
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(
        context: Context,
        item: OutboxItem,
        input: InputStream,
        isImage: Boolean,
        isVideo: Boolean
    ): String {
        val baseDirType = when {
            isImage -> Environment.DIRECTORY_PICTURES
            isVideo -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(baseDirType), "WLAN-Bruecke${subfolder(item.folder)}")
        if (!dir.exists()) dir.mkdirs()

        val target = uniqueFile(dir, item.name)
        try {
            target.outputStream().use { out -> copy(input, out) }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        // Ohne Scan taucht die Datei nicht in der Galerie auf.
        MediaScannerConnection.scanFile(context, arrayOf(target.path), null, null)
        return "$baseDirType/WLAN-Bruecke${subfolder(item.folder)}/${target.name}"
    }

    /** Trennt Schreibfehler (Speicher voll) von Verbindungsfehlern, die einen neuen Versuch lohnen. */
    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            try {
                output.write(buffer, 0, count)
            } catch (e: IOException) {
                throw BridgeException("Speichern auf dem Handy fehlgeschlagen: ${e.message}", retryable = false)
            }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var candidate = File(dir, name)
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$idx$ext")
            idx++
        }
        return candidate
    }
}
