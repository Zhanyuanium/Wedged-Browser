package app.doubao.wedged.devtools

import android.content.Context
import android.net.Uri
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.doubao.wedged.WedgedApplication
import app.doubao.wedged.core.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Construct on the UI thread. The panel owner must close on collapse, including gesture dismissal. */
@MainThread
class AndroidDevToolsService internal constructor(
    private val root: File,
    private val core: CoreService,
    private val host: WebViewHost,
    private val owner: LifecycleOwner,
    private val profile: String,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val setDebuggingEnabled: (Boolean) -> Unit = WebView::setWebContentsDebuggingEnabled,
    private val releaseLease: (WebViewLease) -> Unit,
    private val transportFactory: () -> DevToolsTransport = { CdpTransport() },
    private val attachFrontend: ((WebViewLease, InspectorAssets, String, () -> Boolean, (Throwable) -> Unit, (ScriptMessage, (String) -> Unit) -> Unit) -> List<AutoCloseable>)? = null,
) : DevToolsService, DefaultLifecycleObserver {
    constructor(
        context: Context,
        core: CoreService,
        host: WebViewHost,
        owner: LifecycleOwner,
        profile: String,
        setDebuggingEnabled: (Boolean) -> Unit = WebView::setWebContentsDebuggingEnabled,
        releaseLease: (WebViewLease) -> Unit = { lease ->
            val app = context.applicationContext as? WedgedApplication
            if (app != null) {
                app.releaseLease(lease)
            } else {
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                    host.release(lease)
                }
            }
        },
    ) : this(
        root = context.applicationContext.filesDir,
        core = core,
        host = host,
        owner = owner,
        profile = profile,
        setDebuggingEnabled = setDebuggingEnabled,
        releaseLease = releaseLease,
    )

    private companion object {
        var active: AndroidDevToolsService? = null
    }

    private val main = CoroutineScope(SupervisorJob() + mainDispatcher)
    internal val isMainScopeActive: Boolean get() = main.isActive
    private val panel = MutableStateFlow<WebViewLease?>(null)
    override val frontend = panel.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val errorMessage = failure.asStateFlow()

    private class Session(val target: WebViewLease, val transport: DevToolsTransport) {
        var watchJob: Job? = null
        var assets: InspectorAssets? = null
        var socket: WebSocket? = null
        var lease: WebViewLease? = null
        val registrations = mutableListOf<AutoCloseable>()
        var connected = false
        var closed = false
    }

    @Volatile private var session: Session? = null

    init {
        if (active == null) setDebuggingEnabled(false)
        owner.lifecycle.addObserver(this)
    }

    override fun onPause(owner: LifecycleOwner) = close()
    override fun onStop(owner: LifecycleOwner) = close()

    override fun onDestroy(owner: LifecycleOwner) {
        close()
        owner.lifecycle.removeObserver(this)
        main.cancel()
    }

    private fun inspectedTab(target: WebViewLease): TabNode {
        val model = core.viewModel.value
        require(target.owner.profile == profile && target.owner.role == SurfaceRole.Tab &&
            target.owner.id == model.activeTabId && host.isCurrent(target))
        val space = model.spaces.single { it.id == model.activeSpaceId }
        return (space.treeTabs + space.pinnedTabs).single { it.id == target.owner.id }
    }

    private fun current(s: Session) = !s.closed && session === s && host.isCurrent(s.target) &&
        s.lease?.let(host::isCurrent) == true && core.viewModel.value.activeTabId == s.target.owner.id

    private fun fail(s: Session, message: String) {
        if (!main.isActive) {
            if (session === s) {
                failure.value = message
                cleanup(s)
            }
            return
        }
        main.launch {
            if (session === s) {
                failure.value = message
                cleanup(s)
            }
        }
    }

    override suspend fun open(target: WebViewLease) = withContext(mainDispatcher) {
        check(main.isActive) { "DevTools service is destroyed" }
        active?.close()
        check(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val initialTab = inspectedTab(target)
        val page = initialTab.url
        val s = Session(target, transportFactory())
        session = s
        active = this@AndroidDevToolsService
        failure.value = null
        var opened = false
        try {
            val acquired = host.acquire(SurfaceOwner(profile, target.owner.id, SurfaceRole.DevTools))
                ?: error("No free WebView slot for DevTools")
            if (session !== s || s.closed || !main.isActive) {
                releaseLease(acquired)
                return@withContext
            }
            s.lease = acquired
            check(current(s))
            setDebuggingEnabled(true)
            s.watchJob = main.launch {
                var ticks = 0
                while (session === s && !s.closed) {
                    delay(250)
                    if (!current(s)) fail(s, "Inspected page or frontend closed")
                    if (!s.connected && ++ticks >= 120) fail(s, "DevTools connection timed out")
                }
            }
            val hash = withContext(ioDispatcher) {
                revision(s.transport.discover("/json/version"))
            }
            if (session !== s || s.closed || !main.isActive) return@withContext
            val assets = InspectorAssets(root, hash)
            s.assets = assets
            val expectedTitle = runCatching { inspectedTab(target).title }.getOrDefault(initialTab.title)
            val id = withContext(ioDispatcher) {
                assets.asset("inspector.html")
                selectedTarget(s.transport.discover("/json"), page, expectedTitle)
            }
            if (session !== s || s.closed || !main.isActive) return@withContext
            check(current(s) && page == inspectedTab(target).url)
            val origin = "https://$INSPECTOR_HOST"
            val rules = setOf(origin)
            val onBridgeMessage: (ScriptMessage, (String) -> Unit) -> Unit = { msg, reply ->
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
            val customBinder = attachFrontend
            if (customBinder != null) {
                s.registrations += customBinder(
                    acquired,
                    assets,
                    id,
                    { current(s) },
                    { fail(s, it.message ?: "DevTools frontend unavailable") },
                    onBridgeMessage,
                )
            } else {
                s.registrations += host.registerGet(acquired, Uri.parse(origin), assets.handler({ current(s) }) {
                    fail(s, it.message ?: "DevTools frontend unavailable")
                })
                s.registrations += host.registerBridge(acquired, WORLD, "WedgedCDP", rules, onBridgeMessage)
                s.registrations += host.registerScript(acquired, DocumentScript(rules, INSPECTOR_RELAY, WORLD, true))
                s.registrations += host.registerScript(acquired, DocumentScript(rules, socketShim(id), null, true))
                host.load(acquired, "$origin/inspector.html?ws=localhost/devtools/page/$id")
            }
            check(session === s && !s.closed && main.isActive && current(s))
            panel.value = acquired
            opened = true
        } catch (t: Throwable) {
            if (t !is CancellationException && session === s) {
                failure.value = t.message ?: "DevTools unavailable"
            }
            throw t
        } finally {
            if (!opened) {
                cleanup(s)
            }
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

    private fun cleanup(s: Session) {
        if (session === s) {
            session = null
            if (active === this) active = null
            setDebuggingEnabled(false)
            panel.value = null
        } else if (!s.closed && session == null && (active === this || active == null)) {
            active = null
            setDebuggingEnabled(false)
        }
        if (s.closed) return
        s.closed = true
        s.watchJob?.cancel()
        s.watchJob = null
        s.socket?.cancel()
        s.socket = null
        s.transport.close()
        s.assets?.cancel()
        s.assets = null
        val regs = s.registrations.toList()
        s.registrations.clear()
        regs.asReversed().forEach {
            try {
                it.close()
            } catch (e: Exception) {
                failure.value = e.message ?: "Could not release inspector registration"
            }
        }
        val held = s.lease
        s.lease = null
        if (held != null) {
            releaseLease(held)
        }
    }

    override fun close() {
        val s = session
        if (s != null) {
            cleanup(s)
        } else if (active === this) {
            active = null
            setDebuggingEnabled(false)
            panel.value = null
        }
    }
}
