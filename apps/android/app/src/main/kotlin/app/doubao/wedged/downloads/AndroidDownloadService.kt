package app.doubao.wedged.downloads

import android.app.DownloadManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import app.doubao.wedged.PROFILE
import app.doubao.wedged.core.DownloadRecord
import app.doubao.wedged.core.DownloadService
import app.doubao.wedged.core.DownloadState
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val filenameParameter = Regex(
    """(?:^|;)\s*filename(\*?)\s*=\s*(?:"([^"]*)"|([^;]*))""", RegexOption.IGNORE_CASE,
)

internal fun safeFileName(name: String): String? =
    name.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || it in ":*?\"<>|" }
        .trim { it.isWhitespace() || it == '.' }
        .takeIf { it.isNotEmpty() }

internal fun dispositionFileName(header: String?): String? {
    var plain: String? = null
    for (match in filenameParameter.findAll(header.orEmpty())) {
        val (extended, quoted, unquoted) = match.destructured
        val value = quoted.ifEmpty { unquoted.trim() }
        if (extended.isEmpty()) {
            plain = safeFileName(value)
        } else {
            val parts = value.split('\'', limit = 3)
            if (parts.size != 3 || !parts[0].equals("UTF-8", ignoreCase = true)) continue
            val decoded = runCatching { percentDecode(parts[2]).decodeToString(throwOnInvalidSequence = true) }
                .getOrNull() ?: continue
            safeFileName(decoded)?.let { return it }
        }
    }
    return plain
}

// URI payloads are bytes. A literal '+' is not an HTML form space.
private fun percentDecode(value: String): ByteArray {
    val bytes = value.encodeToByteArray()
    if ('%' !in value) return bytes
    var read = 0
    var written = 0
    while (read < bytes.size) {
        val byte = bytes[read++]
        if (byte == '%'.code.toByte()) {
            require(read + 1 < bytes.size)
            val high = bytes[read++].toInt().toChar().digitToInt(16)
            val low = bytes[read++].toInt().toChar().digitToInt(16)
            bytes[written++] = (high * 16 + low).toByte()
        } else {
            bytes[written++] = byte
        }
    }
    return bytes.copyOf(written)
}

internal data class InlinePayload(val mime: String?, val bytes: ByteArray)

internal fun decodeInlinePayload(payload: String): InlinePayload {
    val dataUri = payload.startsWith("data:", ignoreCase = true)
    val comma = if (dataUri) payload.indexOf(',') else -1
    require(!dataUri || comma >= 5) { "Missing data URI separator" }
    val metadata = if (dataUri) payload.substring(5, comma) else ""
    val mime = metadata.substringBefore(';').takeIf { '/' in it }
    val data = payload.substring(comma + 1)
    if (dataUri && !metadata.endsWith(";base64", ignoreCase = true)) {
        return InlinePayload(mime ?: "text/plain", percentDecode(data))
    }
    val encoded = if ('%' in data) percentDecode(data).decodeToString() else data
    val compact = if (encoded.any { it.isWhitespace() }) encoded.filterNot { it.isWhitespace() } else encoded
    return InlinePayload(mime, Base64.getDecoder().decode(compact))
}

internal fun downloadReferer(page: String?, target: String): String? {
    val source = page?.toHttpUrlOrNull() ?: return null
    val destination = target.toHttpUrlOrNull() ?: return null
    if (source.isHttps && !destination.isHttps) return null
    val clean = source.newBuilder().username("").password("").fragment(null)
    if (source.scheme != destination.scheme || source.host != destination.host || source.port != destination.port) {
        clean.encodedPath("/").query(null)
    }
    return clean.build().toString()
}

private val DownloadState.active: Boolean
    get() = this == DownloadState.Queued || this == DownloadState.Running || this == DownloadState.Paused

internal val DownloadRecord.activeSystemId: Long?
    get() = if (state.active) id.toLongOrNull() else null

