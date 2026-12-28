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

extension Profile {
  var database: URL? {
    let primary: URL
    if let override = ProcessInfo.processInfo.environment["WEDGED_DB_PATH"], !override.isEmpty {
      primary = URL(filePath: override)
    } else {
      primary = URL.applicationSupportDirectory.appending(path: "Wedged/profile.sqlite")
    }
    switch self {
    case .primary: return primary
    case .persistent(let id):
      return primary.deletingLastPathComponent().appending(path: "Projects/\(id)/profile.sqlite")
    case .ephemeral: return nil
    }
  }
}
