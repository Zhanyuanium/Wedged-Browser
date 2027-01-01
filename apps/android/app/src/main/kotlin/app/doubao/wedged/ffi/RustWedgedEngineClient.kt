package app.doubao.wedged.ffi

/** Keep the generated API (including Windows and Safari exports) behind the Android boundary. */
internal class RustWedgedEngineClient private constructor(private val engine: WedgedEngine) : WedgedEngineClient {
    companion object : WedgedEngineClient.Factory {
        override fun open(dbPath: String, deviceNodeId: String?) =
            RustWedgedEngineClient(WedgedEngine.open(dbPath, deviceNodeId))
    }

    override fun close() {
        try {
            check(engine.closeWithTimeoutMs(500uL)) { "Profile shutdown timed out" }
        } finally {
            engine.close()
        }
    }

    override fun setLocale(tag: String): String =
        engine.setLocale(tag)
    override fun getUiStrings(): ByteArray =
        engine.getUiStrings()
    override fun getChromeMenus(context: ByteArray): ByteArray =
        engine.getChromeMenus(context)
    override fun resolveSiteFavicon(url: String, urls: ByteArray, root: String): ByteArray =
        engine.resolveSiteFavicon(url, urls, root)
    override fun getCachedFavicon(url: String, root: String): ByteArray =
        engine.getCachedFavicon(url, root)
    override fun cacheFaviconBytes(url: String, image: ByteArray, source: String?, root: String): ByteArray =
        engine.cacheFaviconBytes(url, image, source, root)
    override fun coreVersion() = wedgedCoreVersion()
    override fun getViewModel() = engine.getViewModel()
    override fun createSpace(name: String, iconGlyph: String, accentHex: String) =
        engine.createSpace(name, iconGlyph, accentHex)
    override fun switchSpace(spaceId: String) = engine.switchSpace(spaceId)
    override fun deleteSpace(spaceId: String) = engine.deleteSpace(spaceId)
    override fun openTab(
        url: String,
        spaceId: String?,
        parentTabId: String?,
        activate: Boolean,
        pinned: Boolean,
    ) =
        engine.openTab(url, spaceId, parentTabId, activate, pinned)
    override fun activateTab(tabId: String) = engine.activateTab(tabId)
    override fun closeTab(tabId: String) = engine.closeTab(tabId)
    override fun togglePinTab(tabId: String) = engine.togglePinTab(tabId)
    override fun moveTab(tabId: String, targetSpaceId: String, newParentTabId: String?, targetIndex: Int) =
        engine.moveTab(tabId, targetSpaceId, newParentTabId, targetIndex)
    override fun updateTabNavigation(
        tabId: String,
        url: String,
        title: String,
        faviconUrl: String?,
        isLoading: Boolean,
        canGoBack: Boolean,
        canGoForward: Boolean,
        isAudible: Boolean,
    ) =
        engine.updateTabNavigation(tabId, url, title, faviconUrl, isLoading, canGoBack, canGoForward, isAudible)
    override fun evaluateMemoryPolicyTick(nowUnixMs: Long) = engine.evaluateMemoryPolicyTick(nowUnixMs)
    override fun setTabMemoryTier(tabId: String, tier: Int) = engine.setTabMemoryTier(tabId, tier)
    override fun saveTabHistorySnapshot(tabId: String, snapshot: ByteArray) =
        engine.saveTabHistorySnapshot(tabId, snapshot)
    override fun getTabHistorySnapshot(tabId: String) = engine.getTabHistorySnapshot(tabId)
    override fun queryOmniBar(query: String, limit: Int) = engine.queryOmniBar(query, limit)
    override fun getSettings() = engine.getSettings()
    override fun getTabContextMenu(tabId: String) = engine.getTabContextMenu(tabId)
    override fun updateSetting(key: String, value: String) = engine.updateSetting(key, value)
    override fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String) =
        engine.checkAdblockUrl(requestUrl, sourceUrl, resourceType)
    override fun getCosmeticFilters(pageUrl: String) = engine.getCosmeticFilters(pageUrl)
    override fun recordBlockedRequest(tabId: String, pageUrl: String) =
        engine.recordBlockedRequest(tabId, pageUrl)
    override fun toggleSiteAllowlist(host: String) = engine.toggleSiteAllowlist(host)
    override fun setAdblockEnabled(enabled: Boolean) = engine.setAdblockEnabled(enabled)
    override fun setExtensionEnabled(extensionId: String, enabled: Boolean) =
        engine.setExtensionEnabled(extensionId, enabled)
    override fun removeExtension(extensionId: String) = engine.removeExtension(extensionId)
    override fun listPwaApps() = engine.listPwaApps()
    override fun getSyncStatusJson() = engine.getSyncStatusJson()
    override fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray) =
        engine.saveTabNativeState(tabId, kind, payload)
    override fun getTabNativeState(tabId: String, kind: String) = engine.getTabNativeState(tabId, kind)
    override fun deleteTabNativeState(tabId: String, kind: String) = engine.deleteTabNativeState(tabId, kind)
    override fun importCustomFilterList(name: String, rawRules: String) =
        engine.importCustomFilterList(name, rawRules)
    override fun parsePwaManifest(manifestJson: String, pageUrl: String) =
        engine.parsePwaManifest(manifestJson, pageUrl)
    override fun unpackExtensionArchive(sourcePath: String, extensionsRootDir: String) =
        FlavorExtensionArchive.unpack(engine, sourcePath, extensionsRootDir)
    override fun registerLocalProject(folderIdentity: String, displayName: String, entryRelativePath: String) =
        engine.registerLocalProjectWithIdentity(folderIdentity, displayName, entryRelativePath, "android_saf")
    override fun preparePwaInstall(candidate: ByteArray, iconsRootDir: String) =
        engine.preparePwaInstallForPlatform(candidate, iconsRootDir, "android")
}
