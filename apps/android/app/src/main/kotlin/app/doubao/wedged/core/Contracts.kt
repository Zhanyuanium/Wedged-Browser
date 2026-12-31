package app.doubao.wedged.core

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** One profile. Failures propagate to the caller and never publish a fabricated projection. */
interface CoreService {
    val viewModel: StateFlow<BrowserViewModel>
    suspend fun coreVersion(): String
    suspend fun getViewModel(): BrowserViewModel
    suspend fun createSpace(name: String, iconGlyph: String, accentHex: String): BrowserViewModel
    suspend fun switchSpace(spaceId: String): BrowserViewModel
    suspend fun deleteSpace(spaceId: String): BrowserViewModel
    suspend fun openTab(
        url: String,
        spaceId: String?,
        parentTabId: String?,
        activate: Boolean,
        pinned: Boolean,
    ): TabNode
    suspend fun activateTab(tabId: String): BrowserViewModel
    suspend fun closeTab(tabId: String): BrowserViewModel
    suspend fun togglePinTab(tabId: String): BrowserViewModel
    suspend fun moveTab(
        tabId: String,
        targetSpaceId: String,
        newParentTabId: String?,
        targetIndex: Int,
    ): BrowserViewModel
    suspend fun updateTabNavigation(
        tabId: String,
        url: String,
        title: String,
        faviconUrl: String?,
        isLoading: Boolean,
        canGoBack: Boolean,
        canGoForward: Boolean,
        isAudible: Boolean,
    ): BrowserViewModel
    suspend fun evaluateMemoryPolicyTick(nowUnixMs: Long): List<MemoryRecommendation>
    suspend fun setTabMemoryTier(tabId: String, tier: TabMemoryTier): BrowserViewModel
    suspend fun saveTabHistorySnapshot(tabId: String, snapshot: NavigationHistorySnapshot): Unit
    suspend fun getTabHistorySnapshot(tabId: String): NavigationHistorySnapshot?
    suspend fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray)
    suspend fun getTabNativeState(tabId: String, kind: String): ByteArray?
    suspend fun deleteTabNativeState(tabId: String, kind: String)
    suspend fun queryOmniBar(query: String, limit: Int): List<OmniBarSuggestion>
    suspend fun getSettings(): List<SettingDescriptor>
    suspend fun getTabContextMenu(tabId: String): List<ContextMenuItem>
    suspend fun updateSetting(key: String, value: String): BrowserViewModel
    @WorkerThread
    fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String): AdblockCheckResult
    suspend fun getCosmeticFilters(pageUrl: String): CosmeticFilterResult
    suspend fun recordBlockedRequest(tabId: String, pageUrl: String): BrowserViewModel
    suspend fun toggleSiteAllowlist(host: String): BrowserViewModel
    suspend fun setAdblockEnabled(enabled: Boolean): BrowserViewModel
    suspend fun importCustomFilterList(name: String, rawRules: String): BrowserViewModel
    suspend fun setExtensionEnabled(extensionId: String, enabled: Boolean): BrowserViewModel
    suspend fun removeExtension(extensionId: String): BrowserViewModel
    suspend fun listPwaApps(): List<PwaAppInfo>
    suspend fun getSyncStatus(): SyncStatus

    // Android adaptations only. Never route these calls to Windows-only Rust exports.
    suspend fun unpackExtensionArchive(sourcePath: String, extensionsRootDir: String): InstalledExtensionInfo
    suspend fun registerLocalProject(
        folderIdentity: String,
        displayName: String,
        entryRelativePath: String,
    ): LocalProjectInfo
    suspend fun parsePwaManifest(manifestJson: String, pageUrl: String): PwaManifestCandidate
    suspend fun preparePwaInstall(candidate: PwaManifestCandidate, iconsRootDir: String): PwaAppInfo
}

data class MemoryRecommendation(val tabId: String, val tier: TabMemoryTier)

enum class SurfaceRole { Tab, Pwa, ExtensionBackground, ExtensionPopup, DevTools }

data class SurfaceOwner(val profile: String, val id: String, val role: SurfaceRole)

/** Generations increase on every acquisition, even for a reacquired owner in the same slot. */
data class WebViewLease(val owner: SurfaceOwner, val slot: Int, val generation: Long) {
    init {
        require(slot in 0 until WebViewHost.MAX_SLOTS)
        require(generation > 0)
    }

    fun matches(current: WebViewLease?): Boolean = this == current
}

enum class Navigation { Back, Forward, Reload, Stop }

data class ScrollDelta(val consumedY: Float, val scrollY: Int, val maxScrollY: Int)

