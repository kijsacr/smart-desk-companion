package com.smartdesk.companion.phone.hub

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.smartdesk.companion.shared.HubClipboardItem
import com.smartdesk.companion.shared.HubItem
import com.smartdesk.companion.shared.ParsedTailnetEndpoint
import com.smartdesk.companion.shared.TailnetAddressValidator
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class HubItemsResponse(
    val rev: Int,
    val items: List<HubItem>
)

data class HubClipboardResponse(
    val rev: Int,
    val autoSync: Boolean,
    val items: List<HubClipboardItem>
)

data class HubPollResponse(
    val rev: Int,
    val changed: Boolean
)

/**
 * OkHttp client for the Tailscale Share Hub.
 *
 * Enforces in code (via an OkHttp interceptor) that every request targets ONLY a
 * validated Tailscale host (100.64.0.0/10 or *.ts.net). Never uses Firebase.
 */
class HubApiClient {

    private val tailnetGuardInterceptor = Interceptor { chain ->
        val req = chain.request()
        val host = req.url.host
        if (!TailnetAddressValidator.isAllowedTailnetHost(host)) {
            throw IOException("Blocked non-Tailscale host: $host")
        }
        chain.proceed(req)
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(tailnetGuardInterceptor)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val pollClient: OkHttpClient = client.newBuilder()
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private val streamClient: OkHttpClient = client.newBuilder()
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS)
        .build()

