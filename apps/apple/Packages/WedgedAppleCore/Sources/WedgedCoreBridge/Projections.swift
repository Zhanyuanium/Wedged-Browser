import Foundation
// Wire records from wedged-core/schema.rs and wedged-adblock.
// Serde emits a key with JSON null for every absent Option<String>.
extension KeyedEncodingContainer {
    fileprivate mutating func encodeIfPresent(_ value: String?, forKey key: Key) throws {
        try encode(value, forKey: key)
    }
}

public enum TabMemoryTier: Int32, Codable, Sendable, CaseIterable {
    case active = 0
    case suspended = 1
    case disposed = 2
}

public enum OmniBarSuggestionKind: Int32, Codable, Sendable, CaseIterable {
    case navigateUrl = 0
    case webSearch = 1
    case openTab = 2
    case history = 3
    case bookmark = 4
    case command = 5
    case localProject = 6
}

public enum SettingItemKind: Int32, Codable, Sendable, CaseIterable {
    case section = 0
    case toggle = 1
    case choice = 2
    case text = 3
    case action = 4
}

public struct NavigationHistoryEntry: Codable, Sendable, Equatable {
    public let url: String
    public let title: String

    public init(
        url: String,
        title: String
    ) {
        self.url = url
        self.title = title
    }
}

public struct NavigationHistorySnapshot: Codable, Sendable, Equatable {
    public let currentIndex: Int32
    public let entries: [NavigationHistoryEntry]
    public let scrollX: Double
    public let scrollY: Double

    public init(
        currentIndex: Int32,
        entries: [NavigationHistoryEntry],
        scrollX: Double,
        scrollY: Double
    ) {
        self.currentIndex = currentIndex
        self.entries = entries
        self.scrollX = scrollX
        self.scrollY = scrollY
    }
}

public struct TabNodeSnapshot: Codable, Sendable, Equatable, Identifiable {
    public let id: String
    public let spaceId: String
    public let parentTabId: String?
    public let orderKey: String
    public let title: String
    public let url: String
    public let faviconUrl: String?
    public let isPinned: Bool
    public let isActive: Bool
    public let isLoading: Bool
    public let canGoBack: Bool
    public let canGoForward: Bool
    public let isMuted: Bool
    public let isAudible: Bool
    public let memoryTier: TabMemoryTier
    public let blockedCount: Int32
    public let isLocalProject: Bool
    public let localOrigin: String?
    public let lastActiveUnixMs: Int64
    public let depth: Int32

    public init(
        id: String,
        spaceId: String,
        parentTabId: String? = nil,
        orderKey: String,
        title: String,
        url: String,
        faviconUrl: String? = nil,
        isPinned: Bool,
        isActive: Bool,
        isLoading: Bool,
        canGoBack: Bool,
        canGoForward: Bool,
        isMuted: Bool,
        isAudible: Bool,
        memoryTier: TabMemoryTier,
        blockedCount: Int32,
        isLocalProject: Bool,
        localOrigin: String? = nil,
        lastActiveUnixMs: Int64,
        depth: Int32
    ) {
        self.id = id
        self.spaceId = spaceId
        self.parentTabId = parentTabId
        self.orderKey = orderKey
        self.title = title
        self.url = url
        self.faviconUrl = faviconUrl
        self.isPinned = isPinned
        self.isActive = isActive
        self.isLoading = isLoading
        self.canGoBack = canGoBack
        self.canGoForward = canGoForward
        self.isMuted = isMuted
        self.isAudible = isAudible
        self.memoryTier = memoryTier
        self.blockedCount = blockedCount
        self.isLocalProject = isLocalProject
        self.localOrigin = localOrigin
        self.lastActiveUnixMs = lastActiveUnixMs
        self.depth = depth
    }
}

public struct SpaceSnapshot: Codable, Sendable, Equatable, Identifiable {
    public let id: String
    public let name: String
    public let iconGlyph: String
    public let accentHex: String
    public let orderKey: String
    public let pinnedTabs: [TabNodeSnapshot]
    public let treeTabs: [TabNodeSnapshot]