private fun systemState(status: Int): DownloadState = when (status) {
    DownloadManager.STATUS_PENDING -> DownloadState.Queued
    DownloadManager.STATUS_RUNNING -> DownloadState.Running
    DownloadManager.STATUS_PAUSED -> DownloadState.Paused
    DownloadManager.STATUS_SUCCESSFUL -> DownloadState.Succeeded
    DownloadManager.STATUS_FAILED -> DownloadState.Failed
    else -> DownloadState.Cancelled
}

internal fun downloadFailureReason(state: DownloadState, reason: Int): String? {
    if (state != DownloadState.Failed) return null
    return when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "存储空间不足"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "存储设备不可用"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "文件已存在"
        DownloadManager.ERROR_FILE_ERROR -> "无法写入文件"
        DownloadManager.ERROR_CANNOT_RESUME -> "无法续传，请重新下载"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "网络数据错误"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "重定向次数过多"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "服务器返回了无法处理的 HTTP 响应"
        in 400..599 -> "HTTP 错误 $reason"
        else -> "下载失败，请稍后重试"
    }
}

internal fun downloadPauseReason(reason: Int) = when (reason) {
    DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "等待网络连接"
    DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "等待 Wi-Fi 连接"
    DownloadManager.PAUSED_WAITING_TO_RETRY -> "等待重试"
    else -> "下载已暂停"
}

// Persist the public record only. Request headers and inline data never enter preferences.
internal fun encodeDownloads(records: List<DownloadRecord>): String = buildJsonArray {
    for (item in records) add(buildJsonObject {
        put("id", item.id)
        put("fileName", item.fileName)
        put("url", item.url)
        put("mimeType", item.mimeType)
        put("bytesDownloaded", item.bytesDownloaded)
        put("totalBytes", item.totalBytes)
        put("state", item.state.name)
        put("localUri", item.localUri)
        put("failureReason", item.failureReason)
        put("createdAtMillis", item.createdAtMillis)
    })
}.toString()

internal fun decodeDownloads(json: String?): List<DownloadRecord> {
    if (json.isNullOrBlank()) return emptyList()
    val rows = runCatching { Json.parseToJsonElement(json).jsonArray }.getOrNull() ?: return emptyList()
    return rows.mapNotNull { row ->
        runCatching {
            val item = row.jsonObject
            fun field(key: String) = item.getValue(key).jsonPrimitive
            val state = DownloadState.valueOf(field("state").content)
            DownloadRecord(
                id = field("id").content,
                fileName = field("fileName").content,
                url = field("url").content,
                mimeType = item["mimeType"]?.jsonPrimitive?.contentOrNull,
                bytesDownloaded = field("bytesDownloaded").long,
                totalBytes = field("totalBytes").long,
                state = state,
                localUri = item["localUri"]?.jsonPrimitive?.contentOrNull,
                failureReason = item["failureReason"]?.jsonPrimitive?.contentOrNull.takeIf { state == DownloadState.Failed },
                createdAtMillis = field("createdAtMillis").long,
            )
        }.getOrNull()
    }
}

internal class AndroidDownloadService(private val context: Context) : DownloadService {
    private val manager = checkNotNull(context.getSystemService(DownloadManager::class.java))
    private val preferences = context.getSharedPreferences("wedged_downloads", Context.MODE_PRIVATE)
    // Serialize query results, insertions and removals so a stale cursor cannot resurrect an item.
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private var poll: Job? = null
    private val records = MutableStateFlow<List<DownloadRecord>>(emptyList())
    private val events = MutableSharedFlow<String>(extraBufferCapacity = 32)
    override val downloads = records.asStateFlow()
    override val notifications = events.asSharedFlow()

    init {
        scope.launch {
            records.value = decodeDownloads(preferences.getString("records", null))
            syncDownloads()
            startPolling()
        }
    }

    private fun publish(items: List<DownloadRecord>, persist: Boolean = true) {
        records.value = items
        if (persist) preferences.edit().putString("records", encodeDownloads(items)).apply()
    }

