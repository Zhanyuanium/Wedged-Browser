package app.doubao.wedged.devtools

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val INSPECTOR_HOST = "devtools.wedged.local"
internal const val WORLD = "wedged.inspector"

internal fun revision(version: String): String {
    val fields = Json.parseToJsonElement(version).jsonObject
    val hash = Regex("@([a-fA-F0-9]{40})(?![a-zA-Z0-9])")
    return listOf("WebKit-Version", "Browser", "Revision").firstNotNullOfOrNull { key ->
        fields[key]?.jsonPrimitive?.contentOrNull?.let { hash.find(it)?.groupValues?.get(1) }
    } ?: error("WebView did not report its Chromium revision")
}

private fun HttpUrl.isVirtualHost(): Boolean {
    val name = host.trimEnd('.')
    return name == INSPECTOR_HOST || name.endsWith(".ext.wedged.local") || name == "background.wedged.local"
}

private fun String.isLocalFile(): Boolean {
    if (!startsWith("file:///", ignoreCase = true)) return false
    val uri = runCatching { URI(this) }.getOrNull() ?: return false
    return uri.rawAuthority == null && uri.rawPath.orEmpty().startsWith('/')
}

internal fun isInspectable(url: String) =
    url.toHttpUrlOrNull()?.let { !it.isVirtualHost() } ?: url.isLocalFile()

private fun normalized(url: String, http: HttpUrl?): String {
    if (http == null) return url.substringBefore('#').trimEnd('/')
    val path = http.encodedPath.trimEnd('/').ifEmpty { "/" }
    return http.newBuilder().fragment(null).encodedPath(path).build().toString()
}

private fun HttpUrl.sharesDomain(other: HttpUrl): Boolean = try {
    val domain = topPrivateDomain()
    domain != null && domain == other.topPrivateDomain()
} catch (_: IllegalStateException) {
    // OkHttp's Android public suffix asset is unavailable in plain JVM tests.
    host.endsWith(".${other.host}") || other.host.endsWith(".$host")
}

private val targetId = Regex("[A-Za-z0-9_-]+")

