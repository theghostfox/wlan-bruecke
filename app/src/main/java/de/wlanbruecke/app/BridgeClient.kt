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
import java.util.concurrent.TimeUnit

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

class BridgeClient {

    fun ping(baseUrl: String, token: String): Result<PingResult> =
        send(baseUrl, token, "/ping", "Ping fehlgeschlagen") { resp ->
            val json = resp.json()
            PingResult(
                device = json.optString("device", "Windows-PC"),
                outboxCount = json.optInt("outbox_count", 0)
            )
        }

    fun resolveDisplayName(context: Context, uri: Uri): String =
        queryFileInfo(context, uri).first

    /** Liefert Dateiname und Größe; Größe -1, wenn die Quell-App sie nicht kennt. */
    private fun queryFileInfo(context: Context, uri: Uri): Pair<String, Long> {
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
        return fileName to if (size > 0) size else -1L
    }

    fun uploadUri(
        context: Context,
        baseUrl: String,
        token: String,
        uri: Uri,
        session: String = ""
    ): Result<UploadResult> {
        val resolver = context.contentResolver
        val (fileName, fileSize) = queryFileInfo(context, uri)
        val mime = runCatching { resolver.getType(uri) }.getOrNull() ?: "application/octet-stream"

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType? = mime.toMediaTypeOrNull()
            override fun contentLength(): Long = fileSize

            override fun writeTo(sink: BufferedSink) {
                val input = resolver.openInputStream(uri)
                    ?: throw IOException("Datei konnte nicht geöffnet werden: $fileName")
                input.source().use { sink.writeAll(it) }
            }
        }

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, streamingBody)
            .addFormDataPart("session", session.trim())
            .build()

        return send(baseUrl, token, "/upload", "Upload fehlgeschlagen", body) { resp ->
            val json = resp.json()
            UploadResult(
                filename = json.optString("filename", fileName),
                size = json.optLong("size", 0L)
            )
        }
    }

    fun uploadText(baseUrl: String, token: String, text: String): Result<Unit> {
        val body = JSONObject().put("text", text).toBody()
        return send(baseUrl, token, "/upload/text", "Text-Upload fehlgeschlagen", body) {}
    }

    fun endSession(baseUrl: String, token: String, session: String, count: Int): Result<Unit> {
        val body = JSONObject().put("session", session.trim()).put("count", count).toBody()
        return send(baseUrl, token, "/session/end", "Abschluss fehlgeschlagen", body) {}
    }

    fun fetchOutbox(baseUrl: String, token: String): Result<List<OutboxItem>> =
        send(baseUrl, token, "/outbox", "Outbox-Fehler") { resp ->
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
        baseUrl: String,
        token: String,
        itemId: String,
        consumer: (InputStream) -> T
    ): Result<T> =
        send(baseUrl, token, "/outbox/${encode(itemId)}", "Download fehlgeschlagen") { resp ->
            val body = resp.body ?: throw IOException("Leere Antwort vom Server")
            body.byteStream().use(consumer)
        }

    fun ackOutbox(baseUrl: String, token: String, itemId: String): Result<Unit> =
        send(baseUrl, token, "/outbox/${encode(itemId)}/ack", "Ack fehlgeschlagen", "".toRequestBody()) {}

    fun openEventSocket(baseUrl: String, token: String, listener: WebSocketListener): WebSocket {
        // OkHttp macht aus http(s):// beim Verbindungsaufbau selbst ws(s)://.
        val req = Request.Builder().url("$baseUrl/events?token=${encode(token)}").build()
        return http.newWebSocket(req, listener)
    }

    /** Sendet eine Anfrage mit Token: GET ohne body, sonst POST. */
    private fun <T> send(
        baseUrl: String,
        token: String,
        path: String,
        errorPrefix: String,
        body: RequestBody? = null,
        read: (Response) -> T
    ): Result<T> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl$path")
            .header("X-Auth-Token", token)
            .apply { if (body != null) post(body) }
            .build()

        http.newCall(req).execute().use { resp ->
            when {
                resp.code == 401 -> throw IOException("Token abgelehnt, bitte QR-Code neu scannen")
                !resp.isSuccessful -> throw IOException("$errorPrefix (HTTP ${resp.code})")
            }
            read(resp)
        }
    }

    private fun Response.json() = JSONObject(body?.string() ?: "{}")

    private fun JSONObject.toBody() = toString().toRequestBody(jsonMediaType)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        val jsonMediaType = "application/json; charset=utf-8".toMediaType()

        // Einmal pro Prozess: App und Hintergrunddienst teilen sich Threads und Verbindungen.
        val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
        }
    }
}
