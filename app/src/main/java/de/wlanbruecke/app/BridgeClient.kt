package de.wlanbruecke.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class PingResult(
    val device: String,
    val outboxCount: Int
)

data class OutboxItem(
    val id: String,
    val kind: String,
    val name: String,
    val mime: String,
    val size: Long,
    val createdAt: String,
    val text: String?,
    val folder: String = ""
) {
    /** Unterscheidet auch eine neue Datei, die denselben Namen wie eine frühere trägt. */
    val version: String get() = "$id|$size|$createdAt"
}

data class UploadResult(
    val filename: String,
    val size: Long
)

/** Eine zum Hochladen ausgewählte Datei; size ist -1, wenn die Quell-App sie nicht kennt. */
data class LocalFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val folder: String = "",
    val takenAtMs: Long = 0
)

/** Begleitangaben eines Uploads. Mit backupSha256 landet er in der Foto-Sicherung. */
data class UploadFields(
    val session: String = "",
    val uploadId: String,
    val device: String = "",
    val backupSha256: String = ""
)

data class BackupCheck(val backupId: String, val missing: Set<String>)

class BridgeException(message: String, val retryable: Boolean) : IOException(message)

class BridgeClient {

    fun ping(pc: PairingData): Result<PingResult> =
        send(pc, "/ping", "Ping fehlgeschlagen") { resp ->
            val json = resp.json()
            PingResult(
                device = json.optString("device", "Windows-PC"),
                outboxCount = json.optInt("outbox_count", 0)
            )
        }

