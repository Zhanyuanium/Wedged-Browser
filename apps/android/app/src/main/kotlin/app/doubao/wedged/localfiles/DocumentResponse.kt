package app.doubao.wedged.localfiles

import app.doubao.wedged.core.Ui
import java.io.InputStream
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

internal data class DocumentResponse(
    val type: DocumentType,
    val status: Int,
    val reason: String,
    val headers: Map<String, String>,
    val body: InputStream,
)

private val noStore = mapOf("Cache-Control" to "no-store")

/** Takes ownership of input. Chromium closes the returned body after consuming it. */
internal fun streamResponse(type: DocumentType, size: Long?, range: String?, input: InputStream): DocumentResponse {
    try {
        if (size == null || size < 0) return DocumentResponse(type, 200, "OK", noStore, input)
        val headers = noStore.toMutableMap()
        headers["Accept-Ranges"] = "bytes"
        if (range == null) {
            headers["Content-Length"] = size.toString()
            return DocumentResponse(type, 200, "OK", headers, input)
        }
        val bounds = byteRange(range, size)
        if (bounds == null) {
            input.close()
            headers["Content-Range"] = "bytes */$size"
            return DocumentResponse(type, 416, "Range Not Satisfiable", headers, byteArrayOf().inputStream())
        }
        val length = bounds.last - bounds.first + 1
        headers["Content-Range"] = "bytes " + bounds.first + "-" + bounds.last + "/$size"
        headers["Content-Length"] = length.toString()
        seekInputStream(input, bounds.first)
        return DocumentResponse(type, 206, "Partial Content", headers, Slice(input, length))
    } catch (failure: Exception) {
        try { input.close() } catch (_: Exception) {}
        throw failure
    }
}

internal enum class DocumentError(val status: Int, val reason: String) {
    Denied(403, "Forbidden"),
    Expired(403, "Forbidden"),
    Missing(404, "Not Found"),
    Unavailable(404, "Not Found"),
    Invalid(400, "Bad Request"),
    Unsupported(415, "Unsupported Media Type"),
}

internal fun documentError(
    error: Throwable,
    content: Boolean,
    errno: (Throwable) -> String? = { null },
): DocumentError {
    val denied = if (content) DocumentError.Expired else DocumentError.Denied
    for (cause in generateSequence(error) { it.cause }.take(10)) {
        when (errno(cause)) {
            "EACCES", "EPERM" -> return denied
            "ENOENT", "ENOTDIR" -> return DocumentError.Missing
        }
        when (cause) {
            is SecurityException, is AccessDeniedException -> return denied
            is NoSuchFileException -> return DocumentError.Missing
        }
    }
    return when (error) {
        is IllegalArgumentException -> if (content) DocumentError.Unavailable else DocumentError.Invalid
        else -> DocumentError.Unavailable
    }
}

internal fun errorResponse(error: DocumentError, label: String): DocumentResponse {
    val name = label.take(512).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    val message = Ui["file.failed"]
    val html = """
        <!doctype html><html lang="${Ui.locale}"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>$message</title>
        <style>
        :root { color-scheme: light dark; font: 16px/1.65 system-ui, sans-serif }
        body { margin: 0; display: grid; min-height: 85vh; place-items: center }
        main { max-width: 30rem; padding: 2rem; overflow-wrap: anywhere; min-width: 0 }
        h1 { font-size: 1.45rem; margin: 0 }
        small { opacity: .7; display: block; margin-top: .75rem; unicode-bidi: isolate }
        p:last-child { border-top: 1px solid GrayText; padding-top: 1rem }
        </style></head><body><main><h1>$message</h1><small>$name</small>
        <p>${Ui["file.choose"]}</p>
        </main></body></html>
    """.trimIndent()
    return DocumentResponse(
        DocumentType("text/html", "UTF-8"), error.status, error.reason,
        noStore + ("Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'"),
        html.byteInputStream(),
    )
}