internal fun selectedTarget(
    json: String,
    pageUrl: String,
    expectedTitle: String? = null,
    allowSingleLoadingFallback: Boolean = false,
): String {
    val requested = pageUrl.toHttpUrlOrNull()
    check(requested != null || pageUrl.isLocalFile()) { "Unsupported inspection target" }
    require(requested?.isVirtualHost() != true)
    val eligible = Json.parseToJsonElement(json).jsonArray.map { it.jsonObject }.filter {
        val url = it["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        it["type"]?.jsonPrimitive?.contentOrNull == "page" &&
            it["id"]?.jsonPrimitive?.contentOrNull?.matches(targetId) == true &&
            (isInspectable(url) || (allowSingleLoadingFallback && url == "about:blank"))
    }
    val exact = eligible.filter { it.getValue("url").jsonPrimitive.content == pageUrl }
    if (exact.size == 1) return exact.single().getValue("id").jsonPrimitive.content
    val pages = exact.ifEmpty { eligible }

    val anyHasWsUrl = pages.any {
        !it["webSocketDebuggerUrl"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
    }
    fun parseDescription(target: JsonObject): JsonObject? {
        val raw = target["description"]?.jsonPrimitive?.contentOrNull ?: return null
        if (!raw.trimStart().startsWith("{")) return null
        return runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }
    data class Candidate(
        val id: String,
        val affinity: Int,
        val unattachedScore: Int,
        val activeScore: Int,
        val titleScore: Int,
        val order: Int,
    )
    val normalizedPage = normalized(pageUrl, requested)
    fun affinity(url: String): Int {
        if (exact.isNotEmpty()) return 0
        val http = url.toHttpUrlOrNull()
        return when {
            normalized(url, http) == normalizedPage -> 3
            http == null || requested == null -> 0
            http.host == requested.host -> 2
            requested.sharesDomain(http) -> 1
            else -> 0
        }
    }
    val candidates = pages.mapIndexed { index, target ->
        val url = target.getValue("url").jsonPrimitive.content
        val desc = parseDescription(target)
        val topAttached = target["attached"]?.jsonPrimitive?.booleanOrNull
        val descAttached = desc?.get("attached")?.jsonPrimitive?.booleanOrNull
        val missingWs = anyHasWsUrl &&
            target["webSocketDebuggerUrl"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
        val unattached = topAttached != true && descAttached != true && !missingWs

        val activeFlag = target["active"]?.jsonPrimitive?.booleanOrNull == true ||
            target["focused"]?.jsonPrimitive?.booleanOrNull == true
        val visibleFlag = target["visible"]?.jsonPrimitive?.booleanOrNull
            ?: desc?.get("visible")?.jsonPrimitive?.booleanOrNull
        val activeScore = when {
            activeFlag || visibleFlag == true -> 2
            visibleFlag == false -> 0
            else -> 1
        }
        val titleScore = if (url != "about:blank" && !expectedTitle.isNullOrEmpty() &&
            target["title"]?.jsonPrimitive?.contentOrNull == expectedTitle
        ) 1 else 0
        Candidate(
            id = target.getValue("id").jsonPrimitive.content,
            affinity = affinity(url),
            unattachedScore = if (unattached) 1 else 0,
            activeScore = activeScore,
            titleScore = titleScore,
            order = index,
        )
    }
    val match = candidates.filter {
        exact.isNotEmpty() || it.affinity > 0 || it.titleScore > 0
    }.minWithOrNull(
        compareByDescending<Candidate> { it.affinity }
            .thenByDescending { if (exact.isEmpty()) it.titleScore else 0 }
            .thenByDescending { it.unattachedScore }
            .thenByDescending { it.activeScore }
            .thenByDescending { it.titleScore }
            .thenBy { it.order },
    )
    if (match != null) return match.id

    // A navigating WebView may not report visibility yet. Never break a fallback tie by list order.
    val minimumActivity = if (allowSingleLoadingFallback) 1 else 2
    return candidates.singleOrNull {
        it.unattachedScore == 1 && it.activeScore >= minimumActivity
    }?.id ?: error("Selected page unavailable")
}

internal fun cdpRequest(path: String): Request {
    require(path == "/json" || path == "/json/version" || path.matches(Regex("/devtools/page/[A-Za-z0-9_-]+")))
    return Request.Builder().url("http://localhost$path").header("Host", "localhost").build()
}

/** OkHttp owns HTTP parsing, Upgrade verification, masking, fragmentation and ping/pong.
 * Its only connection primitive here is an abstract AF_UNIX socket, never TCP.
 */
private class ChromiumSocket : Socket() {
    @Volatile private var local = LocalSocket()
    @Volatile private var closed = false
    private var timeout = 0
    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        val address = LocalSocketAddress("webview_devtools_remote_${Process.myPid()}",
            LocalSocketAddress.Namespace.ABSTRACT)
        // WebView publishes the abstract socket asynchronously. Both discovery and Upgrade use this factory.
        var retries = 0
        while (true) {
            if (closed) throw IOException("CDP socket closed")
            try {
                local.connect(address)
                break
            } catch (e: IOException) {
                if (closed || retries++ >= 15) throw e
                local.close()
                try {
                    Thread.sleep(40)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("CDP connection interrupted")
                }
                if (!closed) local = LocalSocket()
            }
        }
        local.soTimeout = this.timeout
    }
    override fun getInputStream() = local.inputStream
    override fun getOutputStream() = local.outputStream
    override fun getSoTimeout() = timeout
    override fun setSoTimeout(value: Int) {
        timeout = value
        if (local.isConnected) local.soTimeout = value
    }
    override fun isConnected() = local.isConnected
    override fun isClosed() = closed
    override fun close() {
        closed = true
        try {
            if (local.isConnected) {
                local.shutdownInput()
                local.shutdownOutput()
            }
        } catch (_: IOException) {
            // The peer may have closed before cancellation.
        } finally {
            local.close()
        }
    }
}

private object ChromiumSockets : SocketFactory() {
    override fun createSocket(): Socket = ChromiumSocket()
    override fun createSocket(host: String, port: Int): Socket = error("Unsupported connection")
    override fun createSocket(host: InetAddress, port: Int): Socket = error("Unsupported connection")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        error("Unsupported connection")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        error("Unsupported connection")
}

internal interface DevToolsTransport {
    fun discover(path: String): String
    fun connect(id: String, listener: WebSocketListener): WebSocket
    fun close()
}

internal class CdpTransport : DevToolsTransport {
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns { listOf(InetAddress.getLoopbackAddress()) }
        .socketFactory(ChromiumSockets)
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false).followSslRedirects(false)
        .build()

    override fun discover(path: String): String = client.newCall(cdpRequest(path)).execute().use {
        check(it.isSuccessful) { "CDP discovery failed (${it.code})" }
        it.body.string()
    }

    override fun connect(id: String, listener: WebSocketListener): WebSocket =
        client.newWebSocket(cdpRequest("/devtools/page/$id"), listener)

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}
