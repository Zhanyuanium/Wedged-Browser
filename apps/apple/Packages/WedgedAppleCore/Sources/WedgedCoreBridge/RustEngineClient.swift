import Foundation
import WedgedFFI

#if STORE_COMPLIANT && !DIRECT_DIST
    /// Store shells require this type at compile time to reject a mismatched package graph.
    public enum StoreCompliantBindings {}
#endif

// Only ProfileWorker constructs and owns this synchronous client.
final class RustEngineClient: WedgedEngineClient {
    private let engine: WedgedEngine
    let faviconWorker: FaviconWorker?
    private let decoder = JSONDecoder()

    init(configuration: ProfileConfiguration) throws {
        dispatchPrecondition(condition: .notOnQueue(.main))
        if configuration.dbPath != ":memory:" {
            let directory = URL(filePath: configuration.dbPath).deletingLastPathComponent()
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        }
        engine = try WedgedEngine.open(dbPath: configuration.dbPath, deviceNodeId: configuration.deviceNodeId)
        faviconWorker = configuration.dbPath == ":memory:" ? nil : FaviconWorker(
            engine: engine, directory: URL(filePath: configuration.dbPath)
                .deletingLastPathComponent().appending(path: "Favicons").path)
    }

    func setLocale(_ tag: String) throws -> UIStrings {
        _ = try engine.setLocale(locale: tag)
        return try decoder.decode(UIStrings.self, from: engine.getUiStrings())
    }

    func menus(_ context: ChromeContext) throws -> ChromeMenus {
        try decoder.decode(ChromeMenus.self, from: engine.getChromeMenus(contextJson: JSONEncoder().encode(context)))
    }

    func getSettings() throws -> [SettingDescriptor] {
        try decoder.decode([SettingDescriptor].self, from: engine.getSettings()).filter {
            $0.platforms?.contains(ApplePlatform.current.rawValue) ?? true
        }
    }

    func getTabContextMenu(tabId: String) throws -> [ContextMenuItem] {
        try decoder.decode([ContextMenuItem].self, from: engine.getTabContextMenu(tabId: tabId))
    }

    func getSyncStatusJson() throws -> String { try engine.getSyncStatusJson() }

    func execute(_ command: BrowserCommand) throws -> BrowserViewModel {
        let data: Data
        switch command {
        case .refresh: data = try engine.getViewModel()
        case .createSpace(let name, let icon, let color):
            data = try engine.createSpace(name: name, iconGlyph: icon, accentHex: color)
        case .switchSpace(let id): data = try engine.switchSpace(spaceId: id)
        case .deleteSpace(let id): data = try engine.deleteSpace(spaceId: id)
        case .openTab(let url, let space, let parent, let activate, let pinned):
            _ = try engine.openTab(url: url, spaceId: space, parentTabId: parent, activate: activate, pinned: pinned)
            data = try engine.getViewModel()
        case .activateTab(let id): data = try engine.activateTab(tabId: id)
        case .closeTab(let id): data = try engine.closeTab(tabId: id)
        case .togglePinTab(let id): data = try engine.togglePinTab(tabId: id)
        case .moveTab(let id, let space, let parent, let index):
            data = try engine.moveTab(tabId: id, targetSpaceId: space, newParentTabId: parent, targetIndex: index)
        case .setTabMemoryTier(let id, let tier):
            data = try engine.setTabMemoryTier(tabId: id, tier: tier.rawValue)
        case .updateSetting(let key, let value): data = try engine.updateSetting(key: key, value: value)
        case .setAdblockEnabled(let enabled): data = try engine.setAdblockEnabled(enabled: enabled)
        case .toggleSiteAllowlist(let host): data = try engine.toggleSiteAllowlist(host: host)
        case .setExtensionEnabled(let id, let enabled):
            data = try engine.setExtensionEnabled(extensionId: id, enabled: enabled)
        case .removeExtension(let id): data = try engine.removeExtension(extensionId: id)
        case .updatePwaShortcutPath(let id, let path):
            data = try engine.updatePwaShortcutPath(pwaId: id, shortcutPath: path)
        }
        return try decoder.decode(BrowserViewModel.self, from: data)
    }

