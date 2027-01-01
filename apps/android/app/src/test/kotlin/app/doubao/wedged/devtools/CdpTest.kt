package app.doubao.wedged.devtools

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import app.doubao.wedged.core.*
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test

class CdpTest {
    private class FakeLifecycleOwner(
        var state: Lifecycle.State = Lifecycle.State.RESUMED,
    ) : LifecycleOwner {
        val observers = mutableListOf<LifecycleObserver>()
        override val lifecycle: Lifecycle = object : Lifecycle() {
            override val currentState: State get() = state
            override fun addObserver(observer: LifecycleObserver) {
                observers += observer
            }
            override fun removeObserver(observer: LifecycleObserver) {
                observers -= observer
            }
        }
    }

    private class FakeWebViewHost : WebViewHost {
        private val slots = arrayOfNulls<WebViewLease>(WebViewHost.MAX_SLOTS)
        private var nextGeneration = 1L
        override val leases = MutableStateFlow<List<WebViewLease>>(emptyList())
        override val missingFeatures = MutableStateFlow<Set<String>>(emptySet())

        fun seed(owner: SurfaceOwner, slot: Int = 0): WebViewLease {
            val lease = WebViewLease(owner, slot, nextGeneration++)
            slots[slot] = lease
            leases.value = slots.filterNotNull()
            return lease
        }

        override suspend fun acquire(owner: SurfaceOwner): WebViewLease? {
            val freeSlot = slots.indexOfFirst { it == null }
            if (freeSlot < 0) return null
            return seed(owner, freeSlot)
        }

        override suspend fun release(lease: WebViewLease) {
            if (slots[lease.slot] == lease) {
                slots[lease.slot] = null
                leases.value = slots.filterNotNull()
            }
        }

        override fun currentLease(slot: Int): WebViewLease? = slots.getOrNull(slot)
        override fun restoreTab(lease: WebViewLease) = Unit
        override suspend fun manifestLink(lease: WebViewLease, pageUrl: String): String? = null
        @Composable
        override fun Viewport(lease: WebViewLease?, modifier: Modifier, onScroll: (ScrollDelta) -> Unit) = Unit
        override fun load(lease: WebViewLease, url: String) = Unit
        override fun navigate(lease: WebViewLease, action: Navigation) = Unit
        override fun preview(owner: SurfaceOwner): Bitmap? = null
        override fun registerGet(lease: WebViewLease, origin: Uri, handler: GetHandler) = AutoCloseable {}
        override fun registerNavigation(lease: WebViewLease, override: (String) -> Boolean) = AutoCloseable {}
        override fun registerScript(lease: WebViewLease, script: DocumentScript) = AutoCloseable {}
        override fun registerBridge(
            lease: WebViewLease,
            world: String,
            name: String,
            originRules: Set<String>,
            receive: (ScriptMessage, reply: (String) -> Unit) -> Unit,
        ) = AutoCloseable {}
        override suspend fun checkpoint(deadlineUptimeMs: Long) = Unit
    }

    private fun fakeCore(model: StateFlow<BrowserViewModel>): CoreService =
        Proxy.newProxyInstance(
            CoreService::class.java.classLoader,
            arrayOf(CoreService::class.java),
        ) { _, method, _ ->
            if (method.name == "getViewModel" && method.parameterCount == 0) {
                model
            } else {
                throw UnsupportedOperationException("Unexpected call: ${method.name}")
            }
        } as CoreService

