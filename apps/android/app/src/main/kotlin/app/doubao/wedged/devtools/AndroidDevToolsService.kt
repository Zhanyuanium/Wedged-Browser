package app.doubao.wedged.devtools

import android.content.Context
import android.net.Uri
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.doubao.wedged.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Construct on the UI thread. The panel owner must close on collapse, including gesture dismissal. */
@MainThread
class AndroidDevToolsService(
    context: Context,
    private val core: CoreService,
    private val host: WebViewHost,
    private val owner: LifecycleOwner,
    private val profile: String,
) : DevToolsService, DefaultLifecycleObserver {
    private companion object {
        var active: AndroidDevToolsService? = null
    }

    private val root = context.applicationContext.filesDir
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val panel = MutableStateFlow<WebViewLease?>(null)
    override val frontend = panel.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val errorMessage = failure.asStateFlow()

    private class Session(val target: WebViewLease) {
        val transport = CdpTransport()
        var assets: InspectorAssets? = null
        var socket: WebSocket? = null
        var lease: WebViewLease? = null
        val registrations = mutableListOf<AutoCloseable>()
        var connected = false
    }

    @Volatile private var session: Session? = null

    init {
        if (active == null) WebView.setWebContentsDebuggingEnabled(false)
        owner.lifecycle.addObserver(this)
    }

    override fun onPause(owner: LifecycleOwner) = close()
    override fun onStop(owner: LifecycleOwner) = close()
    override fun onDestroy(owner: LifecycleOwner) = close()

    private fun url(target: WebViewLease): String {
        val model = core.viewModel.value
        require(target.owner.profile == profile && target.owner.role == SurfaceRole.Tab &&
            target.owner.id == model.activeTabId && host.isCurrent(target))
        val space = model.spaces.single { it.id == model.activeSpaceId }
        return (space.treeTabs + space.pinnedTabs).single { it.id == target.owner.id }.url
    }

    private fun current(s: Session) = session === s && host.isCurrent(s.target) &&
        s.lease?.let(host::isCurrent) == true && core.viewModel.value.activeTabId == s.target.owner.id

    private fun fail(s: Session, message: String) {
        main.launch {
            if (session === s) {
                failure.value = message
                close()
            }
        }
    }

    override suspend fun open(target: WebViewLease) = withContext(Dispatchers.Main.immediate) {
        active?.close()
        check(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val page = url(target)
        val s = Session(target)
        session = s
        active = this@AndroidDevToolsService
        failure.value = null
        try {
            val lease = host.acquire(SurfaceOwner(profile, target.owner.id, SurfaceRole.DevTools))
                ?: error("No free WebView slot for DevTools")
            if (session !== s) {
                host.release(lease)
                return@withContext
            }
            s.lease = lease
            check(current(s))
            WebView.setWebContentsDebuggingEnabled(true)
            main.launch {
                var ticks = 0
                while (session === s) {
                    delay(250)
                    if (!current(s)) fail(s, "Inspected page or frontend closed")
                    if (!s.connected && ++ticks >= 120) fail(s, "DevTools connection timed out")
                }
            }
            val hash = withContext(Dispatchers.IO) {
                revision(s.transport.discover("/json/version"))
            }
            if (session !== s) return@withContext
            val assets = InspectorAssets(root, hash)
            s.assets = assets
            val id = withContext(Dispatchers.IO) {
                assets.asset("inspector.html")
                selectedTarget(s.transport.discover("/json"), page)
            }
            check(current(s) && page == url(target))
            val origin = "https://$INSPECTOR_HOST"
            val rules = setOf(origin)
            s.registrations += host.registerGet(lease, Uri.parse(origin), assets.handler({ current(s) }) {
                fail(s, it.message ?: "DevTools frontend unavailable")
            })
            s.registrations += host.registerBridge(lease, WORLD, "WedgedCDP", rules) { msg, reply ->
                if (current(s) && msg.mainFrame && msg.origin.toString() == origin) {
                    when (msg.body) {
                        "open" -> if (s.socket == null) {
                            s.socket = s.transport.connect(id, listener(s, reply))
                        }
                        "close" -> close()
                        else -> if (s.socket?.send(msg.body) != true) fail(s, "CDP write failed")
                    }
                }
            }
            s.registrations += host.registerScript(lease, DocumentScript(rules, INSPECTOR_RELAY, WORLD, true))
            s.registrations += host.registerScript(lease, DocumentScript(rules, socketShim(id), null, true))
            host.load(lease, "$origin/inspector.html?ws=localhost/devtools/page/$id")
            panel.value = lease
        } catch (e: Exception) {
            fail(s, e.message ?: "DevTools unavailable")
            throw e
        }
    }

    private fun listener(s: Session, reply: (String) -> Unit) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            main.launch {
                if (current(s)) {
                    s.connected = true
                    reply("open")
                } else webSocket.cancel()
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            main.launch { if (current(s)) reply(text) }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail(s, "CDP disconnected")
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            fail(s, t.message ?: "CDP connection failed")
    }

    override fun close() {
        val s = session ?: return
        session = null
        active = null
        WebView.setWebContentsDebuggingEnabled(false)
        panel.value = null
        s.socket?.cancel()
        s.transport.close()
        s.assets?.cancel()
        s.registrations.asReversed().forEach {
            try {
                it.close()
            } catch (e: Exception) {
                failure.value = e.message ?: "Could not release inspector registration"
            }
        }
        s.lease?.let { main.launch { host.release(it) } }
    }
}
