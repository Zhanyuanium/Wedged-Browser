package app.doubao.wedged.devtools

import android.content.Context
import android.content.res.AssetManager
import android.net.Uri
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.doubao.wedged.WedgedApplication
import app.doubao.wedged.core.*
import java.io.File
import java.io.IOException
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
    private val assetManager: AssetManager? = null,
    private val discoveryRetryDelayMs: Long = 150L,
) : DevToolsService, DefaultLifecycleObserver {
    constructor(
        context: Context,
        core: CoreService,
        host: WebViewHost,
        owner: LifecycleOwner,
        profile: String,
        setDebuggingEnabled: (Boolean) -> Unit = { enabled ->
            WebView.setWebContentsDebuggingEnabled(enabled)
            android.util.Log.i("WedgedDevTools", "setWebContentsDebuggingEnabled($enabled)")
        },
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
        assetManager = context.applicationContext.assets,
        core = core,
        host = host,
        owner = owner,
        profile = profile,
        setDebuggingEnabled = setDebuggingEnabled,
        releaseLease = releaseLease,
    )

    companion object {
        @Volatile private var active: AndroidDevToolsService? = null
        internal val isDebuggingActive: Boolean get() = active != null
    }

    private val main = CoroutineScope(SupervisorJob() + mainDispatcher)
    internal val isMainScopeActive: Boolean get() = main.isActive
    private val panel = MutableStateFlow<WebViewLease?>(null)
    override val frontend = panel.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val errorMessage = failure.asStateFlow()

    private enum class Connection { Connecting, Connected, Disconnected }

    private class Session(val target: WebViewLease, val transport: DevToolsTransport) {
        var watchJob: Job? = null
        var assets: InspectorAssets? = null
        var socket: WebSocket? = null
        var lease: WebViewLease? = null
        val registrations = mutableListOf<AutoCloseable>()
        var connection = Connection.Connecting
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

    private fun inspectedTab(target: WebViewLease): TabNode? {
        val model = core.viewModel.value
        if (target.owner.profile != profile || target.owner.role != SurfaceRole.Tab ||
            target.owner.id != model.activeTabId || !host.isCurrent(target)) return null
        val space = model.spaces.singleOrNull { it.id == model.activeSpaceId } ?: return null
        val tab = space.treeTabs.find { it.id == target.owner.id }
            ?: space.pinnedTabs.find { it.id == target.owner.id }
        return tab?.takeIf { isInspectable(it.url) }
    }

    private fun current(s: Session) = !s.closed && session === s &&
        s.lease?.let(host::isCurrent) == true && inspectedTab(s.target) != null

    private suspend fun discoverTarget(s: Session): Pair<String, String>? {
        var attempts = 0
        while (main.isActive && session === s && !s.closed) {
            check(current(s)) { "Inspected page or frontend closed" }
            attempts++
            try {
                val hash = runInterruptible(ioDispatcher) {
                    revision(s.transport.discover("/json/version"))
                }
                if (!main.isActive || s.closed) return null
                check(current(s)) { "Inspected page or frontend closed" }
                val targets = runInterruptible(ioDispatcher) { s.transport.discover("/json") }
                val tab = checkNotNull(inspectedTab(s.target)) { "Inspected page is no longer active" }
                val id = withContext(ioDispatcher) {
                    selectedTarget(targets, tab.url, tab.title, allowSingleLoadingFallback = tab.isLoading)
                }
                return hash to id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!main.isActive || s.closed) return null
                if (attempts >= 6 || !current(s) || (e !is IOException && e !is IllegalStateException)) throw e
                delay(discoveryRetryDelayMs)
            }
        }
        return null
    }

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
        var opening: Session? = null
        var opened = false
        try {
            check(main.isActive) { "DevTools service is destroyed" }
            active?.close()
            failure.value = null
            check(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                "DevTools requires a foreground activity"
            }
            requireNotNull(inspectedTab(target)) { "Unsupported or inactive inspection target" }
            val s = Session(target, transportFactory())
            opening = s
            session = s
            active = this@AndroidDevToolsService
            val acquired = host.acquire(SurfaceOwner(profile, target.owner.id, SurfaceRole.DevTools))
                ?: error("No free WebView slot for DevTools")
            if (session !== s || s.closed || !main.isActive) {
                releaseLease(acquired)
                return@withContext
            }
            s.lease = acquired
            check(current(s)) { "Inspected page or frontend closed" }
            setDebuggingEnabled(true)
            s.watchJob = main.launch {
                var ticks = 0
                while (session === s && !s.closed) {
                    delay(250)
                    if (!current(s)) fail(s, "Inspected page or frontend closed")
                    if (s.connection == Connection.Connected) ticks = 0
                    else if (++ticks >= 120) fail(s, "DevTools connection timed out")
                }
            }
            val (hash, id) = discoverTarget(s) ?: return@withContext
            if (session !== s || s.closed || !main.isActive) return@withContext
            check(current(s)) { "Inspected page or frontend closed" }
            val assets = InspectorAssets(root, hash, assetManager)
            s.assets = assets
            val origin = "https://$INSPECTOR_HOST"
            val rules = setOf(origin)
            val onBridgeMessage: (ScriptMessage, (String) -> Unit) -> Unit = { msg, reply ->
                if (current(s) && msg.mainFrame && msg.origin.toString() == origin) {
                    when (msg.body) {
                        "open" -> if (s.socket == null) {
                            try {
                                if (s.connection == Connection.Disconnected) setDebuggingEnabled(true)
                                s.connection = Connection.Connecting
                                s.socket = s.transport.connect(id, listener(s, reply))
                            } catch (_: IOException) {
                                notifyDisconnected(s, reply)
                            } catch (e: Exception) {
                                fail(s, e.message ?: "CDP connection failed")
                            }
                        }
                        "close" -> close()
                        else -> if (s.connection == Connection.Connected && s.socket?.send(msg.body) != true) {
                            fail(s, "CDP write failed")
                        }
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
            check(main.isActive && current(s)) { "DevTools frontend closed during setup" }
            panel.value = acquired
            opened = true
        } catch (t: Throwable) {
            if (t !is CancellationException && session === opening) {
                failure.value = t.message?.takeIf { it.isNotBlank() } ?: "Could not open DevTools"
            }
            throw t
        } finally {
            if (!opened) opening?.let(::cleanup)
        }
    }

    private fun notifyDisconnected(s: Session, reply: (String) -> Unit) {
        val socket = s.socket
        s.socket = null
        s.connection = Connection.Disconnected
        setDebuggingEnabled(false)
        socket?.cancel()
        if (current(s)) reply("disconnected") else cleanup(s)
    }

    private fun listener(s: Session, reply: (String) -> Unit) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            main.launch {
                if (s.socket === webSocket && current(s)) {
                    s.connection = Connection.Connected
                    reply("open")
                } else webSocket.cancel()
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            main.launch { if (s.socket === webSocket && current(s)) reply(text) }
        }

        private fun disconnected(webSocket: WebSocket) {
            main.launch {
                if (session !== s || s.socket !== webSocket) return@launch
                notifyDisconnected(s, reply)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = disconnected(webSocket)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnected(webSocket)
    }

    private fun cleanup(s: Session) {
        if (s.closed) return
        s.closed = true
        if (session === s) {
            session = null
            if (active === this) active = null
            panel.value = null
        }
        try {
            releaseResources(s)
        } finally {
            if (active == null) setDebuggingEnabled(false)
        }
    }

    private fun releaseResources(s: Session) {
        s.watchJob?.cancel()
        s.watchJob = null
        s.socket?.close(1000, "closed")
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
                if (failure.value == null) failure.value = e.message ?: "Could not release inspector registration"
            }
        }
        val held = s.lease
        s.lease = null
        if (held != null) releaseLease(held)
    }

    override fun close() {
        val s = session
        if (s != null) {
            cleanup(s)
        } else if (active === this || active == null) {
            active = null
            panel.value = null
            setDebuggingEnabled(false)
        }
    }
}