    private fun sampleViewModel(
        tabId: String = "tab-1",
        url: String = "https://site.example/app",
        title: String = "Target Tab",
        isLoading: Boolean = false,
    ): BrowserViewModel {
        val tab = TabNode(
            id = tabId,
            spaceId = "space-1",
            orderKey = "a0",
            title = title,
            url = url,
            isPinned = false,
            isActive = true,
            isLoading = isLoading,
            canGoBack = false,
            canGoForward = false,
            isMuted = false,
            isAudible = false,
            memoryTier = TabMemoryTier.Active,
            blockedCount = 0,
            isLocalProject = false,
            lastActiveUnixMs = 1_000L,
            depth = 0,
        )
        return BrowserViewModel(
            activeSpaceId = "space-1",
            activeTabId = tabId,
            spaces = listOf(
                Space(
                    id = "space-1",
                    name = "Main",
                    iconGlyph = "●",
                    accentHex = "#4568C4",
                    orderKey = "a0",
                    pinnedTabs = emptyList(),
                    treeTabs = listOf(tab),
                ),
            ),
            adblock = AdblockSummary(true, 0L, 0, false),
            extensions = emptyList(),
            pwaApps = emptyList(),
            localProjects = emptyList(),
            syncPendingOpCount = 0L,
            deviceNodeId = "node-1",
        )
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("wedged-cdp-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun discoveryAndUpgradeAlwaysUseLocalhost() {
        for (path in listOf("/json", "/json/version", "/devtools/page/F8C2")) {
            val request = cdpRequest(path)
            assertEquals("localhost", request.header("Host"))
            assertEquals(path, request.url.encodedPath)
        }
        assertThrows(IllegalArgumentException::class.java) { cdpRequest("/devtools/page/foo/../browser") }
    }

    @Test fun exactWebKitRevisionOrExplicitFailure() {
        val hash = "0123456789abcdef".repeat(2) + "01234567"
        assertEquals(hash, revision("""{"Browser":"Chrome/150","WebKit-Version":"537.36 (@$hash)"}"""))
        assertThrows(IllegalStateException::class.java) { revision("""{"Browser":"Chrome/150"}""") }
        assertThrows(IllegalStateException::class.java) { revision("""{"WebKit-Version":"@deadbeef"}""") }
    }

    @Test fun disambiguatesDualSameUrlTabsByActivityTitleAndOrderAndRejectsAuxiliaryHosts() {
        val url = "https://site.example/index"
        val worker = """{"id":"wrong","type":"worker","url":"$url"}"""
        val tabA = """{"id":"A1","type":"page","url":"$url","title":"First Tab"}"""
        val tabB = """{"id":"B2","type":"page","url":"$url","title":"Second Tab"}"""

        assertEquals("A1", selectedTarget("[$worker,$tabA]", url))
        // Title match takes precedence over list order when two tabs share the same URL.
        assertEquals("B2", selectedTarget("[$tabA,$tabB]", url, expectedTitle = "Second Tab"))
        assertEquals("A1", selectedTarget("[$tabA,$tabB]", url, expectedTitle = "First Tab"))
        // Falls back deterministically to list order when titles tie or expectedTitle is absent.
        assertEquals("A1", selectedTarget("[$tabA,$tabB]", url, expectedTitle = "Unmatched"))
        assertEquals("A1", selectedTarget("[$tabA,$tabB]", url))

        // Unattached and active/visible targets win over attached or hidden background tabs.
        val attachedFirst = """{"id":"A1","type":"page","url":"$url","title":"Same","attached":true}"""
        val freeSecond = """{"id":"B2","type":"page","url":"$url","title":"Same","attached":false}"""
        assertEquals("B2", selectedTarget("[$attachedFirst,$freeSecond]", url, expectedTitle = "Same"))

        val hiddenFirst = """{"id":"A1","type":"page","url":"$url","title":"Same","description":"{\"visible\":false}"}"""
        val visibleSecond = """{"id":"B2","type":"page","url":"$url","title":"Same","description":"{\"visible\":true}"}"""
        assertEquals("B2", selectedTarget("[$hiddenFirst,$visibleSecond]", url, expectedTitle = "Same"))

        assertThrows(IllegalStateException::class.java) { selectedTarget("[$worker]", url) }
        for (aux in listOf(
            "https://devtools.wedged.local/inspector.html",
            "https://a.ext.wedged.local/popup",
            "https://background.wedged.local/",
        )) {
            val auxPage = """{"id":"A1","type":"page","url":"$aux"}"""
            assertThrows(IllegalArgumentException::class.java) { selectedTarget("[$auxPage]", aux) }
        }
    }

    @Test fun prefersExactThenNormalizedThenHostAndRegistrableDomainAfterRedirect() {
        val url = "https://bing.com/search?q=one#first"
        val exact = """{"id":"exact","type":"page","url":"$url","attached":true}"""
        val normalized = """{"id":"normalized","type":"page","url":"https://bing.com/search/?q=one#new"}"""
        val sameHost = """{"id":"host","type":"page","url":"https://bing.com/search?q=two"}"""
        val redirected = """{"id":"cn","type":"page","url":"https://cn.bing.com/?form=test"}"""
        val unrelated = """{"id":"other","type":"page","url":"https://notbing.com/","active":true,"title":"Bing"}"""

        assertEquals("exact", selectedTarget("[$normalized,$exact]", url))
        assertEquals("normalized", selectedTarget("[$sameHost,$normalized]", url))
        assertEquals("host", selectedTarget("[$redirected,$sameHost]", url))
        assertEquals("cn", selectedTarget("[$unrelated,$redirected]", "https://bing.com", "Bing"))
        assertEquals("cn", selectedTarget("[$redirected]", "https://bing.com/"))
        assertEquals("other", selectedTarget("[$redirected,$unrelated]", "https://start.example/"))
        val titled = """{"id":"title","type":"page","url":"https://new.example/","title":"Moved"}"""
        assertEquals("title", selectedTarget("[$unrelated,$titled]", "https://start.example/", "Moved"))
    }

    @Test fun fallbackRequiresUrlTitleOrAnUnattachedForegroundPage() {
        val page = "https://site.example/start"
        val hidden = """{"id":"hidden","type":"page","url":"https://other.example/","visible":false}"""
        val unknown = """{"id":"unknown","type":"page","url":"https://elsewhere.example/"}"""
        val attached = """{"id":"busy","type":"page","url":"https://busy.example/","active":true,"attached":true}"""
        for (targets in listOf("[$hidden]", "[$unknown]", "[$attached]", "[$hidden,$attached,$unknown]")) {
            val failure = assertThrows(IllegalStateException::class.java) { selectedTarget(targets, page) }
            assertEquals("Selected page unavailable", failure.message)
        }
        val related = """{"id":"site","type":"page","url":"https://site.example/new","visible":false}"""
        val active = """{"id":"moved","type":"page","url":"https://new.example/","description":"{\"visible\":true}"}"""
        assertEquals("site", selectedTarget("[$hidden,$related]", page))
        assertEquals("moved", selectedTarget("[$active]", page))
        assertEquals("moved", selectedTarget("[$hidden,$attached,$active]", page))
    }

    @Test fun loadingFallbackRequiresOneUnattachedNonHiddenPage() {
        val url = "https://site.example/start"
        val blank = """{"id":"blank","type":"page","url":"about:blank","visible":true}"""
        val other = """{"id":"other","type":"page","url":"https://other.example/","active":true}"""
        val unknown = """{"id":"unknown","type":"page","url":"https://new.example/"}"""
        val hidden = """{"id":"hidden","type":"page","url":"about:blank","description":"{\"visible\":false}"}"""
        val attached = """{"id":"busy","type":"page","url":"about:blank","attached":true}"""
        val inspector = """{"id":"self","type":"page","url":"https://devtools.wedged.local/"}"""
        fun loading(json: String) = selectedTarget(json, url, allowSingleLoadingFallback = true)

        assertThrows(IllegalStateException::class.java) { selectedTarget("[$blank]", url) }
        assertEquals("blank", loading("[$blank,$hidden,$attached,$inspector]"))
        assertEquals("unknown", loading("[$unknown]"))
        for (targets in listOf("[$hidden,$attached]", "[$blank,$other]", "[$unknown,$other]")) {
            val failure = assertThrows(IllegalStateException::class.java) { loading(targets) }
            assertEquals("Selected page unavailable", failure.message)
        }
    }

    @Test fun fallbackExcludesAuxiliaryPagesInvalidUrlsAndMalformedIds() {
        val excluded = """
            {"id":"self","type":"page","url":"https://devtools.wedged.local./inspector.html"},
            {"id":"ext","type":"page","url":"https://test.ext.wedged.local/popup"},
            {"id":"bg","type":"page","url":"https://background.wedged.local/"},
            {"id":"blank","type":"page","url":"about:blank"},
            {"id":"worker","type":"worker","url":"https://site.example/"},
            {"id":"../bad","type":"page","url":"https://site.example/"}
        """.trimIndent()
        val url = "https://site.example/"
        val valid = """{"id":"ok","type":"page","url":"https://redirect.example/","active":true}"""
        assertEquals("ok", selectedTarget("[$excluded,$valid]", url))
        val failure = assertThrows(IllegalStateException::class.java) { selectedTarget("[$excluded]", url) }
        assertEquals("Selected page unavailable", failure.message)
        for (unsupported in listOf("about:blank", "data:text/html,test", "file://remote/path", "javascript:void(0)")) {
            assertThrows(IllegalStateException::class.java) { selectedTarget("[$valid]", unsupported) }
        }
        val local = """{"id":"local","type":"page","url":"file:///folder/index.html#new"}"""
        assertEquals("local", selectedTarget("[$valid,$local]", "file:///folder/index.html"))
    }

    @Test fun inspectorStreamsBundledEntryAndDependenciesUnlessRevisionCacheExists() = withTempDir { dir ->
        val hash = "a".repeat(40)
        val assets = InspectorAssets(dir, hash)
        fun read(path: String) = assets.asset(path).bufferedReader().use { it.readText() }
        val html = read("inspector.html")
        assertTrue(html.contains("inspector.js"))
        assertTrue(html.contains("inspector.css"))
        assertFalse(html.contains("appspot.com"))
        for (path in listOf("inspector.css", "inspector.js", "ui.js", "elements.js", "console.js", "network.js", "sources.js")) {
            assertTrue(path, read(path).isNotBlank())
        }
        assertFalse(File(dir, "inspector").exists())
        val cached = File(dir, "inspector/$hash/inspector.html")
        cached.parentFile?.mkdirs()
        cached.writeText("cached inspector")
        assertEquals("cached inspector", read("inspector.html"))
        assertThrows(IllegalArgumentException::class.java) { read("../inspector.html") }
    }

    @Test fun inspectorAssetsClientConfiguresExplicitCallConnectAndReadTimeouts() = withTempDir { dir ->
        val hash = "0123456789abcdef".repeat(2) + "01234567"
        val assets = InspectorAssets(dir, hash)
        assertTrue(assets.client.callTimeoutMillis > 0)
        assertTrue(assets.client.connectTimeoutMillis > 0)
        assertTrue(assets.client.readTimeoutMillis > 0)
        assertFalse(assets.client.followRedirects)
        assertFalse(assets.client.followSslRedirects)
    }

    @Test fun repeatedCloseDisablesDebuggingUnlessAnotherServiceOwnsTheSession() = withTempDir { dir ->
        val model = MutableStateFlow(sampleViewModel())
        val host = FakeWebViewHost()
        val tab = host.seed(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab))
        val owner = FakeLifecycleOwner()
        val calls = mutableListOf<Boolean>()
        val released = mutableListOf<WebViewLease>()
        fun service() = AndroidDevToolsService(
            root = dir,
            core = fakeCore(model),
            host = host,
            owner = owner,
            profile = "Wedged",
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            setDebuggingEnabled = { calls += it },
            releaseLease = { released += it },
            transportFactory = {
                object : DevToolsTransport {
                    override fun discover(path: String): String = when (path) {
                        "/json/version" -> """{"Revision":"@${"a".repeat(40)}"}"""
                        "/json" -> """[{"id":"tab","type":"page","url":"https://site.example/app"}]"""
                        else -> error("Unexpected path: $path")
                    }
                    override fun connect(id: String, listener: WebSocketListener): WebSocket = error("Unexpected connect")
                    override fun close() = Unit
                }
            },
            attachFrontend = { _, _, _, _, _, _ -> emptyList() },
        )
        val inspector = service()
        try {
            assertFalse(AndroidDevToolsService.isDebuggingActive)
            inspector.close()
            inspector.close()
            assertEquals(listOf(false, false, false), calls)
            calls.clear()

            runBlocking { inspector.open(tab) }
            assertTrue(AndroidDevToolsService.isDebuggingActive)
            val lease = checkNotNull(inspector.frontend.value)
            val idle = service()
            idle.close()
            idle.onDestroy(owner)
            assertTrue(AndroidDevToolsService.isDebuggingActive)
            assertEquals(listOf(true), calls)

            inspector.close()
            assertFalse(AndroidDevToolsService.isDebuggingActive)
            assertNull(inspector.frontend.value)
            inspector.close()
            assertEquals(listOf(true, false, false), calls)
            assertEquals(listOf(lease), released)
        } finally {
            inspector.onDestroy(owner)
        }
    }

