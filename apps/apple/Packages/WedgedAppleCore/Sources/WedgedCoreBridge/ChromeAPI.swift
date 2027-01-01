import Foundation
import Observation

public struct UIStrings: Decodable, Sendable {
    public let locale: String
    let strings: [String: String]

    public func text(_ key: String, _ values: [String: String] = [:]) -> String {
        guard let template = strings[key] else { return key }
        guard !values.isEmpty else { return template }
        return template.replacing(/\{([a-zA-Z]+)\}/) { match in
            values[String(match.1)] ?? String(match.0)
        }
    }
}

/// All profiles follow the same system language. Publishing a new snapshot
/// also invalidates SwiftUI views that are presented outside the panel.
@MainActor @Observable public final class ChromeLanguage {
    public static let shared = ChromeLanguage()
    var snapshot = UIStrings(locale: "", strings: [:])
    public var locale: String { snapshot.locale }
}

@MainActor public func chromeText(_ key: String, _ values: [String: String] = [:]) -> String {
    ChromeLanguage.shared.snapshot.text(key, values)
}

public struct ChromeContext: Encodable, Equatable, Sendable {
    let platform = ApplePlatform.current.rawValue
    #if DIRECT_DIST
        let directDist = true
    #else
        let directDist = false
    #endif
    let wide, sidebarOpen, liftedOpen, sidebarCollapsible, isPrivate: Bool
    let hasTab, isPinned, hasUrl, canShare, canInstallPwa, canDevtools, canOpenFile: Bool
    let hasExtensions, hasPwaApps: Bool

    public init(model: BrowserViewModel?, wide: Bool, sidebar: Bool, lifted: Bool,
                collapsible: Bool, isPrivate: Bool) {
        self.wide = wide
        sidebarOpen = sidebar
        liftedOpen = lifted
        sidebarCollapsible = collapsible
        self.isPrivate = isPrivate
        let tab = model?.selected
        let url = URL.web(tab?.url)
        hasTab = tab != nil
        isPinned = tab?.isPinned == true
        hasUrl = url != nil
        canShare = hasUrl
        canInstallPwa = !isPrivate && (platform == "macos" || url?.scheme == "https")
        canDevtools = hasTab
        canOpenFile = platform == "macos"
        hasExtensions = model?.extensions.isEmpty == false
        hasPwaApps = model?.pwaApps.isEmpty == false
    }
}

public struct ChromeEntry: Identifiable, Decodable, Sendable, Equatable {
    public let id, label: String
    public let enabled, visible, isSeparator: Bool
    public let children: [ChromeEntry]
}

public struct ChromeMenus: Decodable, Sendable {
    public let pageMenu, moreMenu: [ChromeEntry]
}
