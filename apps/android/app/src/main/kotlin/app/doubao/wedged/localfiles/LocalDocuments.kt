package app.doubao.wedged.localfiles

import app.doubao.wedged.core.Ui
import java.io.File
import java.net.URI
import java.nio.charset.Charset
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal sealed interface OpenRequest {
    data class Web(val url: String) : OpenRequest
}

internal sealed interface DocumentSource : OpenRequest {
    data class Location(val uri: String, val mime: String? = null) : DocumentSource

    data class Text(val value: String) : DocumentSource
    data object Expired : DocumentSource
}

internal fun isLocalScheme(scheme: String?) = scheme.equals("file", true) || scheme.equals("content", true)

internal fun isLocalInput(input: String) = isLocalScheme(input.trimStart().substringBefore(':', ""))

private val explicitLink = Regex("""(?i)(?<![a-z0-9_])(?:https?|content|file)://[^\s<>"'，。；！？、【】《》]+""")

internal fun sharedText(value: String): OpenRequest? {
    if (value.isBlank()) return null
    val trimmed = value.trim()
    // A standalone file path can contain literal spaces as well as escaped ones.
    if (trimmed.startsWith("file:///", true) && '\n' !in trimmed && '\r' !in trimmed) {
        return DocumentSource.Location(trimmed)
    }
    for (match in explicitLink.findAll(value)) {
        val link = if (match.value == trimmed) trimmed
            else match.value.trimEnd('.', ',', ';', '!', '?', ')', ']', '}', '）')
        if (isLocalInput(link)) return DocumentSource.Location(link)
        val url = link.toHttpUrlOrNull() ?: continue
        if (url.username.isEmpty() && url.password.isEmpty()) return OpenRequest.Web(url.toString())
    }
    return DocumentSource.Text(value)
}

/** URI path decoding preserves '+' and decodes escapes once, with query and fragment excluded. */
internal fun localFilePath(value: String): String? {
    if (value.startsWith("file:////", true)) return null
    val uri = runCatching { URI(value.replace(" ", "%20")) }.getOrNull() ?: return null
    if (!uri.scheme.equals("file", true) || !uri.rawAuthority.isNullOrEmpty()) return null
    return uri.path?.takeIf { path ->
        path.startsWith('/') && !path.startsWith("//") && path.none { it.isISOControl() || it == '\uFFFD' }
    }
}

internal fun checkedFile(file: File, privateRoots: List<File>): File {
    val canonical = file.canonicalFile
    if (privateRoots.any { canonical.toPath().startsWith(it.canonicalFile.toPath()) }) {
        throw SecurityException("Private file")
    }
    return canonical
}

private val types = mapOf(
    "html" to "text/html", "htm" to "text/html",
    "xhtml" to "application/xhtml+xml", "xht" to "application/xhtml+xml",
    "txt" to "text/plain", "md" to "text/plain", "markdown" to "text/plain",
    "svg" to "image/svg+xml", "xml" to "application/xml",
    "json" to "application/json",
)

private fun String.baseMime() = substringBefore(';').trim().lowercase()
private val genericMimes = setOf("", "*/*", "application/octet-stream")

internal data class DocumentType(val mime: String, val charset: String?)

internal fun documentMime(name: String, candidates: List<String>): String? {
    val extension = types[name.substringAfterLast('.', "").lowercase()]
    val mimes = candidates.map { it.baseMime() }
    val reported = mimes.firstOrNull { it in types.values || it == "text/xml" || it == "text/markdown" }
    // Some file managers describe every text-based format as plain text.
    return when {
        reported == "text/plain" && extension != null -> extension
        reported != null -> reported
        extension != null -> extension
        mimes.all { it in genericMimes } -> "text/plain"
        else -> null
    }
}

internal fun documentType(name: String, provider: String?, declared: String?): DocumentType? {
    val candidates = listOfNotNull(provider, declared)
    val sourceMime = documentMime(name, candidates) ?: return null
    val mime = if (sourceMime == "text/markdown") "text/plain" else sourceMime
    val charset = candidates.asSequence().filter { it.baseMime() == sourceMime }
        .flatMap { it.split(';').drop(1).asSequence() }
        .firstOrNull { it.substringBefore('=').trim().equals("charset", true) }
        ?.substringAfter('=', "")?.trim()?.trim('"', '\'')
        ?.let { runCatching { Charset.forName(it).name() }.getOrNull() }
    return DocumentType(mime, charset ?: if (mime == "text/plain" || mime == "application/json") "UTF-8" else null)
}

// A bare 32-digit hex label is reserved for registered SAF projects in the core.
private val singleHost = Regex("""single-[a-f0-9-]{36}\.local\.androidplatform\.net""")

internal data class LocalDocument(
    val source: DocumentSource,
    val label: String,
    val type: DocumentType?,
    val host: String = "single-" + UUID.randomUUID() + ".local.androidplatform.net",
) {
    val origin = "https://$host"
    val entryUrl = "$origin/document"
    val failed = MutableStateFlow(source == DocumentSource.Expired)

    fun matches(url: String) = url.substringBefore('#').substringBefore('?') == entryUrl

    fun acceptsRequest(method: String, mainFrame: Boolean, scheme: String?, authority: String?, path: String?) =
        mainFrame && method == "GET" && scheme == "https" && authority == host && path == "/document"

    companion object {
        fun expired(url: String): LocalDocument? {
            if (!url.startsWith("https://single-")) return null
            val host = url.toHttpUrlOrNull()?.host?.takeIf(singleHost::matches) ?: return null
            return LocalDocument(DocumentSource.Expired, Ui["file.openLocal"], null, host).takeIf { it.matches(url) }
        }
    }
}