    fun checkHealth(endpoint: ParsedTailnetEndpoint): Boolean {
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/health")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optBoolean("ok", false)
            }
        }.getOrDefault(false)
    }

    fun listItems(endpoint: ParsedTailnetEndpoint, token: String): HubItemsResponse {
        val req = authedRequest("${endpoint.baseUrl}/api/items", token).get().build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
            val obj = JSONObject(resp.body?.string().orEmpty())
            val rev = obj.optInt("rev", 0)
            val arr = obj.optJSONArray("items") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(parseHubItem(o))
                }
            }
            return HubItemsResponse(rev = rev, items = list)
        }
    }

    fun poll(
        endpoint: ParsedTailnetEndpoint,
        token: String,
        sinceRev: Int,
        timeoutSec: Int = 25
    ): HubPollResponse {
        val req = authedRequest(
            "${endpoint.baseUrl}/api/poll?since=$sinceRev&timeout=$timeoutSec",
            token
        ).get().build()
        pollClient.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
            val obj = JSONObject(resp.body?.string().orEmpty())
            return HubPollResponse(
                rev = obj.optInt("rev", sinceRev),
                changed = obj.optBoolean("changed", false)
            )
        }
    }

    /**
     * Streams a local [File] directly to `PUT /api/files?name=...&source=phone`
     * without loading the file into memory.
     */
    fun uploadFileStream(
        endpoint: ParsedTailnetEndpoint,
        token: String,
        file: File,
        displayName: String,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): HubItem {
        val totalSize = file.length()
        val encodedName = URLEncoder.encode(sanitizeUploadName(displayName), "UTF-8")
            .replace("+", "%20")
        val body = object : RequestBody() {
            override fun contentType() = OCTET_STREAM
            override fun contentLength(): Long = totalSize
            override fun writeTo(sink: BufferedSink) {
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    var lastNotify = 0L
                    while (true) {
                        val read = fis.read(buf)
                        if (read == -1) break
                        sink.write(buf, 0, read)
                        sent += read
                        val now = System.currentTimeMillis()
                        if (now - lastNotify >= 250L || sent == totalSize) {
                            lastNotify = now
                            onProgress(sent, totalSize)
                        }
                    }
                }
            }
        }
        val req = authedRequest("${endpoint.baseUrl}/api/files?name=$encodedName&source=phone", token)
            .put(body)
            .build()
        streamClient.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
            val obj = JSONObject(resp.body?.string().orEmpty())
            return parseHubItem(obj.getJSONObject("item"))
        }
    }

    /**
     * Streams a content [Uri] directly to `PUT /api/files` when its byte length is known;
     * if size is unknown, stages to a bounded cache temp file first so Content-Length is exact.
     */
    fun uploadUriStream(
        context: Context,
        endpoint: ParsedTailnetEndpoint,
        token: String,
        uri: Uri,
        displayName: String,
        knownSize: Long,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): HubItem {
        if (knownSize >= 0L) {
            val encodedName = URLEncoder.encode(sanitizeUploadName(displayName), "UTF-8")
                .replace("+", "%20")
            val body = object : RequestBody() {
                override fun contentType() = OCTET_STREAM
                override fun contentLength(): Long = knownSize
                override fun writeTo(sink: BufferedSink) {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("Cannot open content URI")
                    stream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var sent = 0L
                        var lastNotify = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            sink.write(buf, 0, read)
                            sent += read
                            val now = System.currentTimeMillis()
                            if (now - lastNotify >= 250L || sent == knownSize) {
                                lastNotify = now
                                onProgress(sent, knownSize)
                            }
                        }
                    }
                }
            }
            val req = authedRequest("${endpoint.baseUrl}/api/files?name=$encodedName&source=phone", token)
                .put(body)
                .build()
            streamClient.newCall(req).execute().use { resp ->
                ensureSuccess(resp.code, resp.message)
                val obj = JSONObject(resp.body?.string().orEmpty())
                return parseHubItem(obj.getJSONObject("item"))
            }
        }

        // Unknown size: stage to bounded temp file (max 512 MiB) so Content-Length is known.
        val tmpDir = File(context.cacheDir, "sharehub_tmp").apply { mkdirs() }
        val tmpFile = File.createTempFile("upload_", ".bin", tmpDir)
        try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Cannot open content URI")
            var total = 0L
            stream.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_UNKNOWN_SIZE_CACHE_BYTES) {
                            throw IOException("File exceeds 512 MB unknown-size staging limit")
                        }
                        fos.write(buf, 0, read)
                    }
                }
            }
            return uploadFileStream(endpoint, token, tmpFile, displayName, onProgress)
        } finally {
            tmpFile.delete()
        }
    }

    fun downloadToCache(
        context: Context,
        endpoint: ParsedTailnetEndpoint,
        token: String,
        item: HubItem
    ): File {
        val dir = File(File(context.cacheDir, "sharehub"), item.id).apply { mkdirs() }
        val safeName = sanitizeUploadName(item.name)
        val outFile = File(dir, safeName)
        if (outFile.isFile && outFile.length() == item.size && item.size > 0L) {
            return outFile
        }
        val tmpFile = File(dir, "$safeName.part")
        val req = authedRequest("${endpoint.baseUrl}/api/files/${item.id}", token).get().build()
        streamClient.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
            val input = resp.body?.byteStream() ?: throw IOException("Empty download body")
            input.use { stream ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read == -1) break
                        fos.write(buf, 0, read)
                    }
                }
            }
        }
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        return outFile
    }

    fun saveToDownloads(
        context: Context,
        endpoint: ParsedTailnetEndpoint,
        token: String,
        item: HubItem
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, sanitizeUploadName(item.name))
            put(MediaStore.Downloads.MIME_TYPE, item.mime.ifBlank { "application/octet-stream" })
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/SmartDesk"
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create MediaStore Download entry")
        try {
            val req = authedRequest("${endpoint.baseUrl}/api/files/${item.id}", token).get().build()
            streamClient.newCall(req).execute().use { resp ->
                ensureSuccess(resp.code, resp.message)
                val input = resp.body?.byteStream() ?: throw IOException("Empty response body")
                val out = resolver.openOutputStream(uri)
                    ?: throw IOException("Could not open Downloads output stream")
                input.use { stream ->
                    out.use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = stream.read(buf)
                            if (read == -1) break
                            fos.write(buf, 0, read)
                        }
                    }
                }
            }
            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    fun deleteItem(endpoint: ParsedTailnetEndpoint, token: String, itemId: String) {
        val req = authedRequest("${endpoint.baseUrl}/api/items/$itemId", token).delete().build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
        }
    }

    // ---- Clipboard API ----

    fun listClipboard(endpoint: ParsedTailnetEndpoint, token: String): HubClipboardResponse {
        val req = authedRequest("${endpoint.baseUrl}/api/clipboard", token).get().build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
            val obj = JSONObject(resp.body?.string().orEmpty())
            val rev = obj.optInt("rev", 0)
            val autoSync = obj.optBoolean("autoSync", true)
            val arr = obj.optJSONArray("items") ?: JSONArray()
            val items = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(parseClipboardItem(o))
                }
            }
            return HubClipboardResponse(rev = rev, autoSync = autoSync, items = items)
        }
    }

    fun postClipboard(endpoint: ParsedTailnetEndpoint, token: String, text: String): HubClipboardItem {
        val payload = JSONObject().apply {
            put("text", text)
            put("origin", "phone")
        }.toString()
        val req = authedRequest("${endpoint.baseUrl}/api/clipboard", token)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
            val obj = JSONObject(resp.body?.string().orEmpty())
            return parseClipboardItem(obj.getJSONObject("item"))
        }
    }

    fun deleteClipboardItem(endpoint: ParsedTailnetEndpoint, token: String, clipId: String) {
        val req = authedRequest("${endpoint.baseUrl}/api/clipboard/$clipId", token).delete().build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
        }
    }

    fun clearClipboard(endpoint: ParsedTailnetEndpoint, token: String) {
        val req = authedRequest("${endpoint.baseUrl}/api/clipboard", token).delete().build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
        }
    }

    fun togglePinClipboard(endpoint: ParsedTailnetEndpoint, token: String, clipId: String) {
        val req = authedRequest("${endpoint.baseUrl}/api/clipboard/$clipId/pin", token)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
            ensureSuccess(resp.code, resp.message)
        }
    }

    private fun authedRequest(url: String, token: String): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")

    private fun ensureSuccess(code: Int, message: String) {
        if (code == 401) throw IOException("Unauthorized (invalid hub token)")
        if (code !in 200..299) throw IOException("Hub HTTP $code: $message")
    }

    private fun parseHubItem(o: JSONObject): HubItem = HubItem(
        id = o.optString("id"),
        name = o.optString("name", "file"),
        size = o.optLong("size", 0L),
        mime = o.optString("mime", "application/octet-stream"),
        source = o.optString("source", "pc"),
        createdAt = o.optLong("createdAt", 0L),
        status = o.optString("status", "ready")
    )

    private fun parseClipboardItem(o: JSONObject): HubClipboardItem = HubClipboardItem(
        id = o.optString("id"),
        text = o.optString("text"),
        origin = o.optString("origin", "pc"),
        sha256 = o.optString("sha256"),
        createdAt = o.optLong("createdAt", 0L),
        pinned = o.optBoolean("pinned", false)
    )

    companion object {
        private val OCTET_STREAM = "application/octet-stream".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_UNKNOWN_SIZE_CACHE_BYTES = 512L * 1024L * 1024L

        fun sanitizeUploadName(raw: String): String {
            var name = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            name = name.replace(Regex("[\\x00-\\x1f\\x7f]"), "_").replace("..", "_")
            while (name.startsWith('.')) {
                name = name.substring(1)
            }
            return name.ifBlank { "shared_file.bin" }
        }
    }
}
