import Foundation
import WedgedCoreBridge

extension SpaceSnapshot {
  var tabs: [TabNodeSnapshot] { pinnedTabs + treeTabs }
}

extension BrowserViewModel {
  var selectedSpace: SpaceSnapshot? { spaces.first { $0.id == activeSpaceId } }
  var tabs: [TabNodeSnapshot] { spaces.flatMap(\.tabs) }
  var selected: TabNodeSnapshot? { selectedSpace?.tabs.first { $0.id == activeTabId } }
}

extension URL {
  static func web(_ value: String?) -> URL? {
    guard let value, let url = URL(string: value),
      ["https", "http"].contains(url.scheme?.lowercased()), let host = url.host,
      !host.isEmpty, !host.hasSuffix(".local.wedged.invalid")
    else { return nil }
    return url
  }

  static func address(_ input: String) -> URL? {
    let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { return nil }
    if let url = web(text) { return url }
    if !text.contains(where: \.isWhitespace),
      text.contains(".") || text.hasPrefix("localhost")
    {
      return web("https://" + text)
    }
    return URL(string: "https://duckduckgo.com/")?.appending(queryItems: [
      .init(name: "q", value: text)
    ])
  }
}

// Session-only fixture for the scaffold. Replace the BrowserStore factory when
// WedgedFFI ships a client. No database, sync or generated API lives here.
final class SessionClient: WedgedEngineClient {
  private struct Tab {
    let id = UUID().uuidString
    var url: String
    var title = "New Tab"
    var pinned = false
    var tier = TabMemoryTier.active
    var navigation: Navigation?
  }
  private struct Space {
    let id = UUID().uuidString
    var name: String
    var tabs: [Tab]
    var active: String?
  }
  private var spaces: [Space]
  private var index = 0
  private var enabled = true
  private var allowed = Set<String>()
  private let historyStore = MemoryEngineClient()

  init(start: String) {
    let tab = Tab(url: start)
    spaces = [Space(name: "Personal", tabs: [tab], active: tab.id)]
  }

  func execute(_ command: BrowserCommand) throws -> BrowserViewModel {
    switch command {
    case .refresh: break
    case .createSpace(let name, _, _):
      let tab = Tab(url: "wedged:start")
      spaces.append(.init(name: name, tabs: [tab], active: tab.id))
      index = spaces.count - 1
    case .switchSpace(let id):
      guard let i = spaces.firstIndex(where: { $0.id == id }) else {
        throw MemoryEngineClient.Failure.unknownID
      }
      index = i
    case .openTab(let url, _, _, let activate, let pin):
      let tab = Tab(url: url, pinned: pin)
      spaces[index].tabs.append(tab)
      if activate { spaces[index].active = tab.id }
    case .activateTab(let id):
      let (i, j) = try locate(id)
      index = i
      spaces[i].active = id
      spaces[i].tabs[j].tier = .active
    case .closeTab(let id):
      let (i, j) = try locate(id)
      spaces[i].tabs.remove(at: j)
      if spaces[i].active == id { spaces[i].active = spaces[i].tabs.last?.id }
    case .togglePinTab(let id):
      let (i, j) = try locate(id)
      spaces[i].tabs[j].pinned.toggle()
    case .setTabMemoryTier(let id, let tier):
      let (i, j) = try locate(id)
      spaces[i].tabs[j].tier = tier
    case .setAdblockEnabled(let value): enabled = value
    case .toggleSiteAllowlist(let host):
      if allowed.remove(host) == nil { allowed.insert(host) }
    default: throw MemoryEngineClient.Failure.unsupported
    }
    return projection()
  }

  private func locate(_ id: String) throws -> (Int, Int) {
    for (i, space) in spaces.enumerated() {
      if let j = space.tabs.firstIndex(where: { $0.id == id }) { return (i, j) }
    }
    throw MemoryEngineClient.Failure.unknownID
  }

  private func projection() -> BrowserViewModel {
    let list = spaces.map { space in
      let nodes = space.tabs.map { tab in
        let nav = tab.navigation
        return TabNodeSnapshot(
          id: tab.id, spaceId: space.id, orderKey: tab.id, title: tab.title,
          url: tab.url, isPinned: tab.pinned, isActive: tab.id == space.active,
          isLoading: nav?.isLoading ?? false, canGoBack: nav?.canGoBack ?? false,
          canGoForward: nav?.canGoForward ?? false, isMuted: false,
          isAudible: nav?.isAudible ?? false,
          memoryTier: tab.tier, blockedCount: 0, isLocalProject: false, lastActiveUnixMs: 0,
          depth: 0)
      }
      return SpaceSnapshot(
        id: space.id, name: space.name, iconGlyph: "circle", accentHex: "",
        orderKey: space.id, pinnedTabs: nodes.filter(\.isPinned),
        treeTabs: nodes.filter { !$0.isPinned })
    }
    let current = spaces[index]
    let host = URL.web(current.tabs.first { $0.id == current.active }?.url)?.host
    return .init(
      activeSpaceId: current.id, activeTabId: current.active, spaces: list,
      adblock: .init(
        enabled: enabled, totalBlockedCount: 0, ruleCount: 0,
        currentSiteAllowlisted: allowed.contains(host ?? "")),
      extensions: [], pwaApps: [], localProjects: [], syncPendingOpCount: 0, deviceNodeId: "")
  }

  func updateTabNavigation(id: String, navigation: Navigation) throws -> BrowserViewModel {
    let (i, j) = try locate(id)
    spaces[i].tabs[j].navigation = navigation
    spaces[i].tabs[j].url = navigation.url
    spaces[i].tabs[j].title = navigation.title
    return projection()
  }

  func queryOmniBar(_ query: String, limit: Int32) throws -> [OmniBarSuggestion] {
    let rows = projection().tabs.map {
      OmniBarSuggestion(
        id: $0.id, kind: .openTab, title: $0.title, subtitle: $0.url,
        urlOrAction: $0.url, score: 0, tabId: $0.id)
    }
    return MemoryEngineClient(suggestions: rows).queryOmniBar(query, limit: limit)
  }
  func cosmeticFilters(pageURL: String) -> CosmeticFilterResult {
    historyStore.cosmeticFilters(pageURL: pageURL)
  }
  func saveHistory(tabId: String, snapshot: NavigationHistorySnapshot) {
    historyStore.saveHistory(tabId: tabId, snapshot: snapshot)
  }
  func history(tabId: String) -> NavigationHistorySnapshot? { historyStore.history(tabId: tabId) }
}
