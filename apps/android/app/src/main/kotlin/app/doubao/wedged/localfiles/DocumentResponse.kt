package app.doubao.wedged.localfiles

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

internal enum class DocumentError(val status: Int, val reason: String, val description: String) {
    Denied(403, "Forbidden", "Android 的存储沙盒限制了对此路径的访问，Wedged 无法直接读取文件。"),
    Expired(403, "Forbidden", "文件读取权限不足或临时访问权限已失效，请重新选择文件。"),
    Missing(404, "Not Found", "文件不存在，可能已被移动或删除。"),
    Unavailable(404, "Not Found", "文件暂时无法读取，可能已被移动，或当前没有访问权限。"),
    Invalid(400, "Bad Request", "请输入有效的本机文件地址，并确认它指向文件而非文件夹。"),
    Unsupported(415, "Unsupported Media Type", "Wedged 暂不支持预览这种文件。"),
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
    val message = error.description
    val html = """
        <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>无法打开文件</title>
        <style>
        :root { color-scheme: light dark; font: 16px/1.65 system-ui, sans-serif }
        body { margin: 0; display: grid; min-height: 85vh; place-items: center }
        main { max-width: 30rem; padding: 2rem; overflow-wrap: anywhere; min-width: 0 }
        h1 { font-size: 1.45rem; margin: 0 }
        small { opacity: .7; display: block; margin-top: .75rem; unicode-bidi: isolate }
        p:last-child { border-top: 1px solid GrayText; padding-top: 1rem }
        </style></head><body><main><h1>无法打开文件</h1><small>$name</small>
        <p>$message</p><p>请在文件管理器中找到文件，使用「打开方式」或「分享」选择 Wedged。</p>
        </main></body></html>
    """.trimIndent()
    return DocumentResponse(
        DocumentType("text/html", "UTF-8"), error.status, error.reason,
        noStore + ("Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'"),
        html.byteInputStream(),
    )
}
