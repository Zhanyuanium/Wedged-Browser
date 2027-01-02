package app.doubao.wedged.ffi

import android.os.Looper
import app.doubao.wedged.core.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Each profile serializes its synchronous engine calls and publication on the same IO lane. */
internal class EngineCoreService(
    private val client: WedgedEngineClient,
    initial: BrowserViewModel,
    private val isMainThread: () -> Boolean = { Looper.getMainLooper().isCurrentThread },
) : CoreService {
    companion object {
        /** Call after first draw with an app-private DB path. Loading and opening may block. */
        suspend fun open(
            factory: WedgedEngineClient.Factory,
            dbPath: String,
            deviceNodeId: String? = null,
        ): EngineCoreService {
            var opened: WedgedEngineClient? = null
            try {
                return withContext(Dispatchers.IO) {
                    val client = factory.open(dbPath, deviceNodeId)
                    opened = client
                    EngineCoreService(client, Wire.decode(client.getViewModel()))
                }
            } catch (error: Throwable) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { opened?.close() }.onFailure(error::addSuppressed)
                }
                throw error
            }
        }
    }

    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val queryId = AtomicLong()
    private val projection = MutableStateFlow(initial)
    override val viewModel = projection.asStateFlow()

    private suspend fun <T> onWorker(block: () -> T): T = withContext(worker) { block() }

    private suspend fun publish(operation: () -> ByteArray) = onWorker {
        Wire.decode<BrowserViewModel>(operation()).also { projection.value = it }
    }

    private suspend inline fun <reified T> record(crossinline operation: () -> ByteArray): T = onWorker {
        val result = Wire.decode<T>(operation())
        projection.value = Wire.decode(client.getViewModel())
        result
    }

    suspend fun close() = onWorker { client.close() }

    override suspend fun setLocale(tag: String) = onWorker {
        client.setLocale(tag)
        Ui.catalog = Wire.decode(client.getUiStrings())
        projection.value = Wire.decode(client.getViewModel())
    }

    override suspend fun chromeMenus(context: ChromeContext): ChromeMenus =
        onWorker { Wire.decode(client.getChromeMenus(Wire.encode(context))) }

    // Network work must never occupy the serial tab/gesture lane.
    internal fun iconStore(root: String) = SiteIcons(client, root)

    override suspend fun coreVersion(): String = onWorker { client.coreVersion() }

    override suspend fun getViewModel(): BrowserViewModel =
        publish { client.getViewModel() }

    override suspend fun createSpace(name: String, iconGlyph: String, accentHex: String): BrowserViewModel =
        publish { client.createSpace(name, iconGlyph, accentHex) }

    override suspend fun switchSpace(spaceId: String): BrowserViewModel =
        publish { client.switchSpace(spaceId) }

    override suspend fun deleteSpace(spaceId: String): BrowserViewModel =
        publish { client.deleteSpace(spaceId) }

    override suspend fun openTab(
        url: String,
        spaceId: String?,
        parentTabId: String?,
        activate: Boolean,
        pinned: Boolean,
    ): TabNode =
        record { client.openTab(url, spaceId, parentTabId, activate, pinned) }

    override suspend fun activateTab(tabId: String): BrowserViewModel =
        publish { client.activateTab(tabId) }

    override suspend fun closeTab(tabId: String): BrowserViewModel =
        publish { client.closeTab(tabId) }

    override suspend fun togglePinTab(tabId: String): BrowserViewModel =
        publish { client.togglePinTab(tabId) }

    override suspend fun moveTab(
        tabId: String,
        targetSpaceId: String,
        newParentTabId: String?,
        targetIndex: Int,
    ): BrowserViewModel =
        publish { client.moveTab(tabId, targetSpaceId, newParentTabId, targetIndex) }

    override suspend fun updateTabNavigation(
        tabId: String,
        url: String,
        title: String,
        faviconUrl: String?,
        isLoading: Boolean,
        canGoBack: Boolean,
        canGoForward: Boolean,
        isAudible: Boolean,
    ): BrowserViewModel =
        publish { client.updateTabNavigation(
            tabId, url, title, faviconUrl, isLoading, canGoBack, canGoForward, isAudible,
        ) }

    override suspend fun evaluateMemoryPolicyTick(nowUnixMs: Long): List<MemoryRecommendation> =
        onWorker { Wire.recommendations(client.evaluateMemoryPolicyTick(nowUnixMs)) }

    override suspend fun setTabMemoryTier(tabId: String, tier: TabMemoryTier): BrowserViewModel =
        publish { client.setTabMemoryTier(tabId, tier.code) }

    override suspend fun saveTabHistorySnapshot(tabId: String, snapshot: NavigationHistorySnapshot): Unit =
        onWorker { client.saveTabHistorySnapshot(tabId, Wire.encode(snapshot)) }

    override suspend fun getTabHistorySnapshot(tabId: String): NavigationHistorySnapshot? =
        onWorker { Wire.decode(client.getTabHistorySnapshot(tabId)) }

    override suspend fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray) =
        onWorker { client.saveTabNativeState(tabId, kind, payload) }

    override suspend fun getTabNativeState(tabId: String, kind: String) =
        onWorker { client.getTabNativeState(tabId, kind) }

    override suspend fun deleteTabNativeState(tabId: String, kind: String) =
        onWorker { client.deleteTabNativeState(tabId, kind) }

    override suspend fun importCustomFilterList(name: String, rawRules: String) =
        publish { client.importCustomFilterList(name, rawRules) }

    override suspend fun parsePwaManifest(manifestJson: String, pageUrl: String): PwaManifestCandidate =
        onWorker { Wire.candidate(client.parsePwaManifest(manifestJson, pageUrl)) }

    override suspend fun queryOmniBar(query: String, limit: Int): List<OmniBarSuggestion> {
        val id = queryId.incrementAndGet()
        val results = onWorker { Wire.decode<List<OmniBarSuggestion>>(client.queryOmniBar(query, limit)) }
        if (id != queryId.get()) throw CancellationException("Superseded omni-bar query")
        return results
    }

    override suspend fun getSettings(): List<SettingDescriptor> =
        onWorker { Wire.decode(client.getSettings()) }

    override suspend fun getTabContextMenu(tabId: String): List<ContextMenuItem> =
        onWorker { Wire.decode(client.getTabContextMenu(tabId)) }

    override suspend fun updateSetting(key: String, value: String): BrowserViewModel =
        publish { client.updateSetting(key, value) }

    override fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String): AdblockCheckResult {
        check(!isMainThread()) { "Request filtering must run on a worker" }
        return Wire.decode(client.checkAdblockUrl(requestUrl, sourceUrl, resourceType))
    }

    override suspend fun getCosmeticFilters(pageUrl: String): CosmeticFilterResult =
        onWorker { Wire.decode(client.getCosmeticFilters(pageUrl)) }

    override suspend fun recordBlockedRequest(tabId: String, pageUrl: String): BrowserViewModel =
        publish { client.recordBlockedRequest(tabId, pageUrl) }

    override suspend fun toggleSiteAllowlist(host: String): BrowserViewModel =
        publish { client.toggleSiteAllowlist(host) }

    override suspend fun setAdblockEnabled(enabled: Boolean): BrowserViewModel =
        publish { client.setAdblockEnabled(enabled) }

    override suspend fun setExtensionEnabled(extensionId: String, enabled: Boolean): BrowserViewModel =
        publish { client.setExtensionEnabled(extensionId, enabled) }

    override suspend fun removeExtension(extensionId: String): BrowserViewModel =
        publish { client.removeExtension(extensionId) }

    override suspend fun listPwaApps(): List<PwaAppInfo> =
        onWorker { Wire.decode(client.listPwaApps()) }

    override suspend fun getSyncStatus(): SyncStatus =
        onWorker { Wire.json.decodeFromString(client.getSyncStatusJson()) }

    override suspend fun unpackExtensionArchive(
        sourcePath: String,
        extensionsRootDir: String,
    ): InstalledExtensionInfo =
        record { client.unpackExtensionArchive(sourcePath, extensionsRootDir) }

    override suspend fun registerLocalProject(
        folderIdentity: String,
        displayName: String,
        entryRelativePath: String,
    ): LocalProjectInfo =
        record { client.registerLocalProject(folderIdentity, displayName, entryRelativePath) }

    override suspend fun preparePwaInstall(candidate: PwaManifestCandidate, iconsRootDir: String): PwaAppInfo =
        withContext(Dispatchers.IO) {
            val info = Wire.decode<PwaAppInfo>(client.preparePwaInstall(Wire.encode(candidate), iconsRootDir))
            getViewModel()
            info
        }
}
