package app.doubao.wedged.localfiles

import app.doubao.wedged.core.WebViewLease
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val MAX_INDEX_DEPTH = 32
internal const val MAX_INDEX_FILES = 20_000
internal const val MAX_INDEX_DIRS = 20_000

private val escape = Regex("%[a-fA-F0-9]{2}")

internal fun validSegment(name: String) = name.isNotEmpty() && name != "." && name != ".." &&
    name.none { it == '/' || it == '\\' || it.isISOControl() } && !escape.containsMatchIn(name)

internal fun relativePath(encoded: String): String? {
    if (!encoded.startsWith('/')) return null
    val parts = encoded.drop(1).split('/').map {
        val decoded = try {
            URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (!validSegment(decoded) || '\uFFFD' in decoded) return null
        decoded
    }
    return parts.joinToString("/")
}

internal data class Document(val id: String, val mime: String?, val size: Long?)

internal data class ChildEntry(
    val id: String,
    val name: String,
    val mime: String?,
    val size: Long?,
    val isDirectory: Boolean,
)

internal class ProjectIndex(private val files: Map<String, Document>) {
    val size: Int get() = files.size
    operator fun get(path: String): Document? = files[path]
}

/**
 * Builds a bounded, deterministic BFS file index for a SAF document tree.
 * - Stops descending past [maxDepth] directory levels or [maxDirs] directories.
 * - Stops indexing once [maxFiles] files are recorded.
 * - Deterministically retains the first entry when duplicate sibling names exist in a directory.
 */
internal fun buildProjectIndex(
    rootDocumentId: String,
    maxDepth: Int = MAX_INDEX_DEPTH,
    maxFiles: Int = MAX_INDEX_FILES,
    maxDirs: Int = MAX_INDEX_DIRS,
    listChildren: (parentDocumentId: String) -> Iterable<ChildEntry>,
): ProjectIndex {
    require(maxDepth >= 0 && maxFiles >= 0 && maxDirs >= 0)
    if (maxFiles == 0 || maxDirs == 0) return ProjectIndex(emptyMap())
    data class Frame(val prefix: String, val documentId: String, val depth: Int)
    val files = LinkedHashMap<String, Document>()
    val queue = ArrayDeque<Frame>()
    val enqueued = HashSet<String>()
    enqueued.add(rootDocumentId)
    queue.add(Frame("", rootDocumentId, 0))
    while (queue.isNotEmpty()) {
        val (prefix, parent, depth) = queue.removeFirst()
        val seenInDir = HashSet<String>()
        for (child in listChildren(parent)) {
            if (!validSegment(child.name)) continue
            if (!seenInDir.add(child.name)) continue
            val path = prefix + child.name
            if (child.isDirectory) {
                if (depth < maxDepth && enqueued.size < maxDirs && enqueued.add(child.id)) {
                    queue.add(Frame("$path/", child.id, depth + 1))
                }
            } else if (!files.containsKey(path)) {
                files[path] = Document(child.id, child.mime, child.size?.takeIf { it >= 0 })
                if (files.size >= maxFiles) return ProjectIndex(files)
            }
        }
    }
    return ProjectIndex(files)
}

/**
 * Seeks [stream] forward by [offset] bytes.
 * For [FileInputStream], uses `channel.position(channel.position() + offset)` for O(1) positioning
 * while preserving non-zero base offsets (e.g. `AssetFileDescriptor.startOffset > 0`),
 * falling back to `skipNBytes` only when the underlying descriptor is not seekable.
 */
internal fun seekInputStream(stream: InputStream, offset: Long) {
    require(offset >= 0) { "Negative seek offset: $offset" }
    if (offset == 0L) return
    if (stream is FileInputStream) {
        try {
            val channel = stream.channel
            channel.position(channel.position() + offset)
            return
        } catch (_: IOException) {
            // Non-seekable descriptor (e.g. pipe/socket); fall back to sequential skip.
        } catch (_: UnsupportedOperationException) {
            // Channel does not support positioning; fall back to sequential skip.
        }
    }
    stream.skipNBytes(offset)
}

/**
 * Coordinates [revokedProjectIds], [folderPrompt], and active registration handles so `revoke()`
 * and subsequent re-`authorize()` keep service state and UI projections synchronously aligned.
 */
internal class LocalProjectStateTracker<P : Any>(
    private val leaseOfPrompt: (P) -> WebViewLease? = { null },
) {
    private val pending = MutableStateFlow<P?>(null)
    val folderPrompt: StateFlow<P?> = pending.asStateFlow()

    private val revoked = MutableStateFlow<Set<String>>(emptySet())
    val revokedProjectIds: StateFlow<Set<String>> = revoked.asStateFlow()

    private data class ActiveEntry(val lease: WebViewLease, val handle: AutoCloseable)

    private val lock = Any()
    private var promptProjectId: String? = null
    private val activeHandles = HashMap<String, MutableSet<ActiveEntry>>()

    fun showPrompt(prompt: P, projectId: String? = null) {
        synchronized(lock) {
            pending.value = prompt
            promptProjectId = projectId
        }
    }

    fun dismissPrompt(prompt: P): Boolean = synchronized(lock) {
        if (pending.value == prompt) {
            pending.value = null
            promptProjectId = null
            true
        } else {
            false
        }
    }

    fun onAuthorized(projectId: String, activePrompt: P? = null) {
        synchronized(lock) {
            revoked.value = revoked.value - projectId
            if (promptProjectId == projectId && pending.value != activePrompt) {
                pending.value = null
                promptProjectId = null
            }
        }
    }

    fun trackHandle(projectId: String, lease: WebViewLease, underlying: AutoCloseable): AutoCloseable {
        var closed = false
        lateinit var entry: ActiveEntry
        val wrapper = AutoCloseable {
            val shouldClose = synchronized(lock) {
                if (closed) {
                    false
                } else {
                    closed = true
                    activeHandles[projectId]?.let { set ->
                        set.remove(entry)
                        if (set.isEmpty()) activeHandles.remove(projectId)
                    }
                    true
                }
            }
            if (shouldClose) {
                underlying.close()
            }
        }
        entry = ActiveEntry(lease, wrapper)
        val immediatelyRevoked = synchronized(lock) {
            if (projectId in revoked.value) {
                closed = true
                true
            } else {
                activeHandles.getOrPut(projectId) { LinkedHashSet() }.add(entry)
                false
            }
        }
        if (immediatelyRevoked) {
            underlying.close()
        }
        return wrapper
    }

    fun revoke(projectId: String, clearPromptPredicate: (P) -> Boolean = { false }): List<AutoCloseable> {
        return synchronized(lock) {
            revoked.value = revoked.value + projectId
            val removed = activeHandles.remove(projectId)?.toList().orEmpty()
            val removedLeases = removed.mapTo(HashSet()) { it.lease }
            val currentPrompt = pending.value
            if (currentPrompt != null) {
                val promptLease = leaseOfPrompt(currentPrompt)
                if (promptProjectId == projectId ||
                    (promptLease != null && promptLease in removedLeases) ||
                    clearPromptPredicate(currentPrompt)
                ) {
                    pending.value = null
                    promptProjectId = null
                }
            }
            removed.map { it.handle }
        }
    }
}

internal fun contentType(path: String, fallback: String?) = when (path.substringAfterLast('.').lowercase()) {
    "js", "mjs" -> "text/javascript"
    "wasm" -> "application/wasm"
    "css" -> "text/css"
    "html", "htm" -> "text/html"
    "svg" -> "image/svg+xml"
    "json" -> "application/json"
    else -> fallback ?: "application/octet-stream"
}

private val singleRange = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)

internal fun byteRange(header: String, size: Long): LongRange? {
    if (size <= 0) return null
    val (start, end) = singleRange.matchEntire(header.trim())?.destructured ?: return null
    if (start.isEmpty()) {
        val count = end.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (size - count).coerceAtLeast(0) until size
    }
    val first = start.toLongOrNull() ?: return null
    val last = if (end.isEmpty()) size - 1 else end.toLongOrNull() ?: return null
    if (first >= size || first > last) return null
    return first..minOf(last, size - 1)
}

internal class Slice(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
    override fun read(): Int = if (remaining <= 0) -1 else super.read().also { if (it >= 0) remaining-- }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return -1
        return super.read(buffer, offset, minOf(remaining, length.toLong()).toInt()).also {
            if (it > 0) remaining -= it
        }
    }
    override fun skip(n: Long) = super.skip(minOf(n, remaining)).also { remaining -= it }
    override fun available() = minOf(super.available().toLong(), remaining).toInt()
}
