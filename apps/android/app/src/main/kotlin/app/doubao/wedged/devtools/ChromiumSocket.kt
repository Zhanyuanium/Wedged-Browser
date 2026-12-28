package app.doubao.wedged.devtools

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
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

internal fun selectedTarget(json: String, pageUrl: String, expectedTitle: String? = null): String {
    val host = pageUrl.toHttpUrlOrNull()?.host ?: error("Unsupported inspection target")
    require(host != INSPECTOR_HOST && !host.endsWith(".ext.wedged.local") && host != "background.wedged.local")
    val pages = Json.parseToJsonElement(json).jsonArray.map { it.jsonObject }.filter {
        it["type"]?.jsonPrimitive?.contentOrNull == "page" &&
            it["url"]?.jsonPrimitive?.contentOrNull == pageUrl &&
            it["id"]?.jsonPrimitive?.contentOrNull?.matches(Regex("[A-Za-z0-9_-]+")) == true
    }
    check(pages.isNotEmpty()) { "Selected page unavailable" }
    if (pages.size == 1) return pages.single().getValue("id").jsonPrimitive.content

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
        val unattachedScore: Int,
        val activeScore: Int,
        val titleScore: Int,
        val order: Int,
    )
    return pages.mapIndexed { index, target ->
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
        val titleScore = if (!expectedTitle.isNullOrEmpty() &&
            target["title"]?.jsonPrimitive?.contentOrNull == expectedTitle
        ) 1 else 0
        Candidate(
            id = target.getValue("id").jsonPrimitive.content,
            unattachedScore = if (unattached) 1 else 0,
            activeScore = activeScore,
            titleScore = titleScore,
            order = index,
        )
    }.sortedWith(
        compareByDescending<Candidate> { it.unattachedScore }
            .thenByDescending { it.activeScore }
            .thenByDescending { it.titleScore }
            .thenBy { it.order },
    ).first().id
}

internal fun cdpRequest(path: String): Request {
    require(path == "/json" || path == "/json/version" || path.matches(Regex("/devtools/page/[A-Za-z0-9_-]+")))
    return Request.Builder().url("http://localhost$path").header("Host", "localhost").build()
}

/** OkHttp owns HTTP parsing, Upgrade verification, masking, fragmentation and ping/pong.
 * Its only connection primitive here is an abstract AF_UNIX socket, never TCP.
 */
private class ChromiumSocket : Socket() {
    private val local = LocalSocket()
    private var timeout = 0
    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        local.connect(LocalSocketAddress("webview_devtools_remote_${Process.myPid()}",
            LocalSocketAddress.Namespace.ABSTRACT))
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
    override fun close() {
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