    func updateTabNavigation(id: String, navigation nav: Navigation) throws -> BrowserViewModel {
        try decoder.decode(BrowserViewModel.self, from: engine.updateTabNavigation(
            tabId: id, url: nav.url, title: nav.title, faviconUrl: nav.faviconUrl, isLoading: nav.isLoading,
            canGoBack: nav.canGoBack, canGoForward: nav.canGoForward, isAudible: nav.isAudible))
    }

    func queryOmniBar(_ query: String, limit: Int32) throws -> [OmniBarSuggestion] {
        try decoder.decode([OmniBarSuggestion].self, from: engine.queryOmniBar(query: query, limit: limit))
    }

    func cosmeticFilters(pageURL: String) throws -> CosmeticFilterResult {
        try decoder.decode(CosmeticFilterResult.self, from: engine.getCosmeticFilters(pageUrl: pageURL))
    }

    func saveHistory(tabId: String, snapshot: NavigationHistorySnapshot) throws {
        try engine.saveTabHistorySnapshot(tabId: tabId, snapshot: JSONEncoder().encode(snapshot))
    }

    func history(tabId: String) throws -> NavigationHistorySnapshot? {
        try decoder.decode(NavigationHistorySnapshot?.self, from: engine.getTabHistorySnapshot(tabId: tabId))
    }

    #if DIRECT_DIST
        func installExtensionPackageForTarget(sourcePath: String, extensionsRootDir: String) throws -> InstalledExtensionInfo {
            try decoder.decode(InstalledExtensionInfo.self, from: engine.installExtensionPackageForTarget(
                sourcePath: sourcePath, extensionsRootDir: extensionsRootDir, targetProfile: "apple_wkext"))
        }
    #endif

    func registerLocalProjectWithIdentity(
        folderIdentity: String, displayName: String, entryRelativePath: String
    ) throws -> LocalProjectInfo {
        try decoder.decode(LocalProjectInfo.self, from: engine.registerLocalProjectWithIdentity(
            folderIdentity: folderIdentity, displayName: displayName,
            entryRelativePath: entryRelativePath, hostKind: "apple_loopback"))
    }

    func parsePwaManifest(manifestJson: String, pageUrl: String) throws -> WebAppManifest {
        try decoder.decode(WebAppManifest.self, from: engine.parsePwaManifest(manifestJson: manifestJson, pageUrl: pageUrl))
    }

    func preparePwaInstallForPlatform(
        candidate: WebAppManifest, iconsRootDir: String, platform: ApplePlatform
    ) throws -> PwaAppInfo {
        try decoder.decode(PwaAppInfo.self, from: engine.preparePwaInstallForPlatform(
            candidateJson: JSONEncoder().encode(candidate), iconsRootDir: iconsRootDir, platform: platform.rawValue))
    }

    func exportSafariContentBlockerBatches(maxRulesPerBatch: UInt32) throws -> SafariExport {
        try SafariExport.decode(engine.exportSafariContentBlockerBatches(maxRulesPerBatch: maxRulesPerBatch))
    }

    func importCustomFilterList(name: String, rawRules: String) throws -> BrowserViewModel {
        try decoder.decode(BrowserViewModel.self, from: engine.importCustomFilterList(name: name, rawRules: rawRules))
    }

    func saveTabNativeState(tabId: String, kind: TabNativeStateKind, payload: Data) throws {
        try engine.saveTabNativeState(tabId: tabId, kind: kind.rawValue, payload: payload)
    }

    func getTabNativeState(tabId: String, kind: TabNativeStateKind) throws -> Data? {
        try engine.getTabNativeState(tabId: tabId, kind: kind.rawValue)
    }

    func deleteTabNativeState(tabId: String, kind: TabNativeStateKind) throws {
        try engine.deleteTabNativeState(tabId: tabId, kind: kind.rawValue)
    }

    func evaluateMemoryPolicyTick(nowUnixMs: Int64) throws -> [MemoryRecommendation] {
        try decoder.decode([MemoryRecommendation].self, from: engine.evaluateMemoryPolicyTick(nowUnixMs: nowUnixMs))
    }

    func closeWithTimeoutMs(_ timeout: UInt64) -> Bool {
        engine.closeWithTimeoutMs(timeoutMs: timeout)
    }
}
