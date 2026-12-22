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
    val text: String?
)

data class UploadResult(
    val filename: String,
    val size: Long
)

/** Eine zum Hochladen ausgewählte Datei; size ist -1, wenn die Quell-App sie nicht kennt. */
data class LocalFile(val uri: Uri, val name: String, val size: Long)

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
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        val fileName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "upload_${System.currentTimeMillis()}.bin"
        // Manche Apps melden 0 statt "unbekannt"; OkHttp bräche den Upload dann ab.
        return LocalFile(uri, fileName, if (size > 0) size else -1L)
    }

    /** onProgress erhält die bisher gesendeten Bytes. */
    fun uploadFile(
        context: Context,
        pc: PairingData,
        file: LocalFile,
        session: String,
        uploadId: String,
        onProgress: (Long) -> Unit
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
            .addFormDataPart("session", session.trim())
            .addFormDataPart("upload_id", uploadId)
            .build()

        return send(pc, "/upload", "Upload fehlgeschlagen", body, tag = UPLOAD_TAG) { resp ->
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
                    text = if (obj.isNull("text")) null else obj.getString("text")
                )
            }
        }

    fun <T> downloadOutboxStream(
        pc: PairingData,
        itemId: String,
        consumer: (InputStream) -> T
    ): Result<T> =
        send(pc, "/outbox/${encode(itemId)}", "Download fehlgeschlagen") { resp ->
            val body = resp.body ?: throw IOException("Leere Antwort vom Server")
            body.byteStream().use(consumer)
        }

    fun ackOutbox(pc: PairingData, itemId: String): Result<Unit> =
        send(pc, "/outbox/${encode(itemId)}/ack", "Ack fehlgeschlagen", "".toRequestBody()) {}

    fun openEventSocket(pc: PairingData, listener: WebSocketListener): WebSocket {
        // OkHttp macht aus http(s):// beim Verbindungsaufbau selbst ws(s)://.
        val req = Request.Builder().url("${pc.baseUrl}/events?token=${encode(pc.token)}").build()
        return httpFor(pc).newWebSocket(req, listener)
    }

    /** Bricht laufende Uploads ab, andere Anfragen laufen weiter. */
    fun cancelUploads() {
        http.dispatcher.runningCalls().filter { it.request().tag() == UPLOAD_TAG }.forEach { it.cancel() }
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
                        throw BridgeException("$errorPrefix (HTTP ${resp.code})", retryable = resp.code >= 500)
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

    private fun Response.json() = JSONObject(body?.string() ?: "{}")

    private fun JSONObject.toBody() = toString().toRequestBody(jsonMediaType)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val UPLOAD_TAG = "upload"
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