    public init(
        id: String,
        name: String,
        iconGlyph: String,
        accentHex: String,
        orderKey: String,
        pinnedTabs: [TabNodeSnapshot],
        treeTabs: [TabNodeSnapshot]
    ) {
        self.id = id
        self.name = name
        self.iconGlyph = iconGlyph
        self.accentHex = accentHex
        self.orderKey = orderKey
        self.pinnedTabs = pinnedTabs
        self.treeTabs = treeTabs
    }
}

public struct OmniBarSuggestion: Codable, Sendable, Equatable, Identifiable {
    public let id: String
    public let kind: OmniBarSuggestionKind
    public let title: String
    public let subtitle: String
    public let urlOrAction: String
    public let score: Int32
    public let tabId: String?

    public init(
        id: String,
        kind: OmniBarSuggestionKind,
        title: String,
        subtitle: String,
        urlOrAction: String,
        score: Int32,
        tabId: String? = nil
    ) {
        self.id = id
        self.kind = kind
        self.title = title
        self.subtitle = subtitle
        self.urlOrAction = urlOrAction
        self.score = score
        self.tabId = tabId
    }
}

public struct SettingDescriptor: Codable, Sendable, Equatable {
    public static func isMemoryDelay(_ key: String) -> Bool {
        key == "memory.suspendAfterSeconds" || key == "memory.disposeAfterSeconds"
    }

    public let key: String
    public let section: String
    public let title: String
    public let description: String
    public let kind: SettingItemKind
    public let boolValue: Bool
    public let stringValue: String
    public let choices: [String]
    public var choiceLabels: [String]?
    public var platforms: [String]?

    public init(
        key: String,
        section: String,
        title: String,
        description: String,
        kind: SettingItemKind,
        boolValue: Bool,
        stringValue: String,
        choices: [String]
    ) {
        self.key = key
        self.section = section
        self.title = title
        self.description = description
        self.kind = kind
        self.boolValue = boolValue
        self.stringValue = stringValue
        self.choices = choices
    }
}

public struct ContextMenuItem: Codable, Sendable, Equatable {
    public let actionId: String
    public let label: String
    public let accelerator: String?
    public let iconGlyph: String?
    public let isEnabled: Bool
    public let isChecked: Bool
    public let isSeparator: Bool
    public let children: [ContextMenuItem]

    public init(
        actionId: String,
        label: String,
        accelerator: String? = nil,
        iconGlyph: String? = nil,
        isEnabled: Bool,
        isChecked: Bool,
        isSeparator: Bool,
        children: [ContextMenuItem]
    ) {
        self.actionId = actionId
        self.label = label
        self.accelerator = accelerator
        self.iconGlyph = iconGlyph
        self.isEnabled = isEnabled
        self.isChecked = isChecked
        self.isSeparator = isSeparator
        self.children = children
    }
}

public struct InstalledExtensionInfo: Codable, Sendable, Equatable {
    public let extensionId: String
    public let name: String
    public let version: String
    public let description: String
    public let enabled: Bool
    public let unpackedDir: String
    public let defaultPopupPath: String?
    public let iconPath: String?
    public let hasBackground: Bool
    public let targetProfile: String

    public init(
        extensionId: String,
        name: String,
        version: String,
        description: String,
        enabled: Bool,
        unpackedDir: String,
        defaultPopupPath: String? = nil,
        iconPath: String? = nil,
        hasBackground: Bool,
        targetProfile: String
    ) {
        self.extensionId = extensionId
        self.name = name
        self.version = version
        self.description = description
        self.enabled = enabled
        self.unpackedDir = unpackedDir
        self.defaultPopupPath = defaultPopupPath
        self.iconPath = iconPath
        self.hasBackground = hasBackground
        self.targetProfile = targetProfile
    }
}

public struct PwaAppInfo: Codable, Sendable, Equatable, Identifiable {
    public let id: String
    public let name: String
    public let startUrl: String
    public let scope: String
    public let themeColor: String?
    public let iconPath: String
    public let shortcutPath: String?
    public let aumid: String

