package app.doubao.wedged.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.doubao.wedged.core.BrowserViewModel
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewLease
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal open class GetOnlyClient(private val dispatch: GetHandler) : WebViewClient() {
    final override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        return dispatch.handle(request)
    }
}

internal fun BrowserViewModel.tab(id: String) = spaces.firstNotNullOfOrNull { space ->
    space.pinnedTabs.find { it.id == id } ?: space.treeTabs.find { it.id == id }
}

internal fun BrowserViewModel.blockingEnabled(page: String): Boolean {
    if (!adblock.enabled) return false
    // The VM only projects the active site's exception. Rust checks every other source.
    if (!adblock.currentSiteAllowlisted) return true
    val active = activeTabId?.let(::tab)?.url?.toHttpUrlOrNull() ?: return true
    return active.host != page.toHttpUrlOrNull()?.host
}

internal fun resourceType(main: Boolean, destination: String?, accept: String?, path: String): String {
    if (main) return "document"
    return when (destination?.lowercase()) {
        "iframe", "frame" -> "subdocument"
        "style" -> "stylesheet"
        "script", "worker", "sharedworker", "serviceworker" -> "script"
        "image", "font", "object", "document" -> destination.lowercase()
        "audio", "video", "track" -> "media"
        "empty" -> "xhr"
        else -> when {
            accept?.startsWith("image/") == true -> "image"
            accept?.startsWith("text/css") == true -> "stylesheet"
            else -> when (path.substringAfterLast('.', "").lowercase()) {
                "mjs", "js" -> "script"
                "css" -> "stylesheet"
                "png", "jpg", "jpeg", "webp", "svg", "gif", "avif" -> "image"
                "woff", "woff2", "ttf", "otf" -> "font"
                "mp4", "mp3", "webm", "ogg" -> "media"
                "json" -> "xhr"
                else -> "other"
            }
        }
    }
}

private fun denied() = WebResourceResponse(
    "text/plain", "UTF-8", 403, "Forbidden",
    mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(byteArrayOf()),
)

internal fun String.isVirtual() = endsWith(".wedged.local") || endsWith(".local.androidplatform.net")

/** Only immutable lease data and concurrent/volatile fields are read by Chromium's IO thread. */
internal class Requests(
    private val lease: WebViewLease,
    private val core: CoreService,
    private val scope: CoroutineScope,
    private val valid: () -> Boolean,
) {
    private class Route(val handler: GetHandler)
    private val routes = ConcurrentHashMap<String, Route>()
    @Volatile var source: String? = null

    fun register(origin: Uri, handler: GetHandler): AutoCloseable {
        require(origin.scheme == "https" && origin.userInfo == null && origin.query == null &&
            origin.fragment == null && origin.path.orEmpty() in setOf("", "/") && origin.port in setOf(-1, 443))
        val host = requireNotNull(origin.toString().toHttpUrlOrNull()).host
        val route = Route(handler)
        check(routes.putIfAbsent(host, route) == null) { "Origin already registered" }
        return AutoCloseable { routes.remove(host, route) }
    }

    fun get(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url
        if (uri.scheme != "https" && uri.scheme != "http") return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        if (host.isVirtual()) {
            if (!valid() || uri.scheme != "https" || uri.userInfo != null ||
                (uri.port != -1 && uri.port != 443) || uri.host?.endsWith('.') == true
            ) return denied()
            val route = routes[host] ?: return denied()
            val response = runCatching { route.handler.handle(request) }.getOrNull() ?: return denied()
            if (valid() && routes[host] === route) return response
            try {
                response.data?.close()
            } catch (_: IOException) {
                // A revoked stream can already have been closed by its provider.
            }
            return denied()
        }
        if (!valid()) return null
        val url = uri.toString()
        val page = if (request.isForMainFrame) url else source ?: url
        fun documentProbe(): WebResourceResponse? {
            if (!request.isForMainFrame || uri.scheme != "https" || uri.port !in setOf(-1, 443)) return null
            val route = routes[host] ?: return null
            return runCatching { route.handler.handle(request) }.getOrNull()
        }
        if (!core.viewModel.value.blockingEnabled(page)) return documentProbe()
        val headers = request.requestHeaders
        val type = resourceType(
            request.isForMainFrame, headers["Sec-Fetch-Dest"], headers["Accept"], uri.path.orEmpty(),
        )
        val block = runCatching { core.checkAdblockUrl(url, page, type).blocked }.getOrDefault(false)
        if (!valid()) return null
        if (!block || !core.viewModel.value.blockingEnabled(page)) return documentProbe()
        if (lease.owner.role == SurfaceRole.Tab) {
            scope.launch(Dispatchers.IO) {
                if (valid()) core.recordBlockedRequest(lease.owner.id, page)
            }
        }
        return denied()
    }
}
