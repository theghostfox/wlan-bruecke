package de.wlanbruecke.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.InputStream

object MediaSaver {

    fun saveStream(context: Context, item: OutboxItem, input: InputStream): String {
        val isImage = item.mime.startsWith("image/")
        val isVideo = item.mime.startsWith("video/")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context, item, input, isImage, isVideo)
        } else {
            saveLegacy(context, item, input, isImage, isVideo)
        }
    }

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
                "${Environment.DIRECTORY_DOWNLOADS}/WLAN-Bruecke",
                "Download/WLAN-Bruecke"
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IOException("Konnte Zieldatei nicht im MediaStore anlegen.")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                input.copyTo(out, bufferSize = 64 * 1024)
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
        val dir = File(Environment.getExternalStoragePublicDirectory(baseDirType), "WLAN-Bruecke")
        if (!dir.exists()) dir.mkdirs()

        val target = uniqueFile(dir, item.name)
        try {
            target.outputStream().use { out -> input.copyTo(out, bufferSize = 64 * 1024) }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        // Ohne Scan taucht die Datei nicht in der Galerie auf.
        MediaScannerConnection.scanFile(context, arrayOf(target.path), null, null)
        return "$baseDirType/WLAN-Bruecke/${target.name}"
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
