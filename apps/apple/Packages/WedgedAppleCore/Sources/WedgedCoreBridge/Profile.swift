import Foundation
import WebKit

extension SpaceSnapshot {
    public var tabs: [TabNodeSnapshot] { pinnedTabs + treeTabs }

    /// Inactive spaces have no isActive flag. Match reducer::candidate so
    /// their incoming page already shows the tab SwitchSpace will focus.
    public var pageSelection: TabNodeSnapshot? {
        if let active = pinnedTabs.first(where: \.isActive) ?? treeTabs.first(where: \.isActive) {
            return active
        }
        return tabs.max { ($0.lastActiveUnixMs, $0.id) < ($1.lastActiveUnixMs, $1.id) }
    }
}

extension BrowserViewModel {
    public var selectedSpace: SpaceSnapshot? { spaces.first { $0.id == activeSpaceId } }
    public var tabs: [TabNodeSnapshot] { spaces.flatMap(\.tabs) }
    public var selected: TabNodeSnapshot? { selectedSpace?.tabs.first { $0.id == activeTabId } }
}

public enum Profile: Hashable, Sendable {
    case primary
    case workspace(UUID)
    case persistent(UUID)
    case ephemeral(UUID)

    @MainActor public var dataStore: WKWebsiteDataStore {
        switch self {
        case .primary, .workspace: .default()
        case .persistent(let id): WKWebsiteDataStore(forIdentifier: id)
        case .ephemeral: .nonPersistent()
        }
    }

    public var isPrivate: Bool { if case .ephemeral = self { true } else { false } }
}

public struct SurfaceKey: Hashable, Sendable {
    public let profile: Profile
    public let tab: String
    public init(profile: Profile, tab: String) {
        self.profile = profile
        self.tab = tab
    }
}

extension URL {
    public var isWebPage: Bool {
        guard ["https", "http"].contains(scheme?.lowercased()), let host,
            user == nil, password == nil
        else { return false }
        let domain = host.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "."))
        return !domain.isEmpty && domain != "local.wedged.invalid" && !domain.hasSuffix(".local.wedged.invalid")
    }

    public static func web(_ value: String?) -> URL? {
        guard let value, let url = URL(string: value), url.isWebPage else { return nil }
        return url
    }

    public static func address(_ input: String, search: String? = nil) -> URL? {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        if text.lowercased().hasPrefix("file:") {
            guard text.lowercased().hasPrefix("file://"), let url = URL(string: text),
                LocalDocument.supports(url)
            else { return nil }
            return url
        }
        if let url = web(text) { return url }
        if !text.contains(where: \.isWhitespace) {
            if text.contains("://") { return nil }
            if text.contains(".") || text.hasPrefix("localhost") { return web("https://" + text) }
            if URL(string: text)?.scheme != nil { return nil }
        }
        let query = text.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? ""
        return web(
            (search ?? "https://duckduckgo.com/?q={query}").replacingOccurrences(of: "{query}", with: query))
    }
}

/// A loopback capability belongs to one server instance. Never serialize its secret path.
public struct ProjectOrigin: Sendable {
    public let root: URL
    public let id: String
    public init(root: URL, id: String) {
        self.root = root
        self.id = id
    }

    public func owns(_ url: URL) -> Bool {
        url.host == "127.0.0.1" && root.host == url.host && root.port != nil && root.port == url.port
    }

    public func logicalURL(_ url: URL) -> URL? {
        guard owns(url) else { return url }
        guard url.absoluteString.hasPrefix(root.absoluteString) else { return nil }
        return URL(string: "wedged-project://\(id)/" + url.absoluteString.dropFirst(root.absoluteString.count))
    }
}

extension Profile {
    public var database: URL? {
        let primary: URL
        if let override = ProcessInfo.processInfo.environment["WEDGED_DB_PATH"], !override.isEmpty {
            if override == ":memory:" { return nil }
            primary = URL(filePath: override)
        } else {
            primary = URL.applicationSupportDirectory.appending(path: "Wedged/profile.sqlite")
        }
        switch self {
        case .primary: return primary
        case .persistent(let id):
            return primary.deletingLastPathComponent().appending(path: "Projects/\(id)/profile.sqlite")
        case .ephemeral, .workspace: return nil
        }
    }
}