    @Test fun openSynchronouslyDisablesDebuggingAndReleasesLeaseOnCancellation() = withTempDir { dir ->
        val model = MutableStateFlow(sampleViewModel())
        val host = FakeWebViewHost()
        val tabLease = host.seed(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab), slot = 0)
        val owner = FakeLifecycleOwner()
        val debuggingCalls = mutableListOf<Boolean>()
        val releasedLeases = mutableListOf<WebViewLease>()
        var transportClosed = false

        val service = AndroidDevToolsService(
            root = dir,
            core = fakeCore(model),
            host = host,
            owner = owner,
            profile = "Wedged",
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            setDebuggingEnabled = { debuggingCalls += it },
            releaseLease = { lease ->
                releasedLeases += lease
            },
            transportFactory = {
                object : DevToolsTransport {
                    override fun discover(path: String): String {
                        assertTrue("Debugging should be enabled before discovery", debuggingCalls.last())
                        throw CancellationException("Simulated open cancellation")
                    }
                    override fun connect(id: String, listener: WebSocketListener): WebSocket =
                        error("Should not connect")
                    override fun close() {
                        transportClosed = true
                    }
                }
            },
        )

        assertThrows(CancellationException::class.java) {
            runBlocking { service.open(tabLease) }
        }
        assertFalse("Debugging must be disabled synchronously on cancellation", debuggingCalls.last())
        assertFalse(AndroidDevToolsService.isDebuggingActive)
        assertEquals(1, releasedLeases.size)
        assertEquals(SurfaceRole.DevTools, releasedLeases.single().owner.role)
        assertTrue(transportClosed)
        assertNull(service.errorMessage.value)
        assertNull(service.frontend.value)
    }

    @Test fun openSynchronouslyDisablesDebuggingAndReleasesLeaseOnThrowableAndError() = withTempDir { dir ->
        for (failureToThrow in listOf<Throwable>(
            IllegalStateException("CDP discovery failure"),
            AssertionError("Simulated fatal Error"),
        )) {
            val model = MutableStateFlow(sampleViewModel())
            val host = FakeWebViewHost()
            val tabLease = host.seed(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab), slot = 0)
            val owner = FakeLifecycleOwner()
            val debuggingCalls = mutableListOf<Boolean>()
            val releasedLeases = mutableListOf<WebViewLease>()
            var discoveryAttempts = 0

            val service = AndroidDevToolsService(
                root = dir,
                core = fakeCore(model),
                host = host,
                owner = owner,
                profile = "Wedged",
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                discoveryRetryDelayMs = 0L,
                setDebuggingEnabled = { debuggingCalls += it },
                releaseLease = { releasedLeases += it },
                transportFactory = {
                    object : DevToolsTransport {
                        override fun discover(path: String): String {
                            assertTrue(debuggingCalls.last())
                            discoveryAttempts++
                            throw failureToThrow
                        }
                        override fun connect(id: String, listener: WebSocketListener): WebSocket =
                            error("Should not connect")
                        override fun close() = Unit
                    }
                },
            )

            val caught = runCatching { runBlocking { service.open(tabLease) } }.exceptionOrNull()
            assertNotNull("Expected failure to propagate from open()", caught)
            assertEquals(failureToThrow.javaClass, caught!!.javaClass)
            assertEquals(failureToThrow.message, caught.message)
            assertEquals(failureToThrow.message, service.errorMessage.value)
            assertEquals(if (failureToThrow is IllegalStateException) 6 else 1, discoveryAttempts)
            assertFalse("Debugging must be disabled synchronously on ${failureToThrow.javaClass.simpleName}",
                debuggingCalls.last())
            assertFalse(AndroidDevToolsService.isDebuggingActive)
            assertEquals(1, releasedLeases.size)
            assertEquals(SurfaceRole.DevTools, releasedLeases.single().owner.role)
            assertNull(service.frontend.value)
        }
    }

    @Test fun discoveryRetriesCanceledAndMissingTargetsWithTheLatestLoadingState() = withTempDir { dir ->
        val model = MutableStateFlow(sampleViewModel())
        val host = FakeWebViewHost()
        val tab = host.seed(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab))
        val owner = FakeLifecycleOwner()
        val events = mutableListOf<String>()
        var attempts = 0
        val service = AndroidDevToolsService(
            root = dir,
            core = fakeCore(model),
            host = host,
            owner = owner,
            profile = "Wedged",
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            discoveryRetryDelayMs = 0L,
            setDebuggingEnabled = { events += "debug=$it" },
            releaseLease = { events += "release" },
            transportFactory = {
                object : DevToolsTransport {
                    override fun discover(path: String): String = when (path) {
                        "/json/version" -> {
                            if (++attempts == 1) throw IOException("Canceled")
                            """{"Revision":"@${"a".repeat(40)}"}"""
                        }
                        "/json" -> {
                            if (attempts == 3) model.value = sampleViewModel(isLoading = true)
                            """[{"id":"loading","type":"page","url":"about:blank"}]"""
                        }
                        else -> error("Unexpected path: $path")
                    }
                    override fun connect(id: String, listener: WebSocketListener): WebSocket = error("Unexpected connect")
                    override fun close() { events += "transport closed" }
                }
            },
            attachFrontend = { _, _, id, _, _, _ ->
                events += "bound=$id"
                emptyList()
            },
        )
        try {
            runBlocking { service.open(tab) }
            assertEquals(3, attempts)
            assertNull(service.errorMessage.value)
        } finally {
            service.onDestroy(owner)
        }
        assertEquals(
            listOf("debug=false", "debug=true", "bound=loading", "transport closed", "release", "debug=false"),
            events,
        )
    }

    @Test fun redirectDuringDiscoveryKeepsLeaseButVirtualNavigationAndPauseRevokeAccess() = withTempDir { dir ->
        val model = MutableStateFlow(sampleViewModel())
        val host = FakeWebViewHost()
        val tab = host.seed(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab))
        val owner = FakeLifecycleOwner()
        val calls = mutableListOf<Boolean>()
        val released = mutableListOf<WebViewLease>()
        lateinit var current: () -> Boolean
        val service = AndroidDevToolsService(
            root = dir,
            core = fakeCore(model),
            host = host,
            owner = owner,
            profile = "Wedged",
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            setDebuggingEnabled = { calls += it },
            releaseLease = { released += it },
            transportFactory = {
                object : DevToolsTransport {
                    override fun discover(path: String): String {
                        if (path == "/json/version") return """{"Revision":"@${"a".repeat(40)}"}"""
                        model.value = sampleViewModel(url = "https://new.example/redirected#page")
                        return """[{"type":"page","id":"real","url":"https://new.example/redirected"}]"""
                    }
                    override fun connect(id: String, listener: WebSocketListener): WebSocket = error("Unexpected connect")
                    override fun close() = Unit
                }
            },
            attachFrontend = { _, _, id, isCurrent, _, _ ->
                assertEquals("real", id)
                current = isCurrent
                emptyList()
            },
        )
        owner.state = Lifecycle.State.STARTED
        assertThrows(IllegalStateException::class.java) { runBlocking { service.open(tab) } }
        assertEquals("DevTools requires a foreground activity", service.errorMessage.value)
        owner.state = Lifecycle.State.RESUMED
        assertEquals(listOf(false), calls)
        runBlocking { service.open(tab) }
        assertNull(service.errorMessage.value)
        assertTrue(current())
        model.value = sampleViewModel(url = "https://background.wedged.local/")
        assertFalse(current())
        service.onPause(owner)
        assertEquals(listOf(false, true, false), calls)
        assertNull(service.frontend.value)
        assertEquals(1, released.size)
        service.onStop(owner)
        service.onDestroy(owner)
        assertEquals(1, released.size)
    }

    @Test fun onDestroySynchronouslyDisablesDebuggingReleasesLeaseRemovesObserverAndCancelsScope() = withTempDir { dir ->
        val hash = "0123456789abcdef".repeat(2) + "01234567"
        val cachedHtml = File(dir, "inspector/$hash/inspector.html")
        cachedHtml.parentFile?.mkdirs()
        cachedHtml.writeText("<!doctype html><title>Inspector</title>")

        val pageUrl = "https://site.example/app"
        val model = MutableStateFlow(sampleViewModel(url = pageUrl, title = "Target Tab"))
        val host = FakeWebViewHost()
        val tabLease = host.seed(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab), slot = 0)
        val owner = FakeLifecycleOwner()
        val debuggingCalls = mutableListOf<Boolean>()
        val releasedLeases = mutableListOf<WebViewLease>()
        var boundTargetId: String? = null
        var registrationClosed = false

        val service = AndroidDevToolsService(
            root = dir,
            core = fakeCore(model),
            host = host,
            owner = owner,
            profile = "Wedged",
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            setDebuggingEnabled = { debuggingCalls += it },
            releaseLease = { releasedLeases += it },
            transportFactory = {
                object : DevToolsTransport {
                    override fun discover(path: String): String = when (path) {
                        "/json/version" -> """{"WebKit-Version":"537.36 (@$hash)"}"""
                        "/json" -> """[
                            {"id":"A1","type":"page","url":"$pageUrl","title":"Other Tab"},
                            {"id":"B2","type":"page","url":"$pageUrl","title":"Target Tab"}
                        ]"""
                        else -> error("Unexpected path: $path")
                    }
                    override fun connect(id: String, listener: WebSocketListener): WebSocket =
                        error("Unexpected connect")
                    override fun close() = Unit
                }
            },
            attachFrontend = { _, _, id, _, _, _ ->
                boundTargetId = id
                listOf(AutoCloseable { registrationClosed = true })
            },
        )

        assertTrue(service in owner.observers)
        runBlocking { service.open(tabLease) }

        val devToolsLease = service.frontend.value
        assertNotNull(devToolsLease)
        assertEquals("B2", boundTargetId)
        assertTrue(debuggingCalls.last())
        assertTrue(service.isMainScopeActive)
        assertTrue(releasedLeases.isEmpty())

        service.onDestroy(owner)

        assertFalse("onDestroy must synchronously disable debugging", debuggingCalls.last())
        assertEquals(listOf(devToolsLease), releasedLeases)
        assertTrue("onDestroy must close active registrations", registrationClosed)
        assertNull(service.frontend.value)
        assertFalse("onDestroy must unregister lifecycle observer", service in owner.observers)
        assertFalse("onDestroy must cancel main CoroutineScope", service.isMainScopeActive)
    }
}
