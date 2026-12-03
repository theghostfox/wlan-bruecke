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
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun ping(baseUrl: String, token: String): Result<PingResult> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/ping")
            .header("X-Auth-Token", token)
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}: ${resp.message}")
            }
            val json = JSONObject(resp.body?.string() ?: "{}")
            PingResult(
                device = json.optString("device", "Windows-PC"),
                outboxCount = json.optInt("outbox_count", 0)
            )
        }
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "upload_${System.currentTimeMillis()}.bin"
    }

    fun uploadUri(
        context: Context,
        baseUrl: String,
        token: String,
        uri: Uri,
        session: String = "",
        prefix: String = ""
    ): Result<UploadResult> = runCatching {
        val resolver = context.contentResolver
        val fileName = resolveDisplayName(context, uri)
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        var fileSize = -1L

        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) {
                    fileSize = cursor.getLong(idx)
                }
            }
        }

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType? = mime.toMediaTypeOrNull()
            override fun contentLength(): Long = fileSize

            override fun writeTo(sink: BufferedSink) {
                val input = resolver.openInputStream(uri)
                    ?: throw IOException("Datei konnte nicht geöffnet werden: $fileName")
                input.use { stream ->
                    sink.writeAll(stream.source())
                }
            }
        }

        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, streamingBody)

        if (session.isNotBlank()) {
            multipartBuilder.addFormDataPart("session", session.trim())
        }
        if (prefix.isNotBlank()) {
            multipartBuilder.addFormDataPart("prefix", prefix.trim())
        }

        val req = Request.Builder()
            .url("$baseUrl/upload")
            .header("X-Auth-Token", token)
            .post(multipartBuilder.build())
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Upload fehlgeschlagen (HTTP ${resp.code})")
            }
            val json = JSONObject(resp.body?.string() ?: "{}")
            UploadResult(
                filename = json.optString("filename", fileName),
                size = json.optLong("size", 0L)
            )
        }
    }

    fun uploadText(baseUrl: String, token: String, text: String): Result<Boolean> = runCatching {
        val payload = JSONObject().put("text", text).toString()
        val req = Request.Builder()
            .url("$baseUrl/upload/text")
            .header("X-Auth-Token", token)
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Text-Upload fehlgeschlagen (HTTP ${resp.code})")
            }
            true
        }
    }

    fun endSession(baseUrl: String, token: String, session: String, count: Int) {
        runCatching {
            val payload = JSONObject()
                .put("session", session.trim())
                .put("count", count)
                .toString()
            val req = Request.Builder()
                .url("$baseUrl/session/end")
                .header("X-Auth-Token", token)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().close()
        }
    }

    fun fetchOutbox(baseUrl: String, token: String): Result<List<OutboxItem>> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/outbox")
            .header("X-Auth-Token", token)
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Outbox-Fehler (HTTP ${resp.code})")
            }
            val root = JSONObject(resp.body?.string() ?: "{}")
            val arr = root.optJSONArray("items")
            val result = mutableListOf<OutboxItem>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    result.add(
                        OutboxItem(
                            id = obj.getString("id"),
                            kind = obj.optString("kind", "file"),
                            name = obj.optString("name", "datei"),
                            mime = obj.optString("mime", "application/octet-stream"),
                            size = obj.optLong("size", 0L),
                            createdAt = obj.optString("created_at", ""),
                            text = if (obj.has("text") && !obj.isNull("text")) obj.getString("text") else null
                        )
                    )
                }
            }
            result
        }
    }

    fun downloadOutboxStream(
        baseUrl: String,
        token: String,
        itemId: String,
        consumer: (InputStream) -> Unit
    ): Result<Unit> = runCatching {
        val encodedId = URLEncoder.encode(itemId, "UTF-8")
        val req = Request.Builder()
            .url("$baseUrl/outbox/$encodedId")
            .header("X-Auth-Token", token)
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download fehlgeschlagen (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IOException("Leere Antwort vom Server")
            body.byteStream().use(consumer)
        }
    }

    fun ackOutbox(baseUrl: String, token: String, itemId: String): Result<Boolean> = runCatching {
        val encodedId = URLEncoder.encode(itemId, "UTF-8")
        val req = Request.Builder()
            .url("$baseUrl/outbox/$encodedId/ack")
            .header("X-Auth-Token", token)
            .post("".toRequestBody(null))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Ack fehlgeschlagen (HTTP ${resp.code})")
            }
            true
        }
    }

    fun openEventSocket(
        baseUrl: String,
        token: String,
        onConnected: () -> Unit,
        onOutboxUpdated: () -> Unit,
        onDisconnected: () -> Unit
    ): WebSocket {
        val wsBase = when {
            baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://")
            baseUrl.startsWith("http://") -> "ws://" + baseUrl.removePrefix("http://")
            else -> "ws://$baseUrl"
        }
        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val req = Request.Builder()
            .url("$wsBase/events?token=$encodedToken")
            .build()

        return client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onConnected()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val event = JSONObject(text).optString("event", "")
                    if (event == "outbox_updated" || event == "connected") {
                        onOutboxUpdated()
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onDisconnected()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onDisconnected()
            }
        })
    }
}
