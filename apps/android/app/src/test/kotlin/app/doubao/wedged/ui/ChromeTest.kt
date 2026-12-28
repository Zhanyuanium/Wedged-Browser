package app.doubao.wedged.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import app.doubao.wedged.core.*
import app.doubao.wedged.core.AddressAnchor.*
import app.doubao.wedged.isExternalHtmlViewIntent
import app.doubao.wedged.motion.BrowserMotionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChromeTest {
    private val narrow = Stage(412f, 900f, 1f, 24f, 32f, 40f, 36f, false)

    @Test fun resizeWhileEditingChangesOnlyTheAnchor() {
        val controller = BrowserMotionController()
        val wide = narrow.copy(width = 1024f)
        controller.updateChrome(wide.wide, false, false)
        assertEquals(WideDocked, controller.anchor.value)
        controller.updateChrome(wide.wide, true, false)
        assertEquals(WideFocused, controller.anchor.value)
        assertEquals(512f, wide.anchor(controller.anchor.value).x, 0f)
        controller.updateChrome(narrow.wide, true, false)
        assertEquals(NarrowFocused, controller.anchor.value)
        assertTrue(controller.canHandleBack.value)
        controller.updateChrome(narrow.wide, false, false)
        assertEquals(NarrowCapsule, controller.anchor.value)
        assertFalse(controller.canHandleBack.value)
        assertEquals(narrow.anchor(NarrowFocused).y, narrow.anchor(NarrowCapsule).y, 0f)
    }

    @Test fun roundedCornersAndSystemInsetsAreOutsideTheHitRegion() {
        val pill = narrow.anchor(NarrowCapsule)
        assertTrue(pill.contains(Offset(pill.x, pill.y)))
        assertFalse(pill.contains(Offset(pill.x - pill.width / 2, pill.y - 20)))
        assertFalse(narrow.safe(Offset(23.99f, pill.y)))
        assertFalse(narrow.safe(Offset(381f, pill.y)))
        assertFalse(narrow.safe(Offset(pill.x, 865f)))
        assertTrue(narrow.safe(Offset(pill.x, pill.y + pill.height / 2)))
        assertEquals(narrow.activeY, pill.y - narrow.pullDistance, .001f)
    }

    @Test fun arrivingPillCanBeRegrabbedBeforeTheFlightFinishes() {
        val zones = HitZones()
        val pill = narrow.anchor(NarrowCapsule)
        for (i in -1..1) {
            zones.pills[i + 1] = pill.copy(x = narrow.tabs.center(i, .78f))
        }
        val point = Offset(pill.x, pill.y)
        assertFalse(zones.pills[1]!!.contains(point))
        assertTrue(zones.containsPill(point))
        assertFalse(zones.containsPill(Offset(pill.x, pill.y - pill.height)))
    }

    @Test fun acquireTabWithFallbackClosesPopupFirstThenDevToolsWhenAllSlotsAreProtected() = runBlocking {
        val owner = SurfaceOwner("Wedged", "tab-2", SurfaceRole.Tab)
        val expected = WebViewLease(owner, slot = 1, generation = 4L)

        // Case 1: Popup release alone frees a slot -> DevTools stays open.
        val orderPopupOnly = mutableListOf<String>()
        var popupOpen = true
        var devToolsOpen = true
        val fromPopup = acquireTabWithFallback(
            acquire = {
                orderPopupOnly += "acquire"
                if (!popupOpen) expected else null
            },
            hasPopup = { popupOpen },
            closePopup = {
                orderPopupOnly += "closePopup"
                popupOpen = false
            },
            hasDevTools = { devToolsOpen },
            closeDevTools = {
                orderPopupOnly += "closeDevTools"
                devToolsOpen = false
            },
            onExhausted = { fail("Should not report exhaustion when popup release frees a slot: $it") },
        )
        assertEquals(expected, fromPopup)
        assertEquals(listOf("acquire", "closePopup", "acquire"), orderPopupOnly)
        assertTrue("DevTools must remain untouched when closing Popup already freed a slot", devToolsOpen)

        // Case 2: Popup release still yields null -> closes DevTools next and succeeds.
        val orderBoth = mutableListOf<String>()
        popupOpen = true
        devToolsOpen = true
        val fromDevTools = acquireTabWithFallback(
            acquire = {
                orderBoth += "acquire"
                if (!popupOpen && !devToolsOpen) expected else null
            },
            hasPopup = { popupOpen },
            closePopup = {
                orderBoth += "closePopup"
                popupOpen = false
            },
            hasDevTools = { devToolsOpen },
            closeDevTools = {
                orderBoth += "closeDevTools"
                devToolsOpen = false
            },
            onExhausted = { fail("Should not report exhaustion when DevTools release frees a slot: $it") },
        )
        assertEquals(expected, fromDevTools)
        assertEquals(
            listOf("acquire", "closePopup", "acquire", "closeDevTools", "acquire"),
            orderBoth,
        )
    }

    @Test fun acquireTabWithFallbackReportsExplicitUserFeedbackWhenSlotsRemainExhausted() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val owner = SurfaceOwner("Wedged", "tab-4", SurfaceRole.Tab)
            val popupLease = MutableStateFlow<WebViewLease?>(
                WebViewLease(SurfaceOwner("Wedged", "ext", SurfaceRole.ExtensionPopup), 1, 1L),
            )
            val devToolsLease = MutableStateFlow<WebViewLease?>(
                WebViewLease(SurfaceOwner("Wedged", "tab-1", SurfaceRole.DevTools), 2, 1L),
            )
            val actions = mutableListOf<String>()
            val host = FakeWebViewHost {
                actions += "acquire"
                null
            }
            val extensions = FakeExtensionHost(popupLease) {
                actions += "closePopup"
                popupLease.value = null
            }
            val devTools = FakeDevToolsService(devToolsLease) {
                actions += "closeDevTools"
                devToolsLease.value = null
            }
            val vm = emptyViewModel()
            val session = BrowserSession(
                services = PlatformServices(
                    core = FakeCoreService(vm),
                    webViewHost = host,
                    extensions = extensions,
                    devTools = devTools,
                ),
                profile = "Wedged",
                motion = BrowserMotionController(),
                scope = scope,
                modelState = mutableStateOf(vm),
            )
            session.panel = Panel.Popup
            session.popupTarget = WebViewLease(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab), 0, 1L)

            val acquired = session.acquireTabSurface(host, owner)
            assertNull(acquired)
            assertNull(session.panel)
            assertNull(session.popupTarget)
            assertEquals(
                listOf("acquire", "closePopup", "acquire", "closeDevTools", "acquire"),
                actions,
            )
            assertEquals(SURFACE_EXHAUSTED_MESSAGE, session.error)
        } finally {
            scope.cancel()
        }
    }

    @Test fun ruffleAndExtensionIdHelpersEnforceHttpsNonVirtualHostsAndValidIds() {
        val validId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        assertTrue(isValidExtensionPackageId(validId))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaa"))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1"))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaA"))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaq"))

        val ruffle = listOf(
            InstalledExtensionInfo(
                extensionId = validId,
                name = "Ruffle Flash Emulator",
                version = "0.2.0",
                description = "",
                enabled = true,
                unpackedDir = "/tmp/ruffle",
                hasBackground = false,
                targetProfile = "AndroidIsolated",
            ),
        )
        fun tab(url: String, local: Boolean = false) = TabNode(
            id = "t1",
            spaceId = "s1",
            orderKey = "a",
            title = "Page",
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
            isLocalProject = local,
            lastActiveUnixMs = 1L,
            depth = 0,
        )

        assertTrue(isEligibleForRuffle(tab("https://example.com/archive.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("http://example.com/archive.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://example.com/archive.html", local = true), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://1234abcd.local.androidplatform.net/index.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://1234abcd.local.wedged.invalid/index.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://$validId.ext.wedged.local/popup.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://devtools.wedged.local/inspector.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://background.wedged.local/"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://example.com/archive.html"), ruffle.map { it.copy(enabled = false) }))
    }

    @Test fun externalHtmlIntentFilterAndRevokedProjectGrantCleanup() {
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", "text/html"))
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", "text/html; charset=utf-8"))
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", null))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "file", "text/html"))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "https", "text/html"))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", "image/png"))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_MAIN, "content", "text/html"))

        val project = LocalProjectInfo(
            id = "proj-1",
            folderPath = "opaque",
            folderHash = "abcd1234",
            virtualHost = "abcd1234.local.androidplatform.net",
            entryUrl = "https://abcd1234.local.androidplatform.net/demos/main%20page.html",
            displayName = "Demo",
        )
        assertEquals("demos/main page.html", project.entryRelativePathOrDefault())

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val leaseA = WebViewLease(SurfaceOwner("Wedged", "tab-a", SurfaceRole.Tab), 0, 1L)
            val leaseB = WebViewLease(SurfaceOwner("Wedged", "tab-b", SurfaceRole.Tab), 1, 1L)
            val localProjects = FakeLocalProjectService()
            val vm = emptyViewModel()
            val session = BrowserSession(
                services = PlatformServices(core = FakeCoreService(vm), localProjects = localProjects),
                profile = "Wedged",
                motion = BrowserMotionController(),
                scope = scope,
                modelState = mutableStateOf(vm),
            )
            var externalClosed = 0
            var grantAClosed = 0
            var grantBClosed = 0
            session.replaceExternalGrant(leaseA, AutoCloseable { externalClosed++ })
            // Upgrading to a parent-folder grant closes the single-file external HTML registration.
            session.replaceParentGrant(leaseA, AutoCloseable { grantAClosed++ }, projectId = "proj-1")
            assertEquals(1, externalClosed)
            assertEquals(0, grantAClosed)

            session.replaceParentGrant(leaseB, AutoCloseable { grantBClosed++ }, projectId = "proj-2")
            session.parentDismissed = leaseA to "index.html"

            val affected = session.clearRevokedGrants(setOf("proj-1"))
            assertEquals(setOf(leaseA), affected)
            assertEquals(1, grantAClosed)
            assertEquals(0, grantBClosed)
            assertNull(session.parentDismissed)

            session.releaseAllGrants(leaseB)
            assertEquals(1, grantBClosed)
        } finally {
            scope.cancel()
        }
    }
}