    private fun startPolling() {
        if (poll?.isActive == true || records.value.none { it.activeSystemId != null }) return
        poll = scope.launch {
            while (records.value.any { it.activeSystemId != null }) {
                delay(350)
                syncDownloads()
            }
        }
    }

    override fun enqueueHttpDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        referer: String?,
    ) {
        // ProfileStore is accessed on the WebView thread. Read cookies on the IO lane.
        val cookies = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getProfile(PROFILE)?.cookieManager
        } else null
        scope.launch {
            val name = dispositionFileName(contentDisposition)
                ?: safeFileName(URLUtil.guessFileName(url, null, mimeType)) ?: "download"
            val result = runCatching {
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setTitle(name)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                    val cookie = (cookies ?: CookieManager.getInstance()).getCookie(url)
                    if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                    if (!userAgent.isNullOrBlank() && userAgent.none { it.isISOControl() }) {
                        addRequestHeader("User-Agent", userAgent)
                    }
                    downloadReferer(referer, url)?.let { addRequestHeader("Referer", it) }
                    try {
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                    } catch (_: RuntimeException) {
                        setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name)
                    }
                }
                manager.enqueue(request)
            }
            val item = DownloadRecord(
                id = result.getOrNull()?.toString() ?: UUID.randomUUID().toString(),
                fileName = name, url = url, mimeType = mimeType, bytesDownloaded = 0, totalBytes = -1,
                state = if (result.isSuccess) DownloadState.Queued else DownloadState.Failed,
                failureReason = if (result.isFailure) "无法启动系统下载" else null,
                createdAtMillis = System.currentTimeMillis(),
            )
            publish(listOf(item) + records.value)
            if (result.isFailure) {
                events.tryEmit("下载失败: $name")
                return@launch
            }
            events.tryEmit("已开始下载: $name")
            startPolling()
        }
    }

    override fun refresh() {
        scope.launch { syncDownloads() }
    }

    private fun syncDownloads() {
        val pending = records.value.mapNotNull { item -> item.activeSystemId?.let { it to item } }.toMap()
        if (pending.isEmpty()) return
        val query = DownloadManager.Query().setFilterById(*pending.keys.toLongArray())
        val results = mutableMapOf<String, DownloadRecord>()
        try {
            manager.query(query)?.use { cursor ->
                fun long(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
                while (cursor.moveToNext()) {
                    val item = pending[long(DownloadManager.COLUMN_ID)] ?: continue
                    val state = systemState(long(DownloadManager.COLUMN_STATUS).toInt())
                    val reason = long(DownloadManager.COLUMN_REASON).toInt()
                    if (state == DownloadState.Paused && item.state != state) {
                        events.tryEmit("${downloadPauseReason(reason)}: ${item.fileName}")
                    }
                    results[item.id] = item.copy(
                        bytesDownloaded = long(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                        totalBytes = long(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
                        state = state,
                        localUri = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)),
                        failureReason = downloadFailureReason(state, reason),
                    )
                }
            } ?: return
        } catch (_: RuntimeException) {
            return // A transient provider failure should not cancel the polling job.
        }
        var stateChanged = false
        val updated = records.value.map { item ->
            if (item.activeSystemId == null) return@map item
            val next = results[item.id] ?: item.copy(state = DownloadState.Cancelled)
            if (next.state != item.state) stateChanged = true
            next
        }
        // DownloadManager supplies current byte counts on restore. Avoid writing the list every 350 ms.
        publish(updated, persist = stateChanged)
        for (item in results.values) {
            when (item.state) {
                DownloadState.Succeeded -> events.tryEmit("下载完成: ${item.fileName}")
                DownloadState.Failed -> events.tryEmit("下载失败: ${item.fileName}")
                else -> Unit
            }
        }
    }

    // Once the listener hands us the payload, closing its tab must not lose the saved record.
    override suspend fun saveInlineDownload(
        suggestedName: String?,
        mimeType: String?,
        base64Payload: String,
        sourceUrl: String,
    ): DownloadRecord = scope.async(Dispatchers.IO) {
        val payload = runCatching { decodeInlinePayload(base64Payload) }
        val mime = mimeType?.takeIf { it.isNotBlank() } ?: payload.getOrNull()?.mime ?: "application/octet-stream"
        val name = suggestedName?.let(::safeFileName)
            ?: safeFileName(URLUtil.guessFileName("https://localhost/download", null, mime)) ?: "download"
        val result = payload.mapCatching { saveBytes(name, mime, it.bytes) }
        val size = payload.getOrNull()?.bytes?.size?.toLong() ?: 0L
        withContext(worker) {
            val saved = DownloadRecord(
                id = UUID.randomUUID().toString(), fileName = name, url = sourceUrl, mimeType = mime,
                bytesDownloaded = if (result.isSuccess) size else 0L, totalBytes = size,
                state = if (result.isSuccess) DownloadState.Succeeded else DownloadState.Failed,
                localUri = result.getOrNull()?.toString(),
                failureReason = when {
                    payload.isFailure -> "无法解析下载数据"
                    result.isFailure -> "无法保存文件"
                    else -> null
                },
                createdAtMillis = System.currentTimeMillis(),
            )
            publish(listOf(saved) + records.value)
            events.tryEmit(if (result.isSuccess) "下载完成: $name" else "下载失败: $name")
            saved
        }
    }.await()

    private fun saveBytes(name: String, mime: String, bytes: ByteArray): Uri {
        val resolver = context.contentResolver
        var pending: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            pending = uri
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            return uri
        } catch (_: Exception) {
            try {
                if (pending != null) resolver.delete(pending, null, null)
            } catch (_: RuntimeException) {
                // MediaStore may be unavailable during cleanup too.
            }
        }
        val folder = checkNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS))
        val file = File(folder, name)
        val target = if (file.createNewFile()) file else File.createTempFile("copy-", "-$name", folder)
        try {
            target.writeBytes(bytes)
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        return Uri.Builder().scheme("content").authority("${context.packageName}.inline-downloads")
            .appendPath(target.name).build()
    }

    override fun openDownload(id: String): Boolean {
        val item = records.value.firstOrNull { it.id == id && it.state == DownloadState.Succeeded } ?: return false
        val uri = id.toLongOrNull()?.let { runCatching { manager.getUriForDownloadedFile(it) }.getOrNull() }
            ?: item.localUri?.let(Uri::parse)
        if (uri?.scheme == "content") {
            val opened = runCatching {
                val view = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, item.mimeType ?: context.contentResolver.getType(uri) ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(view)
            }
            if (opened.isSuccess) return true
        }
        return runCatching {
            context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }

    override fun removeDownload(id: String) {
        scope.launch {
            val item = records.value.firstOrNull { it.id == id } ?: return@launch
            val systemId = item.activeSystemId
            if (systemId != null) {
                // The file may have completed since the last poll. remove() also deletes completed files.
                val query = DownloadManager.Query().setFilterById(systemId)
                try {
                    val stillActive = checkNotNull(manager.query(query)).use { cursor ->
                        cursor.moveToFirst() &&
                            systemState(cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))).active
                    }
                    if (stillActive) manager.remove(systemId)
                } catch (_: RuntimeException) {
                    events.tryEmit("无法取消下载: ${item.fileName}")
                    return@launch
                }
            }
            publish(records.value.filterNot { it.id == id })
        }
    }
}

/** Read-only URI grants for app-specific Downloads when MediaStore is unavailable. */
class InlineDownloadProvider : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File {
        val root = checkNotNull(requireContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS))
        val file = File(root, uri.pathSegments.single()).canonicalFile
        require(file.parentFile == root.canonicalFile && file.isFile)
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(uri.lastPathSegment?.substringAfterLast('.')?.lowercase())
            ?: "application/octet-stream"

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): MatrixCursor {
        val target = file(uri)
        val values = mapOf(OpenableColumns.DISPLAY_NAME to target.name, OpenableColumns.SIZE to target.length())
        val columns = projection?.filter { it in values } ?: values.keys
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(columns.map { values[it] }) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
