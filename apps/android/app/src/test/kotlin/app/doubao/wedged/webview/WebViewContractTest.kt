package app.doubao.wedged.webview

import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import app.doubao.wedged.core.AdblockSummary
import app.doubao.wedged.core.BrowserViewModel
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.CosmeticFilterResult
import app.doubao.wedged.core.NavigationHistoryEntry
import app.doubao.wedged.core.NavigationHistorySnapshot
import app.doubao.wedged.core.Space
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.TabNode
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class WebViewContractTest {
    /** Reading any property other than method fails, including for a virtual origin. */
    private class Request(private val verb: String) : WebResourceRequest {
        override fun getMethod() = verb
        override fun getUrl(): Nothing = error("URL read")
        override fun isForMainFrame(): Nothing = error("frame read")
        override fun isRedirect(): Nothing = error("redirect read")
        override fun hasGesture(): Nothing = error("gesture read")
        override fun getRequestHeaders(): Nothing = error("headers read")
    }

    @Test fun nonGetsNeverReachAnyHandlerOrReadAnyOtherField() {
        val dispatched = mutableListOf<WebResourceRequest>()
        val client = GetOnlyClient { dispatched.add(it); null }
        for (method in listOf("HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "TRACE", "CONNECT",
            "PROPFIND", "get", "Get", "GET ", " GET", "", "CUSTOM")
        ) {
            assertNull(client.shouldInterceptRequest(null, Request(method)))
        }
        assertTrue(dispatched.isEmpty())
        val get = Request("GET")
        assertNull(client.shouldInterceptRequest(null, get))
        assertEquals(listOf(get), dispatched)
    }

    @Test fun blankAndInvalidHistoryCannotReplaceGoodCheckpoint() {
        val urls = listOf("https://first.test", "", "about:blank", "https://current.test", "file:///private")
        fun snapshot(index: Int) = history(urls.size, index, 12, 34) { NavigationHistoryEntry(urls[it], "title") }
        val good = snapshot(3)!!
        assertEquals(1, good.currentIndex)
        assertEquals(2, good.entries.size)
        assertEquals("https://current.test", good.currentUrl)
        for (bad in listOf(-1, 1, 2, 4, 5)) assertNull(snapshot(bad))
        for (bad in listOf(null, " ", " ABOUT:blank ", "about:blank#pending", "javascript:alert(0)", "content://x")) {
            assertNull(pageUrl(bad))
        }
        assertNull(good.copy(currentIndex = 2).currentUrl)
        assertNull(good.copy(scrollY = Double.NaN).currentUrl)
    }

    @Test fun longHistoryIsPrunedAroundTheCurrentEntry() {
        val snapshot = history(500, 420, 0, 200) { NavigationHistoryEntry("https://example.org/$it", "x".repeat(600)) }!!
        assertEquals(31, snapshot.entries.size)
        assertEquals("https://example.org/420", snapshot.currentUrl)
        assertTrue(snapshot.entries.all { it.title.length <= 512 })
    }

    @Test fun rubberBandDoesNotProduceDuplicateConsumedScroll() {
        assertEquals(0, consumedScroll(-3, -15, 200))
        assertEquals(4, consumedScroll(-5, 4, 200))
        assertEquals(10, consumedScroll(190, 235, 200))
        assertEquals(0, consumedScroll(235, 200, 200))
        assertEquals(-12, consumedScroll(205, 188, 200))
    }

    @Test fun rustReceivesDocumentAndResourceTypes() {
        assertEquals("document", resourceType(true, "script", null, "/a.js"))
        assertEquals("subdocument", resourceType(false, "iframe", null, "/frame"))
        assertEquals("xhr", resourceType(false, "empty", null, "/photo.jpg"))
        assertEquals("stylesheet", resourceType(false, null, "text/css,*/*", "/"))
        assertEquals("script", resourceType(false, null, null, "/app.mjs"))
    }

    @Test fun cosmeticScriptEscapesSelectorsAndPreservesScriptlets() {
        val source = CosmeticFilterResult(listOf("[class=\"ad\"]"), "run();").source()
        assertTrue(source.contains("display:none!important"))
        assertTrue(source.contains("\\\"ad\\\""))
        assertTrue(source.endsWith("run();"))
        assertEquals(source, CosmeticFilterResult(listOf(".ad"), source).source())
    }

    private enum class FakeBitmapConfig { HARDWARE, ARGB_8888 }

    private class FakeBitmap(
        val id: String,
        val config: FakeBitmapConfig,
        var recycled: Boolean = false,
    )

    @Test fun hardwareBitmapCopiesToArgb8888AndRecyclesOnlyTemporaryCopyOnSuccessAndFailure() {
        // 1. HARDWARE bitmap succeeds: copies to immutable ARGB_8888, compresses copy, recycles copy, keeps original.
        val cachedHw = FakeBitmap("cached-hw", FakeBitmapConfig.HARDWARE)
        var createdCopy: FakeBitmap? = null
        val steps = mutableListOf<String>()
        val encoded = encodeCompressibleBitmap(
            bitmap = cachedHw,
            hardwareConfig = FakeBitmapConfig.HARDWARE,
            softwareConfig = FakeBitmapConfig.ARGB_8888,
            configOf = { it.config },
            copy = { src, targetConfig, mutable ->
                assertSame(cachedHw, src)
                assertEquals(FakeBitmapConfig.ARGB_8888, targetConfig)
                assertFalse(mutable)
                steps += "copy:${targetConfig.name}"
                FakeBitmap("temp-sw", targetConfig).also { createdCopy = it }
            },
            recycle = { bmp ->
                steps += "recycle:${bmp.id}"
                bmp.recycled = true
            },
            compress = { bmp ->
                steps += "compress:${bmp.id}"
                assertNotSame("Must never call compress directly on HARDWARE bitmap", cachedHw, bmp)
                true
            },
        )
        assertTrue(encoded)
        assertEquals(listOf("copy:ARGB_8888", "compress:temp-sw", "recycle:temp-sw"), steps)
        assertTrue(checkNotNull(createdCopy).recycled)
        assertFalse("Cached HARDWARE bitmap must never be recycled", cachedHw.recycled)

        // 2. HARDWARE bitmap compression throws: finally block still recycles temp copy and spares original.
        val throwingHw = FakeBitmap("cached-hw-2", FakeBitmapConfig.HARDWARE)
        var throwingCopy: FakeBitmap? = null
        assertThrows(IllegalStateException::class.java) {
            encodeCompressibleBitmap(
                bitmap = throwingHw,
                hardwareConfig = FakeBitmapConfig.HARDWARE,
                softwareConfig = FakeBitmapConfig.ARGB_8888,
                configOf = { it.config },
                copy = { _, targetConfig, mutable ->
                    assertFalse(mutable)
                    FakeBitmap("temp-sw-2", targetConfig).also { throwingCopy = it }
                },
                recycle = { it.recycled = true },
                compress = { error("encode failure") },
            )
        }
        assertTrue("Temporary software copy must be recycled even when compress throws", checkNotNull(throwingCopy).recycled)
        assertFalse("Original cached bitmap must not be recycled on failure", throwingHw.recycled)

        // 3. HARDWARE bitmap copy returns null: skips compression gracefully without recycling original.
        var compressCalled = false
        val uncopyableHw = FakeBitmap("cached-hw-3", FakeBitmapConfig.HARDWARE)
        val skipped = encodeCompressibleBitmap(
            bitmap = uncopyableHw,
            hardwareConfig = FakeBitmapConfig.HARDWARE,
            softwareConfig = FakeBitmapConfig.ARGB_8888,
            configOf = { it.config },
            copy = { _, _, _ -> null },
            recycle = { it.recycled = true },
            compress = { compressCalled = true; true },
        )
        assertFalse(skipped)
        assertFalse(compressCalled)
        assertFalse(uncopyableHw.recycled)

        // 4. Already-software ARGB_8888 bitmap: compresses directly without copying or recycling cached bitmap.
        val cachedSw = FakeBitmap("cached-sw", FakeBitmapConfig.ARGB_8888)
        var copyInvoked = false
        assertTrue(
            encodeCompressibleBitmap(
                bitmap = cachedSw,
                hardwareConfig = FakeBitmapConfig.HARDWARE,
                softwareConfig = FakeBitmapConfig.ARGB_8888,
                configOf = { it.config },
                copy = { _, _, _ -> copyInvoked = true; null },
                recycle = { it.recycled = true },
                compress = { assertSame(cachedSw, it); true },
            ),
        )
        assertFalse(copyInvoked)
        assertFalse(cachedSw.recycled)
    }

    @Test fun scrollSettleRefreshesPreviewOnlyWhileEvictionAndCheckpointRunFullSaveState() {
        val tab = TabNode(
            id = "tab-1",
            spaceId = "space-1",
            parentTabId = null,
            orderKey = "a",
            title = "Article",
            url = "https://example.org/article",
            faviconUrl = null,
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
            localOrigin = null,
            lastActiveUnixMs = 1L,
            depth = 0,
        )
        val vm = MutableStateFlow(
            BrowserViewModel(
                activeSpaceId = "space-1",
                activeTabId = "tab-1",
                spaces = listOf(Space("space-1", "Main", "globe", "#000000", "a", emptyList(), listOf(tab))),
                adblock = AdblockSummary(true, 0L, 0, false),
                extensions = emptyList(),
                pwaApps = emptyList(),
                localProjects = emptyList(),
                syncPendingOpCount = 0L,
                deviceNodeId = "node-1",
            ),
        )
        val savedHistories = mutableListOf<Pair<String, NavigationHistorySnapshot>>()
        val coreService = Proxy.newProxyInstance(
            CoreService::class.java.classLoader,
            arrayOf(CoreService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getViewModel" -> vm
                "saveTabHistorySnapshot" -> {
                    savedHistories += (args[0] as String) to (args[1] as NavigationHistorySnapshot)
                    Unit
                }
                "saveTabNativeState" -> Unit
                else -> error("Unexpected CoreService call: ${method.name}")
            }
        } as CoreService

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val checkpoints = Checkpoints(
                scope = scope,
                previewsOrNull = null,
                missing = emptySet(),
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                versionProvider = { "1/test" },
            )
            var previewRefreshes = 0
            var historyCaptures = 0
            var nativeStateCaptures = 0
            var liveUrl: String? = null
            val snapshot = NavigationHistorySnapshot(
                currentIndex = 0,
                entries = listOf(NavigationHistoryEntry("https://example.org/article", "Article")),
                scrollX = 0.0,
                scrollY = 480.0,
            )
            val target = object : CheckpointTarget {
                override val owner = SurfaceOwner("personal", "tab-1", SurfaceRole.Tab)
                override val core: CoreService = coreService
                override val currentPageUrl: String? get() = liveUrl
                override fun refreshPreview(): Job {
                    previewRefreshes++
                    return Job().apply { complete() }
                }
                override fun captureHistory(): NavigationHistorySnapshot {
                    historyCaptures++
                    return snapshot
                }
                override fun captureNativeState(): Bundle? {
                    nativeStateCaptures++
                    return null
                }
            }

            // Blank / unnavigated WebView does not overwrite a good cached preview.
            assertNull(checkpoints.capturePreview(target))
            assertEquals(0, previewRefreshes)
            assertEquals(0, nativeStateCaptures)

            // Scroll settle (120ms debounce) path: lightweight preview refresh ONLY, zero saveState/Parcel.
            liveUrl = "https://example.org/article"
            assertNotNull(checkpoints.capturePreview(target))
            assertNotNull(checkpoints.capturePreview(target))
            assertEquals(2, previewRefreshes)
            assertEquals(0, historyCaptures)
            assertEquals("Scroll settle must never invoke WebViewCompat.saveState()", 0, nativeStateCaptures)
            assertTrue(savedHistories.isEmpty())

            // Zero remaining cleanup budget skips work immediately.
            assertTrue(checkpoints.capture(target, CleanupBudget(10L) { 50L }).isEmpty())
            assertEquals(0, nativeStateCaptures)

            // Eviction / background checkpoint path: runs full history + saveState capture and persists snapshot.
            val jobs = checkpoints.capture(target, CleanupBudget(Long.MAX_VALUE) { 100L })
            assertEquals(2, jobs.size)
            assertEquals(3, previewRefreshes)
            assertEquals(1, historyCaptures)
            assertEquals(1, nativeStateCaptures)
            assertEquals(listOf("tab-1" to snapshot), savedHistories)
            assertEquals(snapshot, checkpoints.acquired(target.owner)?.history)
        } finally {
            scope.cancel()
        }
    }

    @Test fun switchingTabsRefreshesOnlyTheSameProfileBackgroundBeforeDevToolsUsesLru() {
        fun verify(backgroundProfile: String, protectBing: Boolean, expectedVictim: String) {
            val pool = SurfacePool<SurfaceOwner>()
            val evicted = mutableListOf<SurfaceOwner>()
            fun acquire(id: String, role: SurfaceRole, profile: String = "personal") = checkNotNull(
                pool.acquire(
                    owner = SurfaceOwner(profile, id, role),
                    protected = { it.id == "github" || (protectBing && it.id == "bing") },
                    destroy = { evicted += it },
                ) { lease, _ -> lease.owner },
            )

            val bing = acquire("bing", SurfaceRole.Tab)
            val background = acquire("background", SurfaceRole.ExtensionBackground, backgroundProfile)
            val github = acquire("github", SurfaceRole.Tab)
            pool.touch(bing) // The background is now oldest, so touching GitHub alone would evict it.
            touchLeaseWithExtensions(pool, github)
            val inspector = acquire("inspector", SurfaceRole.DevTools)

            assertEquals(expectedVictim, evicted.single().id)
            assertTrue(pool.isCurrent(github))
            assertTrue(pool.isCurrent(inspector))
            assertEquals(expectedVictim != "bing", pool.isCurrent(bing))
            assertEquals(expectedVictim != "background", pool.isCurrent(background))
        }

        verify("personal", protectBing = false, expectedVictim = "bing")
        verify("personal", protectBing = true, expectedVictim = "background")
        verify("work", protectBing = false, expectedVictim = "background")
    }

    @Test fun reloadMaskClearsOnCommitFallbackAndEveryMainFrameExit() {
        val url = "https://example.org"
        fun verify(finish: SurfaceLoadState.(Long) -> Unit) {
            var visible = false
            val state = SurfaceLoadState { visible = it }
            val previous = state.onPageStarted()
            state.beginReloadMask()
            state.onVisualCommitComplete(previous)
            state.onRestoreFallbackTimeout(previous)
            assertTrue(visible)
            val version = state.onPageStarted()
            state.onReceivedError(false)
            state.onReceivedHttpError(false)
            assertTrue(state.reloadingMask)
            assertFalse(state.restoring)
            state.finish(version)
            assertFalse(state.reloadingMask)
            assertFalse(visible)
        }

        verify { onVisualCommitComplete(it) }
        verify { onReceivedError(true) }
        verify { onReceivedHttpError(true) }
        verify { onDownloadIntercepted(url) }
        verify { onStop() }
        verify { onUnbind() }
        verify { onExplicitLoadOrNavigate() }
        verify {
            assertTrue(onPageFinished(url, url, url))
            assertTrue(reloadingMask)
            onRestoreFallbackTimeout(it)
        }
    }

    @Test fun downloadStopsRestoreAndConsumesOnlyItsImmediateMainFrameAbort() {
        val state = SurfaceLoadState()
        val url = "https://example.org/file"
        assertTrue(state.beginRestore(url, null))
        state.onPageStarted()
        state.beginPrepare(url) { fail("Intercepted download must not continue loading") }
        state.onDownloadIntercepted(url, 100)
        assertNull(state.completePrepare())
        assertFalse(state.restoring)
        assertFalse(state.loading)
        assertFalse(state.consumeDownloadError(false, url, WebViewClient.ERROR_UNKNOWN, "", 101))
        assertFalse(state.consumeDownloadError(true, "$url/other", WebViewClient.ERROR_UNKNOWN, "", 102))
        assertTrue(state.consumeDownloadError(true, url, WebViewClient.ERROR_UNKNOWN, "", 103))
        assertFalse(state.consumeDownloadError(true, url, WebViewClient.ERROR_UNKNOWN, "", 104))

        state.onDownloadIntercepted(url, 200)
        assertTrue(state.consumeDownloadError(true, url, -3, "net::ERR_ABORTED", 201))
        state.onDownloadIntercepted(url, 300)
        assertFalse(state.consumeDownloadError(true, url, WebViewClient.ERROR_TIMEOUT, "Timeout", 301))
        state.onDownloadIntercepted(url, 400)
        assertFalse(state.consumeDownloadError(true, url, WebViewClient.ERROR_UNKNOWN, "", 1401))
        state.onDownloadIntercepted(url, 1500)
        state.onPageStarted()
        assertFalse(state.consumeDownloadError(true, url, WebViewClient.ERROR_UNKNOWN, "", 1501))
        assertTrue(state.loading)
    }

    @Test fun viewportClampsBothEdgesAndPreservesSitePadding() {
        val top = ViewportClearance.clamped(200, -1)
        assertEquals(160, top.top)
        assertEquals(0, top.bottom)
        assertEquals(top, ViewportClearance.clamped(160, 0))
        assertTrue(top.script().contains("spacer('__wedged_top_clearance__', 160, true)"))
        assertTrue(top.script().contains("spacer('__wedged_bottom_clearance__', 0, false)"))
        val bottom = ViewportClearance.clamped(-100, Int.MAX_VALUE)
        assertEquals(0, bottom.top)
        assertEquals(160, bottom.bottom)
        assertTrue(bottom.script().contains("spacer('__wedged_top_clearance__', 0, true)"))
        assertTrue(bottom.script().contains("spacer('__wedged_bottom_clearance__', 160, false)"))
        val both = ViewportClearance.clamped(24, 88)
        assertEquals(
            ":root { --wedged-top-clearance: 24px; --wedged-bottom-clearance: 88px; " +
                "scroll-padding-top: 24px; scroll-padding-bottom: 88px; }",
            both.css(),
        )
        assertFalse(both.script().contains("body.style"))
        assertTrue(both.script().contains("background:transparent"))
        assertTrue(both.script().contains("setAttribute('aria-hidden', 'true')"))
        assertEquals("", ViewportClearance.clamped(0, 0).css())
    }

    @Test fun horizontalClearanceSurvivesWithoutSystemBarsAndResetsOnRotation() {
        val left = ViewportClearance.clamped(0, 0, 44, -1)
        val right = ViewportClearance.clamped(0, 0, 0, 44)
        assertTrue(left.css().isNotEmpty())
        assertEquals(0, left.right)
        assertNotEquals(left, right)
        assertTrue(left.script().contains("document[key](css, 44, 0)"))
        assertTrue(right.script().contains("document[key](css, 0, 44)"))
    }

    @Test fun restoringAndLoadingAlwaysResetAcrossErrorsCancellationsInterceptsAndRedirects() {
        var observedRestoring = false
        val state = SurfaceLoadState { observedRestoring = it }

        // 1. restoreTab() early-exit preconditions and aborted/cancelled coroutine before load launches.
        assertFalse(state.beginRestore(targetUrl = "about:blank", currentViewUrl = null))
        assertFalse(observedRestoring)
        assertFalse(state.beginRestore(targetUrl = "https://example.org", currentViewUrl = "https://live.org"))
        assertFalse(observedRestoring)
        assertTrue(state.beginRestore(targetUrl = "https://example.org", currentViewUrl = null))
        assertTrue(observedRestoring)
        state.onRestoreAborted()
        assertFalse(state.restoring)
        assertFalse(observedRestoring)

        // 2. prepareDocument() with non-http(s) URL or cancelled/failed coroutine clears pending, restoring & loading.
        assertTrue(state.beginRestore("https://example.org", null))
        state.onPageStarted()
        assertNull(state.beginPrepare("javascript:alert(1)") {})
        assertNull(state.pending)
        assertFalse(state.restoring)
        assertFalse(state.loading)

        assertTrue(state.beginRestore("https://example.org", null))
        state.onPageStarted()
        assertNotNull(state.beginPrepare("https://example.org") {})
        assertNotNull(state.pending)
        state.abortPrepare()
        assertNull(state.pending)
        assertFalse(state.restoring)
        assertFalse(state.loading)

        // 3. Subframe errors do not clear main-frame state; main-frame errors (network & HTTP) reset immediately.
        assertTrue(state.beginRestore("https://example.org", null))
        state.onPageStarted()
        assertFalse(state.onReceivedError(isForMainFrame = false))
        assertFalse(state.onReceivedHttpError(isForMainFrame = false))
        assertTrue(state.restoring)
        assertTrue(state.loading)

        assertTrue(state.onReceivedError(isForMainFrame = true))
        assertFalse(state.restoring)
        assertFalse(state.loading)

        assertTrue(state.beginRestore("https://example.org", null))
        state.onPageStarted()
        assertTrue(state.onReceivedHttpError(isForMainFrame = true))
        assertFalse(state.restoring)
        assertFalse(state.loading)

        // 4. shouldOverrideUrlLoading intercepting main-frame navigation resets pending, restoring & loading.
        assertTrue(state.beginRestore("https://example.org", null))
        state.onPageStarted()
        state.beginPrepare("https://example.org/next") {}
        state.onMainFrameOverrideIntercepted()
        assertNull(state.pending)
        assertFalse(state.restoring)
        assertFalse(state.loading)

        // 5. onPageFinished redirect / SPA replaceState URL mismatch or error URL resets loading & restoring immediately.
        assertTrue(state.beginRestore("https://example.org/login", null))
        state.onPageStarted()
        assertFalse(
            state.onPageFinished(
                finishedUrl = "https://example.org/login",
                sourceUrl = "https://example.org/dashboard",
                viewUrl = "https://example.org/dashboard",
            ),
        )
        assertFalse(state.loading)
        assertFalse(state.restoring)

        assertTrue(state.beginRestore("https://example.org", null))
        state.onPageStarted()
        assertFalse(state.onPageFinished("chrome-error://chromewebdata/", "https://example.org", "chrome-error://chromewebdata/"))
        assertFalse(state.loading)
        assertFalse(state.restoring)

        // 6. Matching onPageFinished clears loading and visual commit / fallback timeout clears restoring.
        assertTrue(state.beginRestore("https://example.org", null))
        val doc = state.onPageStarted()
        assertTrue(state.onPageFinished("https://example.org", "https://example.org", "https://example.org"))
        assertFalse(state.loading)
        assertTrue(state.restoring)
        state.onVisualCommitComplete(doc - 1) // stale generation ignored
        assertTrue(state.restoring)
        state.onVisualCommitComplete(doc)
        assertFalse(state.restoring)

        assertTrue(state.beginRestore("https://example.org", null))
        val doc2 = state.onPageStarted()
        assertTrue(state.onPageFinished("https://example.org", "https://example.org", "https://example.org"))
        state.onRestoreFallbackTimeout(doc2 - 1)
        assertTrue(state.restoring)
        state.onRestoreFallbackTimeout(doc2)
        assertFalse(state.restoring)
    }

    @Test fun registerAndDocumentProbeEnforceIdenticalStrictHttpsContract() {
        // Valid strict-HTTPS origins and main-frame non-virtual document probes.
        for ((host, port, raw) in listOf(
            Triple("example.org", -1, "https://example.org"),
            Triple("EXAMPLE.ORG", 443, "https://EXAMPLE.ORG:443/"),
        )) {
            assertTrue(isStrictHttpsEndpoint("https", host, port, userInfo = null))
            assertTrue(isValidHttpsOrigin("https", host, port, null, "/", null, null, raw))
            assertTrue(isDocumentProbeCandidate(isForMainFrame = true, "https", host, port, userInfo = null))
        }

        // Scheme, port, userInfo, and host violations must be rejected identically by register and documentProbe.
        data class Case(val scheme: String?, val host: String?, val port: Int, val userInfo: String?, val raw: String)
        val rejected = listOf(
            Case("http", "example.org", -1, null, "http://example.org"),
            Case("http", "example.org", 80, null, "http://example.org:80"),
            Case("HTTPS", "example.org", -1, null, "HTTPS://example.org"),
            Case("ftp", "example.org", -1, null, "ftp://example.org"),
            Case(null, "example.org", -1, null, "example.org"),
            Case("https", "example.org", 8443, null, "https://example.org:8443"),
            Case("https", "example.org", 80, null, "https://example.org:80"),
            Case("https", "example.org", 0, null, "https://example.org:0"),
            Case("https", "example.org", -1, "user:pass", "https://user:pass@example.org"),
            Case("https", "example.org", 443, "user", "https://user@example.org:443"),
            Case("https", "example.org", -1, "", "https://@example.org"),
            Case("https", "example.org.", -1, null, "https://example.org."),
            Case("https", "", -1, null, "https://"),
            Case("https", null, -1, null, "https://"),
        )
        for (c in rejected) {
            assertFalse("Endpoint should be rejected: $c", isStrictHttpsEndpoint(c.scheme, c.host, c.port, c.userInfo))
            assertFalse(
                "Origin register should be rejected: $c",
                isValidHttpsOrigin(c.scheme, c.host, c.port, c.userInfo, "", null, null, c.raw),
            )
            assertFalse(
                "Document probe should be rejected: $c",
                isDocumentProbeCandidate(isForMainFrame = true, c.scheme, c.host, c.port, c.userInfo),
            )
        }

        // Subframe requests and virtual hosts are never eligible for documentProbe.
        assertFalse(isDocumentProbeCandidate(isForMainFrame = false, "https", "example.org", -1, null))
        for (virtualHost in listOf("background.wedged.local", "abc.ext.wedged.local", "proj.local.androidplatform.net")) {
            assertTrue(isValidHttpsOrigin("https", virtualHost, -1, null, "", null, null, "https://$virtualHost"))
            assertFalse(isDocumentProbeCandidate(isForMainFrame = true, "https", virtualHost, -1, null))
        }

        // Non-root path, query, or fragment are rejected for origin registration.
        assertFalse(isValidHttpsOrigin("https", "example.org", -1, null, "/app", null, null, "https://example.org/app"))
        assertFalse(isValidHttpsOrigin("https", "example.org", -1, null, "/", "a=1", null, "https://example.org/?a=1"))
        assertFalse(isValidHttpsOrigin("https", "example.org", -1, null, "/", null, "top", "https://example.org/#top"))
    }
}