private fun emptyViewModel() = BrowserViewModel(
    activeSpaceId = "space-1",
    activeTabId = "tab-1",
    spaces = emptyList(),
    adblock = AdblockSummary(enabled = true, totalBlockedCount = 0L, ruleCount = 0, currentSiteAllowlisted = false),
    extensions = emptyList(),
    pwaApps = emptyList(),
    localProjects = emptyList(),
    syncPendingOpCount = 0L,
    deviceNodeId = "node-1",
)

private class FakeCoreService(initial: BrowserViewModel) : CoreService {
    override val viewModel: StateFlow<BrowserViewModel> = MutableStateFlow(initial)
    override suspend fun coreVersion() = "test"
    override suspend fun getViewModel() = viewModel.value
    override suspend fun createSpace(name: String, iconGlyph: String, accentHex: String) = viewModel.value
    override suspend fun switchSpace(spaceId: String) = viewModel.value
    override suspend fun deleteSpace(spaceId: String) = viewModel.value
    override suspend fun openTab(url: String, spaceId: String?, parentTabId: String?, activate: Boolean, pinned: Boolean): TabNode =
        error("unused")
    override suspend fun activateTab(tabId: String) = viewModel.value
    override suspend fun closeTab(tabId: String) = viewModel.value
    override suspend fun togglePinTab(tabId: String) = viewModel.value
    override suspend fun moveTab(tabId: String, targetSpaceId: String, newParentTabId: String?, targetIndex: Int) = viewModel.value
    override suspend fun updateTabNavigation(
        tabId: String, url: String, title: String, faviconUrl: String?,
        isLoading: Boolean, canGoBack: Boolean, canGoForward: Boolean, isAudible: Boolean,
    ) = viewModel.value
    override suspend fun evaluateMemoryPolicyTick(nowUnixMs: Long) = emptyList<MemoryRecommendation>()
    override suspend fun setTabMemoryTier(tabId: String, tier: TabMemoryTier) = viewModel.value
    override suspend fun saveTabHistorySnapshot(tabId: String, snapshot: NavigationHistorySnapshot) = Unit
    override suspend fun getTabHistorySnapshot(tabId: String): NavigationHistorySnapshot? = null
    override suspend fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray) = Unit
    override suspend fun getTabNativeState(tabId: String, kind: String): ByteArray? = null
    override suspend fun deleteTabNativeState(tabId: String, kind: String) = Unit
    override suspend fun queryOmniBar(query: String, limit: Int) = emptyList<OmniBarSuggestion>()
    override suspend fun getSettings() = emptyList<SettingDescriptor>()
    override suspend fun getTabContextMenu(tabId: String) = emptyList<ContextMenuItem>()
    override suspend fun updateSetting(key: String, value: String) = viewModel.value
    override fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String) = AdblockCheckResult(false)
    override suspend fun getCosmeticFilters(pageUrl: String) = CosmeticFilterResult(emptyList(), "")
    override suspend fun recordBlockedRequest(tabId: String, pageUrl: String) = viewModel.value
    override suspend fun toggleSiteAllowlist(host: String) = viewModel.value
    override suspend fun setAdblockEnabled(enabled: Boolean) = viewModel.value
    override suspend fun importCustomFilterList(name: String, rawRules: String) = viewModel.value
    override suspend fun setExtensionEnabled(extensionId: String, enabled: Boolean) = viewModel.value
    override suspend fun removeExtension(extensionId: String) = viewModel.value
    override suspend fun listPwaApps() = emptyList<PwaAppInfo>()
    override suspend fun getSyncStatus() = SyncStatus("node-1", 0L, "0")
    override suspend fun installExtensionPackage(sourcePath: String, extensionsRootDir: String): InstalledExtensionInfo = error("unused")
    override suspend fun registerLocalProject(folderIdentity: String, displayName: String, entryRelativePath: String): LocalProjectInfo = error("unused")
    override suspend fun parsePwaManifest(manifestJson: String, pageUrl: String): PwaManifestCandidate = error("unused")
    override suspend fun preparePwaInstall(candidate: PwaManifestCandidate, iconsRootDir: String): PwaAppInfo = error("unused")
}

