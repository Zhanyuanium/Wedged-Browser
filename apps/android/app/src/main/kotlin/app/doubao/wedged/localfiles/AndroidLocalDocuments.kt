package app.doubao.wedged.localfiles

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.WebResourceResponse
import androidx.compose.runtime.mutableStateMapOf
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.Ui
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun DocumentResponse.toWebResponse(): WebResourceResponse = try {
    WebResourceResponse(type.mime, type.charset, status, reason, headers, body)
} catch (failure: Exception) {
    try { body.close() } catch (_: Exception) {}
    throw failure
}

internal fun AssetFileDescriptor.respond(type: DocumentType, range: String?, fallbackSize: Long? = null): DocumentResponse {
    try {
        val size = length.takeIf { it >= 0 } ?: fallbackSize
        // createInputStream respects the provider's start offset and owns the descriptor.
        return streamResponse(type, size, range, createInputStream())
    } catch (failure: Exception) {
        try { close() } catch (_: Exception) {}
        throw failure
    }
}

/** Sources live only in this process. The engine sees an opaque, per-open HTTPS address. */
internal class AndroidLocalDocuments(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val privateRoots = listOf(
        File(context.applicationInfo.dataDir),
        context.createDeviceProtectedStorageContext().dataDir,
        File("/data/data/" + context.packageName),
        File("/data/user/0/" + context.packageName),
    )
    val tabs = mutableStateMapOf<String, LocalDocument>()

    suspend fun prepare(source: DocumentSource): LocalDocument = withContext(Dispatchers.IO) {
        when (source) {
            is DocumentSource.Text -> LocalDocument(source, Ui["page.share"], DocumentType("text/plain", "UTF-8"))
            is DocumentSource.Location -> {
                if (source.uri.startsWith("content:", true)) {
                    val uri = Uri.parse(source.uri).normalizeScheme()
                    // Metadata is optional. An opaque URI can still be opened without query access.
                    val name = runCatching {
                        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: uri.lastPathSegment?.substringAfter('/')?.takeIf { it.isNotBlank() } ?: Ui["file.openLocal"]
                    val mime = runCatching { resolver.getType(uri) }.getOrNull()
                    LocalDocument(source, name.filterNot(Char::isISOControl).take(255), documentType(name, mime, source.mime))
                } else {
                    val path = localFilePath(source.uri)
                    LocalDocument(source, source.uri, documentType(path.orEmpty(), null, source.mime))
                }
            }
            DocumentSource.Expired -> error("A restored document needs its original virtual host")
        }
    }

    /** Called on Main, after acquiring a current tab lease. Reads run on the request thread. */
    fun attach(host: WebViewHost, lease: WebViewLease, document: LocalDocument): AutoCloseable {
        require(lease.owner.role == SurfaceRole.Tab && host.isCurrent(lease))
        return host.registerGet(lease, Uri.parse(document.origin), GetHandler { request ->
            val uri = request.url
            if (!host.isCurrent(lease) || !document.acceptsRequest(
                    request.method, request.isForMainFrame, uri.scheme, uri.encodedAuthority, uri.encodedPath,
                )
            ) {
                return@GetHandler WebResourceResponse(
                    "text/plain", null, 404, "Not Found", mapOf("Cache-Control" to "no-store"),
                    byteArrayOf().inputStream(),
                )
            }
            val range = request.requestHeaders.entries.firstOrNull { it.key.equals("Range", true) }?.value
            val response = read(document, range)
            if (host.isCurrent(lease)) document.failed.value = response.status >= 400
            response.copy(headers = response.headers + mapOf(
                "X-Content-Type-Options" to "nosniff",
                "Referrer-Policy" to "no-referrer",
            )).toWebResponse()
        })
    }

    private fun read(document: LocalDocument, range: String?): DocumentResponse {
        val source = document.source
        if (source == DocumentSource.Expired) return errorResponse(DocumentError.Expired, document.label)
        val type = document.type ?: return errorResponse(DocumentError.Unsupported, document.label)
        if (source is DocumentSource.Text) {
            val bytes = source.value.encodeToByteArray()
            return streamResponse(type, bytes.size.toLong(), range, bytes.inputStream())
        }
        require(source is DocumentSource.Location)
        val content = source.uri.startsWith("content:", true)
        return try {
            if (content) {
                val uri = Uri.parse(source.uri).normalizeScheme()
                require(!uri.authority.isNullOrBlank())
                val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException()
                descriptor.respond(type, range)
            } else {
                val path = requireNotNull(localFilePath(source.uri))
                val file = checkedFile(File(path), privateRoots)
                val stat = Os.stat(file.path)
                require(OsConstants.S_ISREG(stat.st_mode))
                val input = FileInputStream(file)
                try {
                    // Reject replacements between path validation and opening the descriptor.
                    val opened = Os.fstat(input.fd)
                    if (opened.st_dev != stat.st_dev || opened.st_ino != stat.st_ino ||
                        !OsConstants.S_ISREG(opened.st_mode) ||
                        checkedFile(file, privateRoots) != file
                    ) throw SecurityException("File changed")
                    streamResponse(type, opened.st_size, range, input)
                } catch (failure: Exception) {
                    try { input.close() } catch (_: Exception) {}
                    throw failure
                }
            }
        } catch (failure: Exception) {
            val error = documentError(failure, content) { cause ->
                (cause as? ErrnoException)?.let { OsConstants.errnoName(it.errno) }
            }
            errorResponse(error, document.label)
        }
    }
}
