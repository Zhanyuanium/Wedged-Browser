package app.doubao.wedged.localfiles

import java.io.FilterInputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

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

internal class ProjectIndex(private val files: Map<String, Document>) {
    operator fun get(path: String): Document? = files[path]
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