data class HistoryItem(
    val offset: Int,
    val title: String,
    val url: String,
    val isCurrent: Boolean,
)

fun interface GetHandler {
    /** Worker thread, GET only. Reject virtual-host misses locally. */
    @WorkerThread
    fun handle(request: WebResourceRequest): WebResourceResponse?
}

data class DocumentScript(
    val originRules: Set<String>,
    val source: String,
    val isolatedWorld: String?, // null only for explicit main-world scripts without a bridge
    val mainFrameOnly: Boolean,
)

data class ScriptMessage(
    val origin: Uri,
    val mainFrame: Boolean,
    val body: String,
    val senderKey: Any? = null,
)

/**
 * One process-wide factory. Reserve before construction, count detached and auxiliary views,
 * and finish teardown before reuse. Never reuse across profiles. Protect active/audible tabs.
 * Revalidate the complete lease at callback delivery. Revoke registrations on invalidation.
 */
interface WebViewHost {
    companion object {
        const val MAX_SLOTS = 3
        const val MAX_STATE_BYTES = 512 * 1024
        const val BACKGROUND_BUDGET_MS = 500L
    }

    /** Null means deferred because all slots are protected. */
    suspend fun acquire(owner: SurfaceOwner): WebViewLease?
    /** Begin tab restoration only after all scoped request and document handlers are attached. */
    @MainThread fun restoreTab(lease: WebViewLease)
    suspend fun manifestLink(lease: WebViewLease, pageUrl: String): String?
    val leases: StateFlow<List<WebViewLease>>
    suspend fun release(lease: WebViewLease)
    fun currentLease(slot: Int): WebViewLease?
    fun isCurrent(lease: WebViewLease): Boolean = lease.matches(currentLease(lease.slot))
    @MainThread fun touch(lease: WebViewLease) = Unit
    val missingFeatures: StateFlow<Set<String>>

    @Composable
    fun Viewport(lease: WebViewLease?, modifier: Modifier, onScroll: (ScrollDelta) -> Unit)
    @MainThread fun load(lease: WebViewLease, url: String)
    @MainThread fun navigate(lease: WebViewLease, action: Navigation)
    @MainThread fun backForwardHistory(lease: WebViewLease): List<HistoryItem> = emptyList()
    @MainThread fun goBackOrForward(lease: WebViewLease, steps: Int) {
        when (steps) {
            -1 -> navigate(lease, Navigation.Back)
            1 -> navigate(lease, Navigation.Forward)
        }
    }
    @MainThread fun findInPage(
        lease: WebViewLease,
        query: String,
        onResult: (activeMatchOrdinal: Int, numberOfMatches: Int) -> Unit = { _, _ -> },
    ) = Unit
    @MainThread fun findNextInPage(lease: WebViewLease, forward: Boolean) = Unit
    @MainThread fun clearFindInPage(lease: WebViewLease) = Unit
    @MainThread fun updateBottomClearance(lease: WebViewLease, clearanceCssPx: Int) = Unit
    @MainThread fun updateViewportClearance(
        lease: WebViewLease, topCssPx: Int, bottomCssPx: Int, leftCssPx: Int = 0, rightCssPx: Int = 0,
    ) = updateBottomClearance(lease, bottomCssPx)
    @MainThread fun preview(owner: SurfaceOwner): Bitmap?
    /** Opaque document background (ARGB), or null while loading or transparent. */
    @MainThread fun observePageBackground(lease: WebViewLease, onChange: (Int?) -> Unit): AutoCloseable? = null
    @MainThread fun registerGet(lease: WebViewLease, origin: Uri, handler: GetHandler): AutoCloseable
    @MainThread fun registerNavigation(lease: WebViewLease, override: (String) -> Boolean): AutoCloseable
    @MainThread fun registerScript(lease: WebViewLease, script: DocumentScript): AutoCloseable
    @MainThread fun registerBridge(
        lease: WebViewLease,
        world: String,
        name: String,
        originRules: Set<String>,
        receive: (ScriptMessage, reply: (String) -> Unit) -> Unit,
    ): AutoCloseable
    suspend fun checkpoint(deadlineUptimeMs: Long)
}

enum class AddressAnchor { WideDocked, WideFocused, NarrowCapsule, NarrowFocused }
enum class MotionTrack { Tabs, Spaces }
enum class InputSource { Touch, Mouse, Trackpad, Wheel }

