package app.doubao.wedged.ffi

/** Synchronous profile boundary. Only the ffi package may depend on generated UniFFI code. */
interface WedgedEngineClient : AutoCloseable {
    fun interface Factory {
        fun open(dbPath: String, deviceNodeId: String?): WedgedEngineClient
    }

    fun setLocale(tag: String): String
    fun getUiStrings(): ByteArray
    fun getChromeMenus(context: ByteArray): ByteArray
    fun resolveSiteFavicon(url: String, urls: ByteArray, root: String): ByteArray
    fun getCachedFavicon(url: String, root: String): ByteArray
    fun cacheFaviconBytes(url: String, image: ByteArray, source: String?, root: String): ByteArray
    fun coreVersion(): String
    fun getViewModel(): ByteArray
    fun createSpace(name: String, iconGlyph: String, accentHex: String): ByteArray
    fun switchSpace(spaceId: String): ByteArray
    fun deleteSpace(spaceId: String): ByteArray
    fun openTab(
        url: String,
        spaceId: String?,
        parentTabId: String?,
        activate: Boolean,
        pinned: Boolean,
    ): ByteArray
    fun activateTab(tabId: String): ByteArray
    fun closeTab(tabId: String): ByteArray
    fun togglePinTab(tabId: String): ByteArray
    fun moveTab(tabId: String, targetSpaceId: String, newParentTabId: String?, targetIndex: Int): ByteArray
    fun updateTabNavigation(
        tabId: String,
        url: String,
        title: String,
        faviconUrl: String?,
        isLoading: Boolean,
        canGoBack: Boolean,
        canGoForward: Boolean,
        isAudible: Boolean,
    ): ByteArray
    fun evaluateMemoryPolicyTick(nowUnixMs: Long): ByteArray
    fun setTabMemoryTier(tabId: String, tier: Int): ByteArray
    fun saveTabHistorySnapshot(tabId: String, snapshot: ByteArray): Unit
    fun getTabHistorySnapshot(tabId: String): ByteArray
    fun queryOmniBar(query: String, limit: Int): ByteArray
    fun getSettings(): ByteArray
    fun getTabContextMenu(tabId: String): ByteArray
    fun updateSetting(key: String, value: String): ByteArray
    fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String): ByteArray
    fun getCosmeticFilters(pageUrl: String): ByteArray
    fun recordBlockedRequest(tabId: String, pageUrl: String): ByteArray
    fun toggleSiteAllowlist(host: String): ByteArray
    fun setAdblockEnabled(enabled: Boolean): ByteArray
    fun setExtensionEnabled(extensionId: String, enabled: Boolean): ByteArray
    fun removeExtension(extensionId: String): ByteArray
    fun listPwaApps(): ByteArray
    fun getSyncStatusJson(): String

    fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray)
    fun getTabNativeState(tabId: String, kind: String): ByteArray?
    fun deleteTabNativeState(tabId: String, kind: String)
    fun importCustomFilterList(name: String, rawRules: String): ByteArray
    fun parsePwaManifest(manifestJson: String, pageUrl: String): ByteArray

    // Keep platform selection inside the adapter.
    fun unpackExtensionArchive(sourcePath: String, extensionsRootDir: String): ByteArray
    fun registerLocalProject(folderIdentity: String, displayName: String, entryRelativePath: String): ByteArray
    fun preparePwaInstall(candidate: ByteArray, iconsRootDir: String): ByteArray
}
