package app.doubao.wedged.localfiles

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Columns
import android.provider.OpenableColumns
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import app.doubao.wedged.core.*
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION

private fun LocalProjectInfo.validatedEntry(): String {
    require(folderHash.matches(Regex("[a-f0-9]{1,63}")) && virtualHost == "$folderHash.local.androidplatform.net")
    val url = entryUrl.toHttpUrl()
    require(url.isHttps && url.host == virtualHost && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty())
    return requireNotNull(relativePath(Uri.parse(entryUrl).encodedPath.orEmpty()))
}

fun folderPicker(initial: Uri? = null): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
    .addFlags(READ or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    .apply { if (initial != null && initial != Uri.EMPTY) putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial) }

data class FolderPrompt(val lease: WebViewLease, val entry: String, val initial: Uri) {
    fun picker() = folderPicker(initial)
}

private fun identity(uri: Uri) = MessageDigest.getInstance("SHA-256")
    .digest(uri.toString().toByteArray()).take(24).joinToString("") { "%02x".format(it) }

private fun error(code: Int, reason: String, headers: Map<String, String> = emptyMap()) =
    WebResourceResponse("text/plain", null, code, reason, headers, byteArrayOf().inputStream())

class SafLocalProjectService(
    context: Context,
    private val core: CoreService,
    private val host: WebViewHost,
    private val profile: String,
) : LocalProjectService {
    private val resolver = context.applicationContext.contentResolver
    private val grants = context.getSharedPreferences("folders-$profile", Context.MODE_PRIVATE)
    private data class Mount(val tree: Uri, val index: ProjectIndex)
    private val mounts = ConcurrentHashMap<String, Mount>()
    private val lock = Mutex()
    private val pending = MutableStateFlow<FolderPrompt?>(null)
    val folderPrompt = pending.asStateFlow()

    private fun index(tree: Uri): Mount {
        val files = HashMap<String, Document>()
        val queue = ArrayDeque<Pair<String, String>>()
        val visited = HashSet<String>()
        queue.add("" to DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(Columns.COLUMN_DOCUMENT_ID, Columns.COLUMN_DISPLAY_NAME,
            Columns.COLUMN_MIME_TYPE, Columns.COLUMN_SIZE)
        while (queue.isNotEmpty()) {
            val (prefix, parent) = queue.removeFirst()
            if (!visited.add(parent)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            checkNotNull(resolver.query(children, columns, null, null, null)).use { rows ->
                while (rows.moveToNext()) {
                    val name = rows.getString(1) ?: continue
                    if (!validSegment(name)) continue
                    val id = rows.getString(0) ?: continue
                    val path = prefix + name
                    val mime = rows.getString(2)
                    if (mime == Columns.MIME_TYPE_DIR) {
                        queue.add("$path/" to id)
                    } else {
                        val size = if (rows.isNull(3)) null else rows.getLong(3).takeIf { it >= 0 }
                        require(files.put(path, Document(id, mime, size)) == null) { "Ambiguous document path" }
                    }
                }
            }
        }
        return Mount(tree, ProjectIndex(files))
    }

    private fun granted(tree: Uri) = resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    override suspend fun authorize(tree: Uri, entryRelativePath: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            require(tree.scheme == "content" && DocumentsContract.isTreeUri(tree))
            val existing = granted(tree)
            resolver.takePersistableUriPermission(tree, READ)
            try {
                val mount = index(tree)
                require(mount.index[entryRelativePath] != null) { "Entry missing in selected folder" }
                val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val project = core.registerLocalProject(identity(tree), displayName(root), entryRelativePath)
                require(project.validatedEntry() == entryRelativePath)
                check(grants.edit().putString(project.id, tree.toString()).commit())
                mounts[project.id] = mount
                project
            } catch (failure: Exception) {
                if (!existing) runCatching { resolver.releasePersistableUriPermission(tree, READ) }
                    .onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun displayName(uri: Uri): String =
        checkNotNull(resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)).use {
            require(it.moveToFirst())
            checkNotNull(it.getString(0))
        }

    override suspend fun revoke(projectId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            mounts.remove(projectId)
            val tree = grants.getString(projectId, null)?.let(Uri::parse)
            check(grants.edit().remove(projectId).commit())
            if (tree != null && granted(tree) && tree.toString() !in grants.all.values) {
                resolver.releasePersistableUriPermission(tree, READ)
            }
        }
    }

    override suspend fun attach(projectId: String, lease: WebViewLease): AutoCloseable {
        val project = core.viewModel.value.localProjects.single { it.id == projectId }
        val entry = project.validatedEntry()
        val mount = withContext(Dispatchers.IO) {
            lock.withLock {
                val tree = grants.getString(projectId, null)?.let(Uri::parse)
                if (tree == null || !granted(tree)) {
                    mounts.remove(projectId)
                    if (host.isCurrent(lease)) pending.value = FolderPrompt(lease, entry, tree ?: Uri.EMPTY)
                    throw SecurityException("Authorize local project folder")
                }
                try {
                    mounts.getOrPut(projectId) { index(tree) }
                } catch (e: SecurityException) {
                    if (host.isCurrent(lease)) pending.value = FolderPrompt(lease, entry, tree)
                    throw e
                }
            }
        }
        return register(lease, project.virtualHost, { path, range ->
            if (mounts[projectId] !== mount) return@register error(403, "Forbidden")
            val doc = mount.index[path] ?: return@register error(404, "Not Found")
            serve(DocumentsContract.buildDocumentUriUsingTree(mount.tree, doc.id), path, doc, range)
        }) {
            if (mounts.remove(projectId, mount)) pending.value = FolderPrompt(lease, entry, mount.tree)
        }
    }

    /** The UI observes folderPrompt and launches its picker only after a banner tap. */
    suspend fun openExternalHtml(file: Uri, lease: WebViewLease): AutoCloseable {
        require(file.scheme == "content")
        val entry = withContext(Dispatchers.IO) { displayName(file) }
        require(validSegment(entry) && entry.substringAfterLast('.').lowercase() in setOf("html", "htm"))
        val domain = "${identity(file)}.local.androidplatform.net"
        val prompt = FolderPrompt(lease, entry, file)
        val registration = register(lease, domain, { path, range ->
            if (path == entry) serve(file, path, Document("", "text/html", null), range)
            else {
                if (path != "favicon.ico") pending.value = prompt
                error(404, "Not Found")
            }
        }) { pending.value = prompt }
        withContext(Dispatchers.Main.immediate) {
            if (host.isCurrent(lease)) host.load(lease, "https://$domain/${Uri.encode(entry)}")
        }
        return registration
    }

    fun dismiss(prompt: FolderPrompt) { pending.compareAndSet(prompt, null) }

    suspend fun authorizeAndReload(prompt: FolderPrompt, tree: Uri): AutoCloseable {
        require(pending.value == prompt && host.isCurrent(prompt.lease))
        val project = authorize(tree, prompt.entry)
        val registration = attach(project.id, prompt.lease)
        withContext(Dispatchers.Main.immediate) {
            if (pending.compareAndSet(prompt, null) && host.isCurrent(prompt.lease)) {
                host.load(prompt.lease, project.entryUrl)
            } else registration.close()
        }
        return registration
    }

    private suspend fun register(
        lease: WebViewLease, domain: String,
        read: (String, String?) -> WebResourceResponse, denied: () -> Unit,
    ) = withContext(Dispatchers.Main.immediate) {
        require(lease.owner.profile == profile && host.isCurrent(lease))
        val origin = Uri.parse("https://$domain")
        // PathHandler is synchronous but path-only. Keep concurrent media ranges independent.
        val range = ThreadLocal<String?>()
        val loader = WebViewAssetLoader.Builder().setDomain(domain)
            .addPathHandler("/") { path -> read(path, range.get()) }.build()
        host.registerGet(lease, origin, GetHandler { request ->
            if (request.method != "GET") return@GetHandler null
            val uri = request.url
            if (!host.isCurrent(lease) || uri.scheme != "https" || uri.authority != domain ||
                relativePath(uri.encodedPath.orEmpty()) == null) return@GetHandler error(403, "Forbidden")
            try {
                range.set(request.requestHeaders.entries.firstOrNull { it.key.equals("Range", true) }?.value)
                loader.shouldInterceptRequest(uri) ?: error(404, "Not Found")
            } catch (_: SecurityException) {
                if (host.isCurrent(lease)) denied()
                error(403, "Forbidden")
            } catch (_: IOException) {
                error(404, "Not Found")
            } finally {
                range.remove()
            }
        })
    }

    private fun serve(uri: Uri, path: String, doc: Document, range: String?): WebResourceResponse {
        val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: return error(404, "Not Found")
        try {
            val size = descriptor.length.takeIf { it >= 0 } ?: doc.size
            val headers = mutableMapOf("Cache-Control" to "no-store")
            val mime = contentType(path, doc.mime)
            if (size != null) {
                headers["Accept-Ranges"] = "bytes"
                headers["Content-Length"] = size.toString()
                if (range != null) {
                    val bounds = byteRange(range, size)
                    if (bounds == null) {
                        descriptor.close()
                        return error(416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$size"))
                    }
                    val length = bounds.last - bounds.first + 1
                    headers["Content-Range"] = "bytes ${bounds.first}-${bounds.last}/$size"
                    headers["Content-Length"] = length.toString()
                    val stream = descriptor.createInputStream()
                    stream.skipNBytes(bounds.first)
                    return WebResourceResponse(mime, null, 206, "Partial Content", headers, Slice(stream, length))
                }
            }
            return WebResourceResponse(mime, null, 200, "OK", headers, descriptor.createInputStream())
        } catch (failure: Exception) {
            descriptor.close()
            throw failure
        }
    }
}