data class FlightState(
    val track: MotionTrack,
    val previousId: String?,
    val currentId: String,
    val nextId: String?,
    val progress: Float,
    val flightTarget: Int,
    val generation: Long,
) {
    init {
        require(progress.isFinite())
        require(flightTarget in -1..1)
        require(flightTarget != -1 || previousId != null)
        require(flightTarget != 1 || nextId != null)
    }

    /** On a same-direction repeat, rebind locally to targetId before applying new input. */
    val targetId: String get() = when (flightTarget) {
        -1 -> checkNotNull(previousId)
        1 -> checkNotNull(nextId)
        else -> currentId
    }

    fun offsetOnGrab(direction: Int): Float =
        if (direction == flightTarget) progress - flightTarget else progress
}

/** Same-frame callbacks only. Invalidate old generations on grab and enqueue one final ID off-frame. */
@MainThread
interface MotionController {
    val flight: StateFlow<FlightState?>
    val anchor: StateFlow<AddressAnchor>
    /** True while an overlay can be dismissed or the active page can navigate back. */
    val canHandleBack: StateFlow<Boolean>
    fun begin(track: MotionTrack, source: InputSource, direction: Int, stridePx: Float)
    fun drag(deltaPx: Float)
    /** Release, cancellation and capture loss use the same solver. */
    fun settle(velocityPxPerSecond: Float)
    fun onScroll(delta: ScrollDelta)
    fun onBackProgress(progress: Float)
    fun onBackCancelled()
    fun onBackInvoked()
}

interface ExtensionHost {
    val popup: StateFlow<WebViewLease?>
    val supportsPackageImport: Boolean get() = true
    val supportsRemotePackageInstall: Boolean get() = false
    fun packagePickerIntent(): Intent
    suspend fun importPackage(document: Uri): InstalledExtensionInfo
    suspend fun installRemotePackage(packageId: String): InstalledExtensionInfo {
        throw UnsupportedOperationException("Remote extension installation is unavailable in this build")
    }
    suspend fun attach(tab: WebViewLease)
    suspend fun detach(tab: WebViewLease)
    suspend fun setRuffleEnabled(tab: WebViewLease, enabled: Boolean)
    suspend fun openPopup(extensionId: String, tab: WebViewLease)
    suspend fun closePopup()
    suspend fun setEnabled(extensionId: String, enabled: Boolean)
    suspend fun remove(extensionId: String)
}

interface DevToolsService {
    val frontend: StateFlow<WebViewLease?>
    suspend fun open(target: WebViewLease)
    /** Disable debugging immediately on collapse, background, failure or closure. */
    @MainThread fun close()
}

data class FolderPrompt(val lease: WebViewLease, val entry: String, val initial: Uri)

interface LocalProjectService {
    val folderPrompt: StateFlow<FolderPrompt?>
    val revokedProjectIds: StateFlow<Set<String>>
    suspend fun authorize(tree: Uri, entryRelativePath: String): LocalProjectInfo
    suspend fun attach(projectId: String, lease: WebViewLease): AutoCloseable
    fun dismissPrompt(prompt: FolderPrompt)
    suspend fun authorizeAndReload(prompt: FolderPrompt, tree: Uri): AutoCloseable
    suspend fun revoke(projectId: String)
}

enum class PinState { Unpinned, Requested, Confirmed }

interface PwaService {
    suspend fun discover(pageUrl: String, manifestUrl: String): PwaManifestCandidate?
    suspend fun install(candidate: PwaManifestCandidate): PwaAppInfo
    suspend fun requestPin(pwaId: String): PinState
    suspend fun pinState(pwaId: String): PinState
    suspend fun launch(pwaId: String)
    fun inScope(app: PwaAppInfo, url: String): Boolean
}

enum class DownloadState { Queued, Running, Paused, Succeeded, Failed, Cancelled }

data class DownloadRecord(
    val id: String,
    val fileName: String,
    val url: String,
    val mimeType: String?,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val state: DownloadState,
    val localUri: String? = null,
    val failureReason: String? = null,
    val createdAtMillis: Long = 0L,
)

interface DownloadService {
    val downloads: StateFlow<List<DownloadRecord>>
    val notifications: SharedFlow<String>
    fun enqueueHttpDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        referer: String? = null,
    )
    suspend fun saveInlineDownload(
        suggestedName: String?,
        mimeType: String?,
        base64Payload: String,
        sourceUrl: String = "",
    ): DownloadRecord
    fun openDownload(id: String): Boolean
    fun removeDownload(id: String)
    fun refresh()
}

/** Absent owners are explicitly unavailable during staged integration. */
data class PlatformServices(
    val core: CoreService,
    val webViewHost: WebViewHost? = null,
    val motion: MotionController? = null,
    val extensions: ExtensionHost? = null,
    val devTools: DevToolsService? = null,
    val localProjects: LocalProjectService? = null,
    val pwa: PwaService? = null,
    val downloads: DownloadService? = null,
)
