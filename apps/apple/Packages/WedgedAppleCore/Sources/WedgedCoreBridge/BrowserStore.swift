import Foundation
import Observation
import WedgedFFI

public typealias ProfileConfiguration = EngineConfiguration

public struct Navigation: Sendable {
    public let url: String
    public let title: String
    public let faviconUrl: String?
    public let isLoading: Bool
    public let canGoBack: Bool
    public let canGoForward: Bool
    public let isAudible: Bool

    public init?(
        url: String, title: String, faviconUrl: String? = nil, isLoading: Bool = false,
        canGoBack: Bool = false, canGoForward: Bool = false, isAudible: Bool = false
    ) {
        let clean = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parsed = URL(string: clean), let scheme = parsed.scheme,
            !(scheme.lowercased() == "about" && parsed.path.lowercased() == "blank")
        else { return nil }
        self.url = clean
        self.title = title
        self.faviconUrl = faviconUrl
        self.isLoading = isLoading
        self.canGoBack = canGoBack
        self.canGoForward = canGoForward
        self.isAudible = isAudible
    }
}

public enum BrowserCommand: Sendable {
    case refresh
    case createSpace(name: String, iconGlyph: String, accentHex: String)
    case switchSpace(String)
    case deleteSpace(String)
    case openTab(url: String, spaceId: String?, parentTabId: String?, activate: Bool, pinned: Bool)
    case activateTab(String)
    case closeTab(String)
    case togglePinTab(String)
    case moveTab(id: String, spaceId: String, parentTabId: String?, index: Int32)
    case setTabMemoryTier(id: String, tier: TabMemoryTier)
    case updateSetting(key: String, value: String)
    case setAdblockEnabled(Bool)
    case toggleSiteAllowlist(host: String)
    case setExtensionEnabled(id: String, enabled: Bool)
    case removeExtension(String)
}

extension NavigationHistorySnapshot {
    public var isRestorable: Bool {
        entries.indices.contains(Int(currentIndex)) && scrollX.isFinite && scrollY.isFinite
            && entries.allSatisfy { Navigation(url: $0.url, title: $0.title) != nil }
    }
}

/// Synchronous profile facade. Implementations decode on this worker and refresh
/// the full projection after a partial result such as open_tab.
public protocol WedgedEngineClient: AnyObject {
    func execute(_ command: BrowserCommand) throws -> BrowserViewModel
    func updateTabNavigation(id: String, navigation: Navigation) throws -> BrowserViewModel
    func queryOmniBar(_ query: String, limit: Int32) throws -> [OmniBarSuggestion]
    func cosmeticFilters(pageURL: String) throws -> CosmeticFilterResult
    func saveHistory(tabId: String, snapshot: NavigationHistorySnapshot) throws
    func history(tabId: String) throws -> NavigationHistorySnapshot?
}

/// The client never escapes its serial queue. Even the last reference to the
/// profile is dropped there since a native engine's destructor may join a thread.
private final class ProfileWorker: @unchecked Sendable {
    typealias Factory = @Sendable () throws -> any WedgedEngineClient
    private let queue = DispatchQueue(label: "app.doubao.wedged.profile", qos: .userInitiated)
    private let factory: Factory
    private final class Slot: @unchecked Sendable {
        var client: (any WedgedEngineClient)?
    }
    private let slot = Slot()

    init(_ factory: @escaping Factory) { self.factory = factory }

    deinit {
        queue.async { [slot] in slot.client = nil }
    }

    func submit<T: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T,
        completion: @escaping @MainActor @Sendable (Result<T, Error>) -> Void
    ) {
        queue.async { [self] in
            let result = Result {
                let client = try slot.client ?? factory()
                slot.client = client
                return try operation(client)
            }
            DispatchQueue.main.async { completion(result) }
        }
    }
}

public struct NavigationToken: Sendable, Equatable {
    fileprivate let id: String
    fileprivate let generation: UUID
}

@MainActor @Observable
public final class BrowserStore {
    public private(set) var model: BrowserViewModel?
    public private(set) var suggestions: [OmniBarSuggestion] = []
    @ObservationIgnored private var queryGeneration = 0
    @ObservationIgnored private var navigations: [String: UUID] = [:]
    private let worker: ProfileWorker

    public init(factory: @escaping @Sendable () throws -> any WedgedEngineClient = { MemoryEngineClient() }) {
        worker = ProfileWorker(factory)
    }

    public func send(_ command: BrowserCommand) async throws {
        try await run({ try $0.execute(command) }) { model in
            self.model = model
            if case .closeTab(let id) = command { self.navigations[id] = nil }
        }
    }

    public func beginNavigation(tabId: String) -> NavigationToken {
        let token = NavigationToken(id: tabId, generation: UUID())
        navigations[tabId] = token.generation
        return token
    }

    public func updateTabNavigation(_ token: NavigationToken, _ navigation: Navigation?) async throws {
        guard let navigation, navigations[token.id] == token.generation else { return }
        try await run({ try $0.updateTabNavigation(id: token.id, navigation: navigation) }) { model in
            if self.navigations[token.id] == token.generation { self.model = model }
        }
    }

    public func queryOmniBar(_ query: String, limit: Int32 = 10) async throws {
        queryGeneration &+= 1
        let generation = queryGeneration
        do {
            try await run({ try $0.queryOmniBar(query, limit: limit) }) { rows in
                if self.queryGeneration == generation { self.suggestions = rows }
            }
        } catch  where generation != queryGeneration {
            return
        }
    }

    public func dismissSuggestions() {
        queryGeneration &+= 1
        suggestions = []
    }

    public func cosmeticFilters(pageURL: String) async throws -> CosmeticFilterResult {
        try await read { try $0.cosmeticFilters(pageURL: pageURL) }
    }

    /// Return false to withhold disposal acknowledgement for an incomplete checkpoint.
    public func saveHistory(_ snapshot: NavigationHistorySnapshot, for token: NavigationToken) async throws -> Bool
    {
        guard navigations[token.id] == token.generation else { return false }
        let saved = try await read { engine in
            guard snapshot.isRestorable else { return false }
            try engine.saveHistory(tabId: token.id, snapshot: snapshot)
            return true
        }
        return saved && navigations[token.id] == token.generation
    }

    public func history(for token: NavigationToken) async throws -> NavigationHistorySnapshot? {
        let snapshot: NavigationHistorySnapshot? = try await read { engine in
            guard let history = try engine.history(tabId: token.id), history.isRestorable else { return nil }
            return history
        }
        return navigations[token.id] == token.generation ? snapshot : nil
    }

    private func read<T: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T
    ) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            worker.submit(operation) {
                continuation.resume(with: $0)
            }
        }
    }

    // Publish in queue order, before waking callers whose tasks may resume out of order.
    private func run<T: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T,
        publish: @escaping @MainActor (T) -> Void
    ) async throws {
        try await withCheckedThrowingContinuation { continuation in
            worker.submit(operation) { result in
                continuation.resume(with: result.map(publish))
            }
        }
    }
}
