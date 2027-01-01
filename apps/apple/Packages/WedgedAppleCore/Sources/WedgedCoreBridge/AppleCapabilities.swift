import Foundation

public struct WebAppManifest: Codable, Sendable {
    public struct Icon: Codable, Sendable {
        public let src: String
        public let sizes: String?
        public let type: String?
        public let purpose: String?
    }
    public var name: String
    public let shortName: String?
    public let startUrl: String
    public let scope: String
    public let themeColor: String?
    public let icons: [Icon]
    public var iconUrls: [String]?
    public var faviconCacheDir: String?
}

public enum ApplePlatform: String, Sendable {
    case macos, ios
    #if os(macOS)
        static let current = Self.macos
    #else
        static let current = Self.ios
    #endif
}

public enum TabNativeStateKind: String, Sendable {
    case interaction = "webkit_interaction_state"
    case snapshot = "viewport_snapshot"
    case localHistory = "webkit_local_history"
}

public struct MemoryRecommendation: Decodable, Sendable {
    public let tabId: String
    public let tier: TabMemoryTier

    public init(from decoder: Decoder) throws {
        var pair = try decoder.unkeyedContainer()
        tabId = try pair.decode(String.self)
        tier = try pair.decode(TabMemoryTier.self)
    }
}

public struct SafariExport: Sendable {
    public struct Diagnostics: Decodable, Sendable {
        public let sourceRules: UInt64
        public let convertedRules: UInt64
        public let unsupportedRules: UInt64
        public let exceptionsPerBatch: UInt64
    }

    public let version: UInt32
    public let revision: String
    public let enabled: Bool
    public let allowlist: [String]
    public let diagnostics: Diagnostics
    public let batches: [String]

    // Leave the WebKit rule dictionaries opaque. Preserve order and each batch's exception tail.
    static func decode(_ data: Data) throws -> Self {
        struct Header: Decodable {
            let version: UInt32
            let revision: String
            let enabled: Bool
            let allowlist: [String]
            let diagnostics: Diagnostics
        }
        let header = try JSONDecoder().decode(Header.self, from: data)
        guard header.version == 1, let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
            let batches = root["batches"] as? [[Any]]
        else { throw CocoaError(.coderInvalidValue) }
        return try Self(
            version: header.version, revision: header.revision, enabled: header.enabled,
            allowlist: header.allowlist, diagnostics: header.diagnostics,
            batches: batches.map { String(decoding: try JSONSerialization.data(withJSONObject: $0), as: UTF8.self) })
    }
}

public struct WebKitCheckpoint: Sendable {
    public let url: String
    public let state: Data
    public let snapshot: Data

    public init(url: String, state: Data, snapshot: Data) {
        self.url = url
        self.state = state
        self.snapshot = snapshot
    }

    private struct Interaction: Codable {
        let version: Int
        let url: String
        let bytes: Data
    }

    // Write the versioned interaction record last. A crash between writes
    // leaves a missing record, never an old state paired with a new image.
    func save(to engine: any WedgedEngineClient, tabId: String) throws {
        let encoder = PropertyListEncoder()
        encoder.outputFormat = .binary
        let payload = try encoder.encode(Interaction(version: 1, url: url, bytes: state))
        try engine.deleteTabNativeState(tabId: tabId, kind: .interaction)
        try engine.saveTabNativeState(tabId: tabId, kind: .snapshot, payload: snapshot)
        try engine.saveTabNativeState(tabId: tabId, kind: .interaction, payload: payload)
    }

    static func load(from engine: any WedgedEngineClient, tabId: String, url: String) throws -> Self? {
        guard let data = try engine.getTabNativeState(tabId: tabId, kind: .interaction),
            let record = try? PropertyListDecoder().decode(Interaction.self, from: data),
            record.version == 1, record.url == url, !record.bytes.isEmpty,
            let image = try engine.getTabNativeState(tabId: tabId, kind: .snapshot), !image.isEmpty
        else { return nil }
        return Self(url: url, state: record.bytes, snapshot: image)
    }
}