private class FakeWebViewHost(private val onAcquire: suspend (SurfaceOwner) -> WebViewLease?) : WebViewHost {
    override suspend fun acquire(owner: SurfaceOwner) = onAcquire(owner)
    override fun restoreTab(lease: WebViewLease) = Unit
    override suspend fun manifestLink(lease: WebViewLease, pageUrl: String): String? = null
    override val leases: StateFlow<List<WebViewLease>> = MutableStateFlow(emptyList())
    override suspend fun release(lease: WebViewLease) = Unit
    override fun currentLease(slot: Int): WebViewLease? = null
    override val missingFeatures: StateFlow<Set<String>> = MutableStateFlow(emptySet())
    @Composable override fun Viewport(lease: WebViewLease, modifier: Modifier, onScroll: (ScrollDelta) -> Unit) = Unit
    override fun load(lease: WebViewLease, url: String) = Unit
    override fun navigate(lease: WebViewLease, action: Navigation) = Unit
    override fun preview(owner: SurfaceOwner): Bitmap? = null
    override fun registerGet(lease: WebViewLease, origin: Uri, handler: GetHandler) = AutoCloseable {}
    override fun registerNavigation(lease: WebViewLease, override: (String) -> Boolean) = AutoCloseable {}
    override fun registerScript(lease: WebViewLease, script: DocumentScript) = AutoCloseable {}
    override fun registerBridge(
        lease: WebViewLease, world: String, name: String, originRules: Set<String>,
        receive: (ScriptMessage, reply: (String) -> Unit) -> Unit,
    ) = AutoCloseable {}
    override suspend fun checkpoint(deadlineUptimeMs: Long) = Unit
}

