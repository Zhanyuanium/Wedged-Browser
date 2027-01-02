package app.doubao.wedged.ffi

import app.doubao.wedged.core.*

/** Read-only bootstrap snapshot. Unsupported changes must never appear to have been persisted. */
internal class StubEngineClient(private val initial: BrowserViewModel = emptyView) : WedgedEngineClient {
    companion object {
        val emptyView = BrowserViewModel(
            activeSpaceId = "",
            activeTabId = null,
            spaces = emptyList(),
            adblock = AdblockSummary(false, 0, 0, false),
            extensions = emptyList(),
            pwaApps = emptyList(),
            localProjects = emptyList(),
            syncPendingOpCount = 0,
            deviceNodeId = "",
        )
    }

    private fun unavailable(): Nothing = throw UnsupportedOperationException("Rust engine unavailable")

    override fun close() = Unit
    override fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray): Unit = unavailable()
    override fun getTabNativeState(tabId: String, kind: String): ByteArray? = null
    override fun deleteTabNativeState(tabId: String, kind: String): Unit = unavailable()
    override fun importCustomFilterList(name: String, rawRules: String): ByteArray = unavailable()
    override fun parsePwaManifest(manifestJson: String, pageUrl: String): ByteArray = unavailable()
    override fun setLocale(tag: String): String = unavailable()
    override fun getUiStrings(): ByteArray = unavailable()
    override fun getChromeMenus(context: ByteArray): ByteArray = unavailable()
    override fun resolveSiteFavicon(url: String, urls: ByteArray, root: String): ByteArray = unavailable()
    override fun getCachedFavicon(url: String, root: String): ByteArray = unavailable()
    override fun cacheFaviconBytes(url: String, image: ByteArray, source: String?, root: String): ByteArray = unavailable()
    override fun coreVersion() = "stub"
    override fun getViewModel(): ByteArray = Wire.encode(initial)
    override fun createSpace(name: String, iconGlyph: String, accentHex: String): ByteArray = unavailable()
    override fun switchSpace(spaceId: String): ByteArray = unavailable()
    override fun deleteSpace(spaceId: String): ByteArray = unavailable()
    override fun openTab(
        url: String,
        spaceId: String?,
        parentTabId: String?,
        activate: Boolean,
        pinned: Boolean,
    ): ByteArray = unavailable()
    override fun activateTab(tabId: String): ByteArray = unavailable()
    override fun closeTab(tabId: String): ByteArray = unavailable()
    override fun togglePinTab(tabId: String): ByteArray = unavailable()
    override fun moveTab(
        tabId: String,
        targetSpaceId: String,
        newParentTabId: String?,
        targetIndex: Int,
    ): ByteArray = unavailable()
    override fun updateTabNavigation(
        tabId: String,
        url: String,
        title: String,
        faviconUrl: String?,
        isLoading: Boolean,
        canGoBack: Boolean,
        canGoForward: Boolean,
        isAudible: Boolean,
    ): ByteArray = unavailable()
    override fun evaluateMemoryPolicyTick(nowUnixMs: Long): ByteArray = "[]".encodeToByteArray()
    override fun setTabMemoryTier(tabId: String, tier: Int): ByteArray = unavailable()
    override fun saveTabHistorySnapshot(tabId: String, snapshot: ByteArray): Unit = unavailable()
    override fun getTabHistorySnapshot(tabId: String): ByteArray = "null".encodeToByteArray()
    override fun queryOmniBar(query: String, limit: Int): ByteArray = "[]".encodeToByteArray()
    override fun getSettings(): ByteArray = "[]".encodeToByteArray()
    override fun getTabContextMenu(tabId: String): ByteArray = "[]".encodeToByteArray()
    override fun updateSetting(key: String, value: String): ByteArray = unavailable()
    override fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String): ByteArray =
        Wire.encode(AdblockCheckResult(false, null, null))
    override fun getCosmeticFilters(pageUrl: String): ByteArray =
        Wire.encode(CosmeticFilterResult(emptyList(), ""))
    override fun recordBlockedRequest(tabId: String, pageUrl: String): ByteArray = unavailable()
    override fun toggleSiteAllowlist(host: String): ByteArray = unavailable()
    override fun setAdblockEnabled(enabled: Boolean): ByteArray = unavailable()
    override fun setExtensionEnabled(extensionId: String, enabled: Boolean): ByteArray = unavailable()
    override fun removeExtension(extensionId: String): ByteArray = unavailable()
    override fun listPwaApps(): ByteArray = Wire.encode(initial.pwaApps)
    override fun getSyncStatusJson(): String = unavailable()
    override fun unpackExtensionArchive(sourcePath: String, extensionsRootDir: String): ByteArray = unavailable()
    override fun registerLocalProject(
        folderIdentity: String,
        displayName: String,
        entryRelativePath: String,
    ): ByteArray = unavailable()
    override fun preparePwaInstall(candidate: ByteArray, iconsRootDir: String): ByteArray = unavailable()
}
