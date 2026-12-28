import Foundation
import WedgedCoreBridge

extension SpaceSnapshot {
    var tabs: [TabNodeSnapshot] { pinnedTabs + treeTabs }
}

extension BrowserViewModel {
    var selectedSpace: SpaceSnapshot? { spaces.first { $0.id == activeSpaceId } }
    var tabs: [TabNodeSnapshot] { spaces.flatMap(\.tabs) }
}

/// The scaffold ships only MemoryEngineClient. Exercise shell commands that the
/// empty fixture rejects, without persisting projections or imitating the ABI.
/// Replace this factory when the package provides its production profile client.
final class SessionFixture: WedgedEngineClient {
    private var client = MemoryEngineClient()
    private let historyClient = MemoryEngineClient()
    private var allowlist: Set<String> = []
    private var blocking = true

    init() throws {
        _ = try execute(.createSpace(name: "Personal", iconGlyph: "house", accentHex: "007AFF"))
    }

    func execute(_ command: BrowserCommand) throws -> BrowserViewModel {
        let current = try client.execute(.refresh)
        var spaces = current.spaces
        var spaceID = current.activeSpaceId
        var selected = current.activeTabId
        switch command {
        case .createSpace(let name, let icon, let color):
            spaceID = UUID().uuidString
            selected = nil
            spaces.append(
                .init(
                    id: spaceID, name: name, iconGlyph: icon, accentHex: color,
                    orderKey: spaceID, pinnedTabs: [], treeTabs: []))
        case .setAdblockEnabled(let enabled):
            blocking = enabled
        case .toggleSiteAllowlist(let host):
            if !allowlist.insert(host).inserted { allowlist.remove(host) }
        case .openTab, .togglePinTab, .closeTab, .setTabMemoryTier:
            guard let index = spaces.firstIndex(where: { $0.id == spaceID }) else {
                throw MemoryEngineClient.Failure.unknownID
            }
            let space = spaces[index]
            var tabs = space.tabs
            switch command {
            case .openTab(let url, _, let parent, let activate, let pinned):
                let id = UUID().uuidString
                tabs.append(
                    .init(
                        id: id, spaceId: spaceID, parentTabId: parent, orderKey: id,
                        title: "New Tab", url: url, isPinned: pinned, isActive: activate,
                        isLoading: false, canGoBack: false, canGoForward: false, isMuted: false,
                        isAudible: false, memoryTier: .active, blockedCount: 0, isLocalProject: false,
                        lastActiveUnixMs: 0, depth: parent == nil ? 0 : 1))
                if activate { selected = id }
            case .closeTab(let id):
                tabs.removeAll { $0.id == id }
                if selected == id { selected = tabs.last?.id }
            case .togglePinTab(let id):
                tabs = tabs.map { $0.id == id ? copy($0, pin: !$0.isPinned) : $0 }
            case .setTabMemoryTier(let id, let tier):
                tabs = tabs.map { $0.id == id ? copy($0, tier: tier) : $0 }
            default: break
            }
            spaces[index] = .init(
                id: spaceID, name: space.name, iconGlyph: space.iconGlyph,
                accentHex: space.accentHex, orderKey: space.orderKey,
                pinnedTabs: tabs.filter(\.isPinned), treeTabs: tabs.filter { !$0.isPinned })
        default:
            return try client.execute(command)
        }
        let host = spaces.flatMap(\.tabs).first { $0.id == selected }.flatMap { URL(string: $0.url)?.host }
        let model = BrowserViewModel(
            activeSpaceId: spaceID, activeTabId: selected, spaces: spaces,
            adblock: .init(
                enabled: blocking, totalBlockedCount: 0, ruleCount: 0,
                currentSiteAllowlisted: allowlist.contains(host ?? "")),
            extensions: [], pwaApps: [], localProjects: [], syncPendingOpCount: 0, deviceNodeId: "")
        client = MemoryEngineClient(model: model)
        if let selected { return try client.execute(.activateTab(selected)) }
        return model
    }

    private func copy(_ t: TabNodeSnapshot, pin: Bool? = nil, tier: TabMemoryTier? = nil) -> TabNodeSnapshot {
        .init(
            id: t.id, spaceId: t.spaceId, parentTabId: t.parentTabId, orderKey: t.orderKey,
            title: t.title, url: t.url, faviconUrl: t.faviconUrl, isPinned: pin ?? t.isPinned, isActive: t.isActive,
            isLoading: t.isLoading, canGoBack: t.canGoBack, canGoForward: t.canGoForward, isMuted: t.isMuted,
            isAudible: t.isAudible, memoryTier: tier ?? t.memoryTier, blockedCount: t.blockedCount,
            isLocalProject: t.isLocalProject, localOrigin: t.localOrigin, lastActiveUnixMs: t.lastActiveUnixMs,
            depth: t.depth)
    }

    func updateTabNavigation(id: String, navigation: Navigation) throws -> BrowserViewModel {
        try client.updateTabNavigation(id: id, navigation: navigation)
    }

    func queryOmniBar(_ query: String, limit: Int32) throws -> [OmniBarSuggestion] {
        let tabs = try client.execute(.refresh).tabs
        return tabs.filter {
            $0.url != "wedged://start"
                && (query.isEmpty || $0.title.localizedCaseInsensitiveContains(query)
                    || $0.url.localizedCaseInsensitiveContains(query))
        }.prefix(max(0, Int(limit))).map {
            .init(
                id: $0.id, kind: .openTab, title: $0.title, subtitle: $0.url, urlOrAction: $0.url, score: 0,
                tabId: $0.id)
        }
    }

    func cosmeticFilters(pageURL: String) throws -> CosmeticFilterResult {
        client.cosmeticFilters(pageURL: pageURL)
    }
    func saveHistory(tabId: String, snapshot: NavigationHistorySnapshot) throws {
        historyClient.saveHistory(tabId: tabId, snapshot: snapshot)
    }
    func history(tabId: String) throws -> NavigationHistorySnapshot? { historyClient.history(tabId: tabId) }
}