    public init(
        id: String,
        name: String,
        startUrl: String,
        scope: String,
        themeColor: String? = nil,
        iconPath: String,
        shortcutPath: String? = nil,
        aumid: String
    ) {
        self.id = id
        self.name = name
        self.startUrl = startUrl
        self.scope = scope
        self.themeColor = themeColor
        self.iconPath = iconPath
        self.shortcutPath = shortcutPath
        self.aumid = aumid
    }
}

public struct LocalProjectInfo: Codable, Sendable, Equatable, Identifiable {
    public let id: String
    public let folderPath: String
    public let folderHash: String
    public let virtualHost: String
    public let entryUrl: String
    public let displayName: String

    public init(
        id: String,
        folderPath: String,
        folderHash: String,
        virtualHost: String,
        entryUrl: String,
        displayName: String
    ) {
        self.id = id
        self.folderPath = folderPath
        self.folderHash = folderHash
        self.virtualHost = virtualHost
        self.entryUrl = entryUrl
        self.displayName = displayName
    }
}

public struct AdblockSummary: Codable, Sendable, Equatable {
    public let enabled: Bool
    public let totalBlockedCount: Int64
    public let ruleCount: Int32
    public let currentSiteAllowlisted: Bool

    public init(
        enabled: Bool,
        totalBlockedCount: Int64,
        ruleCount: Int32,
        currentSiteAllowlisted: Bool
    ) {
        self.enabled = enabled
        self.totalBlockedCount = totalBlockedCount
        self.ruleCount = ruleCount
        self.currentSiteAllowlisted = currentSiteAllowlisted
    }
}

public struct BrowserViewModel: Codable, Sendable, Equatable {
    public let activeSpaceId: String
    public let activeTabId: String?
    public let spaces: [SpaceSnapshot]
    public let adblock: AdblockSummary
    public let extensions: [InstalledExtensionInfo]
    public let pwaApps: [PwaAppInfo]
    public let localProjects: [LocalProjectInfo]
    public let syncPendingOpCount: Int64
    public let deviceNodeId: String

    public init(
        activeSpaceId: String,
        activeTabId: String? = nil,
        spaces: [SpaceSnapshot],
        adblock: AdblockSummary,
        extensions: [InstalledExtensionInfo],
        pwaApps: [PwaAppInfo],
        localProjects: [LocalProjectInfo],
        syncPendingOpCount: Int64,
        deviceNodeId: String
    ) {
        self.activeSpaceId = activeSpaceId
        self.activeTabId = activeTabId
        self.spaces = spaces
        self.adblock = adblock
        self.extensions = extensions
        self.pwaApps = pwaApps
        self.localProjects = localProjects
        self.syncPendingOpCount = syncPendingOpCount
        self.deviceNodeId = deviceNodeId
    }
}

public struct AdblockCheckResult: Codable, Sendable, Equatable {
    public let blocked: Bool
    public let matchedRule: String?
    public let redirectAsset: String?

    public init(
        blocked: Bool,
        matchedRule: String? = nil,
        redirectAsset: String? = nil
    ) {
        self.blocked = blocked
        self.matchedRule = matchedRule
        self.redirectAsset = redirectAsset
    }
}

public struct CosmeticFilterResult: Codable, Sendable, Equatable {
    public let hideSelectors: [String]
    public let injectedScript: String

    public init(
        hideSelectors: [String],
        injectedScript: String
    ) {
        self.hideSelectors = hideSelectors
        self.injectedScript = injectedScript
    }
}

extension TabNodeSnapshot {
    public var shortAddress: String? {
        guard let address = URL(string: url) else { return nil }
        if address.isFileURL { return address.lastPathComponent }
        return address.host
    }

    @MainActor public var displayTitle: String {
        if url == "about:blank" { return chromeText("tab.new") }
        if title.isEmpty || title == url || URL.web(title) != nil {
            return URL.web(title)?.host ?? shortAddress ?? chromeText("tab.new")
        }
        return title
    }
}
