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

internal fun selectedTarget(json: String, pageUrl: String): String {
    val host = pageUrl.toHttpUrlOrNull()?.host ?: error("Unsupported inspection target")
    require(host != INSPECTOR_HOST && !host.endsWith(".ext.wedged.local") && host != "background.wedged.local")
    val pages = Json.parseToJsonElement(json).jsonArray.map { it.jsonObject }.filter {
        it["type"]?.jsonPrimitive?.content == "page" && it["url"]?.jsonPrimitive?.content == pageUrl
    }
    val id = pages.singleOrNull()?.get("id")?.jsonPrimitive?.content
    check(id != null && id.matches(Regex("[A-Za-z0-9_-]+"))) { "Selected page unavailable or ambiguous" }
    return id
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

internal class CdpTransport {
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns { listOf(InetAddress.getLoopbackAddress()) }
        .socketFactory(ChromiumSockets)
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false).followSslRedirects(false)
        .build()

    fun discover(path: String): String = client.newCall(cdpRequest(path)).execute().use {
        check(it.isSuccessful) { "CDP discovery failed (${it.code})" }
        it.body.string()
    }

    fun connect(id: String, listener: WebSocketListener): WebSocket =
        client.newWebSocket(cdpRequest("/devtools/page/$id"), listener)

    fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}
