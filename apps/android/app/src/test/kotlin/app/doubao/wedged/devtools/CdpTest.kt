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
        override fun Viewport(lease: WebViewLease, modifier: Modifier, onScroll: (ScrollDelta) -> Unit) = Unit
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
    ): BrowserViewModel {
        val tab = TabNode(
            id = tabId,
            spaceId = "space-1",
            orderKey = "a0",
            title = title,
            url = url,
            isPinned = false,
            isActive = true,
            isLoading = false,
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

    @Test fun inspectorAssetsClientConfiguresExplicitCallConnectAndReadTimeouts() = withTempDir { dir ->
        val hash = "0123456789abcdef".repeat(2) + "01234567"
        val assets = InspectorAssets(dir, hash)
        assertTrue(assets.client.callTimeoutMillis > 0)
        assertTrue(assets.client.connectTimeoutMillis > 0)
        assertTrue(assets.client.readTimeoutMillis > 0)
        assertFalse(assets.client.followRedirects)
        assertFalse(assets.client.followSslRedirects)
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
        assertEquals(1, releasedLeases.size)
        assertEquals(SurfaceRole.DevTools, releasedLeases.single().owner.role)
        assertTrue(transportClosed)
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
                        override fun discover(path: String): String {
                            assertTrue(debuggingCalls.last())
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
            assertFalse("Debugging must be disabled synchronously on ${failureToThrow.javaClass.simpleName}",
                debuggingCalls.last())
            assertEquals(1, releasedLeases.size)
            assertEquals(SurfaceRole.DevTools, releasedLeases.single().owner.role)
            assertNull(service.frontend.value)
        }
    }

    @Test fun onDestroySynchronouslyDisablesDebuggingReleasesLeaseRemovesObserverAndCancelsScope() = withTempDir { dir ->
        val hash = "0123456789abcdef".repeat(2) + "01234567"
        val cachedHtml = File(dir, "inspector/$hash/inspector.html")
        cachedHtml.parentFile.mkdirs()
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
