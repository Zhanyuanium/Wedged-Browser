import Foundation
import WedgedCoreBridge

/// A fixture-backed client for shell development. No persistence or generated ABI.
public final class MemoryEngineClient: WedgedEngineClient {
    public enum Failure: Error { case unknownID, unsupported }
    private var model: BrowserViewModel
    private let suggestions: [OmniBarSuggestion]
    private var histories: [String: NavigationHistorySnapshot] = [:]

    public init(model: BrowserViewModel? = nil, suggestions: [OmniBarSuggestion] = []) {
        self.model =
            model
            ?? BrowserViewModel(
                activeSpaceId: "", spaces: [],
                adblock: .init(enabled: true, totalBlockedCount: 0, ruleCount: 0, currentSiteAllowlisted: false),
                extensions: [], pwaApps: [], localProjects: [], syncPendingOpCount: 0, deviceNodeId: ""
            )
        self.suggestions = suggestions
    }

    public var faviconWorker: FaviconWorker? { nil }
    public func setLocale(_ tag: String) throws -> UIStrings { throw URLError(.unsupportedURL) }
    public func menus(_ context: ChromeContext) throws -> ChromeMenus { throw URLError(.unsupportedURL) }
    public func getSettings() -> [SettingDescriptor] { [] }
    public func getTabContextMenu(tabId: String) -> [ContextMenuItem] { [] }
    public func getSyncStatusJson() -> String { "{}" }

    public func execute(_ command: BrowserCommand) throws -> BrowserViewModel {
        switch command {
        case .refresh: return model
        case .activateTab(let id): return try update(id: id, navigation: nil)
        case .switchSpace(let id):
            guard let space = model.spaces.first(where: { $0.id == id }) else { throw Failure.unknownID }
            let tabs = space.pinnedTabs + space.treeTabs
            if let tab = tabs.first(where: \.isActive) ?? tabs.first {
                return try update(id: tab.id, navigation: nil)
            }
            return replace(spaces: model.spaces, space: id, active: nil)
        default: throw Failure.unsupported
        }
    }

    public func queryOmniBar(_ query: String, limit: Int32) -> [OmniBarSuggestion] {
        Array(
            suggestions.filter {
                query.isEmpty || $0.title.localizedCaseInsensitiveContains(query)
            }.prefix(max(0, Int(limit))))
    }

    public func cosmeticFilters(pageURL: String) -> CosmeticFilterResult {
        .init(hideSelectors: [], injectedScript: "")
    }

    public func saveHistory(tabId: String, snapshot: NavigationHistorySnapshot) {
        if snapshot.isRestorable { histories[tabId] = snapshot }
    }

    public func history(tabId: String) -> NavigationHistorySnapshot? { histories[tabId] }

    public func updateTabNavigation(id: String, navigation: Navigation) throws -> BrowserViewModel {
        try update(id: id, navigation: navigation)
    }

    private var native: [String: [TabNativeStateKind: Data]] = [:]
    public var manifest: WebAppManifest?
    public var safariExport: SafariExport?
    public private(set) var filterLists: [String: String] = [:]

    #if DIRECT_DIST
        public func installExtensionPackageForTarget(
            sourcePath: String, extensionsRootDir: String
        ) throws -> InstalledExtensionInfo {
            guard let fixture = model.extensions.first(where: { $0.targetProfile == "AppleWKExt" })
            else { throw Failure.unsupported }
            return fixture
        }
    #endif

    public func registerLocalProjectWithIdentity(
        folderIdentity: String, displayName: String, entryRelativePath: String
    ) throws -> LocalProjectInfo {
        guard let fixture = model.localProjects.first(where: { $0.displayName == displayName })
        else { throw Failure.unsupported }
        return fixture
    }

    public func parsePwaManifest(manifestJson: String, pageUrl: String) throws -> WebAppManifest {
        guard let manifest else { throw Failure.unsupported }
        return manifest
    }

    public func preparePwaInstallForPlatform(
        candidate: WebAppManifest, iconsRootDir: String, platform: ApplePlatform
    ) throws -> PwaAppInfo {
        guard let fixture = model.pwaApps.first(where: { $0.startUrl == candidate.startUrl })
        else { throw Failure.unsupported }
        return fixture
    }

    public func exportSafariContentBlockerBatches(maxRulesPerBatch: UInt32) throws -> SafariExport {
        guard let safariExport else { throw Failure.unsupported }
        return safariExport
    }

    public func importCustomFilterList(name: String, rawRules: String) -> BrowserViewModel {
        filterLists[name] = rawRules
        return model
    }

    public func saveTabNativeState(tabId: String, kind: TabNativeStateKind, payload: Data) {
        native[tabId, default: [:]][kind] = payload
    }

    public func getTabNativeState(tabId: String, kind: TabNativeStateKind) -> Data? { native[tabId]?[kind] }

    public func deleteTabNativeState(tabId: String, kind: TabNativeStateKind) { native[tabId]?[kind] = nil }

    public func evaluateMemoryPolicyTick(nowUnixMs: Int64) -> [MemoryRecommendation] { [] }

    public func closeWithTimeoutMs(_ timeout: UInt64) -> Bool { true }

    private func update(id: String, navigation: Navigation?) throws -> BrowserViewModel {
        var found: String?
        func edit(_ tab: TabNodeSnapshot) -> TabNodeSnapshot {
            if tab.id == id { found = tab.spaceId }
            let nav = tab.id == id ? navigation : nil
            return TabNodeSnapshot(
                id: tab.id, spaceId: tab.spaceId, parentTabId: tab.parentTabId, orderKey: tab.orderKey,
                title: nav?.title ?? tab.title, url: nav?.url ?? tab.url,
                faviconUrl: nav == nil ? tab.faviconUrl : nav?.faviconUrl,
                isPinned: tab.isPinned, isActive: navigation == nil ? tab.id == id : tab.isActive,
                isLoading: nav?.isLoading ?? tab.isLoading, canGoBack: nav?.canGoBack ?? tab.canGoBack,
                canGoForward: nav?.canGoForward ?? tab.canGoForward, isMuted: tab.isMuted,
                isAudible: nav?.isAudible ?? tab.isAudible, memoryTier: tab.memoryTier,
                blockedCount: tab.blockedCount, isLocalProject: tab.isLocalProject, localOrigin: tab.localOrigin,
                lastActiveUnixMs: tab.lastActiveUnixMs, depth: tab.depth
            )
        }
        let spaces = model.spaces.map {
            SpaceSnapshot(
                id: $0.id, name: $0.name, iconGlyph: $0.iconGlyph, accentHex: $0.accentHex,
                orderKey: $0.orderKey, pinnedTabs: $0.pinnedTabs.map(edit), treeTabs: $0.treeTabs.map(edit))
        }
        guard let found else { throw Failure.unknownID }
        return replace(
            spaces: spaces, space: navigation == nil ? found : model.activeSpaceId,
            active: navigation == nil ? id : model.activeTabId)
    }

    private func replace(spaces: [SpaceSnapshot], space: String, active: String?) -> BrowserViewModel {
        model = BrowserViewModel(
            activeSpaceId: space, activeTabId: active, spaces: spaces, adblock: model.adblock,
            extensions: model.extensions, pwaApps: model.pwaApps, localProjects: model.localProjects,
            syncPendingOpCount: model.syncPendingOpCount, deviceNodeId: model.deviceNodeId
        )
        return model
    }
}