private class FakeExtensionHost(
    override val popup: StateFlow<WebViewLease?>,
    private val onClosePopup: suspend () -> Unit,
) : ExtensionHost {
    override fun packagePickerIntent(): Intent = error("unused")
    override suspend fun importPackage(document: Uri): InstalledExtensionInfo = error("unused")
    override suspend fun attach(tab: WebViewLease) = Unit
    override suspend fun detach(tab: WebViewLease) = Unit
    override suspend fun setRuffleEnabled(tab: WebViewLease, enabled: Boolean) = Unit
    override suspend fun openPopup(extensionId: String, tab: WebViewLease) = Unit
    override suspend fun closePopup() = onClosePopup()
    override suspend fun setEnabled(extensionId: String, enabled: Boolean) = Unit
    override suspend fun remove(extensionId: String) = Unit
}

private class FakeDevToolsService(
    override val frontend: StateFlow<WebViewLease?>,
    private val onClose: () -> Unit,
) : DevToolsService {
    override suspend fun open(target: WebViewLease) = Unit
    override fun close() = onClose()
}

private class FakeLocalProjectService : LocalProjectService {
    override val folderPrompt = MutableStateFlow<FolderPrompt?>(null)
    override val revokedProjectIds = MutableStateFlow<Set<String>>(emptySet())
    override suspend fun authorize(tree: Uri, entryRelativePath: String): LocalProjectInfo = error("unused")
    override suspend fun attach(projectId: String, lease: WebViewLease) = AutoCloseable {}
    override suspend fun openExternalHtml(file: Uri, lease: WebViewLease) = AutoCloseable {}
    override fun dismissPrompt(prompt: FolderPrompt) { folderPrompt.compareAndSet(prompt, null) }
    override suspend fun authorizeAndReload(prompt: FolderPrompt, tree: Uri) = AutoCloseable {}
    override suspend fun revoke(projectId: String) { revokedProjectIds.value += projectId }
}