    fun describe(context: Context, uri: Uri): LocalFile {
        var name: String? = null
        var size = 0L
        var takenAtMs = 0L
        runCatching {
            // Ohne Spaltenliste, weil manche Apps bei einer unbekannten Spalte abbrechen.
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use
                fun long(column: String): Long {
                    val index = cursor.getColumnIndex(column)
                    return if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else 0L
                }
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) name = cursor.getString(nameIndex)
                size = long(OpenableColumns.SIZE)
                takenAtMs = long("datetaken") // Fotos und Videos
                    .takeIf { it > 0 } ?: long("last_modified") // Dokumente
                    .takeIf { it > 0 } ?: (long("date_modified") * 1000)
            }
        }
        return LocalFile(
            uri = uri,
            name = name?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "upload_${System.currentTimeMillis()}.bin",
            // Manche Apps melden 0 statt "unbekannt"; OkHttp bräche den Upload dann ab.
            size = if (size > 0) size else -1L,
            takenAtMs = takenAtMs
        )
    }

    /** onProgress erhält die bisher gesendeten Bytes. */
    fun uploadFile(
        context: Context,
        pc: PairingData,
        file: LocalFile,
        fields: UploadFields,
        onProgress: (Long) -> Unit = {}
    ): Result<UploadResult> {
        val resolver = context.contentResolver
        val mime = runCatching { resolver.getType(file.uri) }.getOrNull() ?: "application/octet-stream"

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType? = mime.toMediaTypeOrNull()
            override fun contentLength(): Long = file.size

            override fun writeTo(sink: BufferedSink) {
                val input = try {
                    resolver.openInputStream(file.uri)
                } catch (_: Exception) {
                    null
                } ?: throw BridgeException("Kein Zugriff auf ${file.name}", retryable = false)

                input.source().use { source ->
                    var sent = 0L
                    while (true) {
                        val count = source.read(sink.buffer, CHUNK_BYTES)
                        if (count == -1L) break
                        sink.emitCompleteSegments()
                        sent += count
                        onProgress(sent)
                    }
                }
            }
        }

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, streamingBody)
            .addFormDataPart("session", fields.session.trim())
            .addFormDataPart("upload_id", fields.uploadId)
            .addFormDataPart("folder", file.folder)
            .addFormDataPart("taken_at", file.takenAtMs.toString())
            .apply {
                if (fields.backupSha256.isNotEmpty()) {
                    addFormDataPart("kind", "backup")
                    addFormDataPart("device", fields.device)
                    addFormDataPart("sha256", fields.backupSha256)
                }
            }
            .build()

        return send(pc, "/upload", "Upload fehlgeschlagen", body, if (fields.backupSha256.isEmpty()) TAG_UPLOAD else TAG_BACKUP) { resp ->
            val json = resp.json()
            UploadResult(
                filename = json.optString("filename", file.name),
                size = json.optLong("size", 0L)
            )
        }
    }

    fun uploadText(pc: PairingData, text: String): Result<Unit> {
        val body = JSONObject().put("text", text).toBody()
        return send(pc, "/upload/text", "Text-Upload fehlgeschlagen", body) {}
    }

    fun endSession(pc: PairingData, session: String, count: Int): Result<Unit> {
        val body = JSONObject().put("session", session.trim()).put("count", count).toBody()
        return send(pc, "/session/end", "Abschluss fehlgeschlagen", body) {}
    }

    fun fetchOutbox(pc: PairingData): Result<List<OutboxItem>> =
        send(pc, "/outbox", "Outbox-Fehler") { resp ->
            val items = resp.json().optJSONArray("items")
            List(items?.length() ?: 0) { i ->
                val obj = items!!.getJSONObject(i)
                OutboxItem(
                    id = obj.getString("id"),
                    kind = obj.optString("kind", "file"),
                    name = obj.optString("name", "datei"),
                    mime = obj.optString("mime", "application/octet-stream"),
                    size = obj.optLong("size", 0L),
                    createdAt = obj.optString("created_at", ""),
                    text = if (obj.isNull("text")) null else obj.getString("text"),
                    folder = obj.optString("folder", "")
                )
            }
        }

    fun <T> downloadOutboxStream(
        pc: PairingData,
        itemId: String,
        tag: String,
        consumer: (InputStream) -> T
    ): Result<T> =
        send(pc, "/outbox/${encode(itemId)}", "Download fehlgeschlagen", tag = tag) { resp ->
            val body = resp.body ?: throw IOException("Leere Antwort vom Server")
            body.byteStream().use(consumer)
        }

    fun ackOutbox(pc: PairingData, itemId: String): Result<Unit> =
        send(pc, "/outbox/${encode(itemId)}/ack", "Ack fehlgeschlagen", "".toRequestBody()) {}

    /** Fragt den PC, welche dieser Fotos (als SHA-256) er noch nicht hat. */
    fun checkBackup(pc: PairingData, device: String, hashes: List<String>): Result<BackupCheck> {
        val body = JSONObject().put("device", device).put("hashes", JSONArray(hashes)).toBody()
        return send(pc, "/backup/check", "Abgleich fehlgeschlagen", body, TAG_BACKUP) { resp ->
            val json = resp.json()
            val missing = json.getJSONArray("missing")
            BackupCheck(
                backupId = json.getString("backup_id"),
                missing = List(missing.length()) { missing.getString(it) }.toSet()
            )
        }
    }

    fun openEventSocket(pc: PairingData, device: String, listener: WebSocketListener): WebSocket {
        // OkHttp macht aus http(s):// beim Verbindungsaufbau selbst ws(s)://.
        val req = Request.Builder().url("${pc.baseUrl}/events?token=${encode(pc.token)}&device=${encode(device)}").build()
        return httpFor(pc).newWebSocket(req, listener)
    }

    /** Bricht laufende Anfragen einer Art ab, alle anderen laufen weiter. */
    fun cancelCalls(tag: String) {
        http.dispatcher.runningCalls().filter { it.request().tag() == tag }.forEach { it.cancel() }
    }

    /** Sendet eine Anfrage mit Token: GET ohne body, sonst POST. */
    private fun <T> send(
        pc: PairingData,
        path: String,
        errorPrefix: String,
        body: RequestBody? = null,
        tag: String? = null,
        read: (Response) -> T
    ): Result<T> = runCatching {
        val req = Request.Builder()
            .url("${pc.baseUrl}$path")
            .header("X-Auth-Token", pc.token)
            .tag(tag)
            .apply { if (body != null) post(body) }
            .build()

        try {
            httpFor(pc).newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 ->
                        throw BridgeException("Token abgelehnt, bitte QR-Code neu scannen", retryable = false)
                    !resp.isSuccessful ->
                        throw BridgeException(
                            "$errorPrefix: ${resp.detail() ?: "HTTP ${resp.code}"}",
                            retryable = resp.code >= 500
                        )
                }
                read(resp)
            }
        } catch (e: SSLException) {
            throw BridgeException("Unter dieser Adresse antwortet nicht der gekoppelte PC", retryable = true)
        }
    }

    private fun httpFor(pc: PairingData): OkHttpClient =
        if (pc.fingerprint.isEmpty()) http
        else pinned.getOrPut(pc.fingerprint) { http.pinnedTo(pc.fingerprint) }

    /** Klartext-Begründung des PCs, etwa "Festplatte am PC ist voll". */
    private fun Response.detail(): String? =
        runCatching { json().optString("detail").ifBlank { null } }.getOrNull()

    private fun Response.json() = JSONObject(body?.string() ?: "{}")

    private fun JSONObject.toBody() = toString().toRequestBody(jsonMediaType)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val TAG_UPLOAD = "upload"
        const val TAG_DOWNLOAD = "download"
        const val TAG_BACKUP = "backup"
        private const val CHUNK_BYTES = 64 * 1024L
        private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

        /** Verbindungsfehler lohnen einen neuen Versuch, abgelehnte Anfragen nicht. */
        fun isRetryable(error: Throwable): Boolean = when (error) {
            is BridgeException -> error.retryable
            else -> error is IOException
        }

        // Einmal pro Prozess: App und Hintergrunddienst teilen sich Threads und Verbindungen.
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
        }

        // newBuilder() übernimmt Threads und Verbindungen, nur die TLS-Prüfung ist eigen.
        private val pinned = ConcurrentHashMap<String, OkHttpClient>()
    }
}
