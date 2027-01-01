import Foundation
import Observation
import Synchronization

public struct ProfileConfiguration: Sendable {
    public let dbPath: String
    public let deviceNodeId: String?

    public init(dbPath: String, deviceNodeId: String? = nil) {
        self.dbPath = dbPath
        self.deviceNodeId = deviceNodeId
    }
}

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
    case updatePwaShortcutPath(id: String, path: String)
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
    var faviconWorker: FaviconWorker? { get }
    func setLocale(_ tag: String) throws -> UIStrings
    func menus(_ context: ChromeContext) throws -> ChromeMenus
    func getSettings() throws -> [SettingDescriptor]
    func getTabContextMenu(tabId: String) throws -> [ContextMenuItem]
    func getSyncStatusJson() throws -> String
    func execute(_ command: BrowserCommand) throws -> BrowserViewModel
    func updateTabNavigation(id: String, navigation: Navigation) throws -> BrowserViewModel
    func queryOmniBar(_ query: String, limit: Int32) throws -> [OmniBarSuggestion]
    func cosmeticFilters(pageURL: String) throws -> CosmeticFilterResult
    func saveHistory(tabId: String, snapshot: NavigationHistorySnapshot) throws
    func history(tabId: String) throws -> NavigationHistorySnapshot?
    #if DIRECT_DIST
        func installExtensionPackageForTarget(sourcePath: String, extensionsRootDir: String) throws
            -> InstalledExtensionInfo
    #endif

    func registerLocalProjectWithIdentity(
        folderIdentity: String, displayName: String, entryRelativePath: String
    ) throws -> LocalProjectInfo
    func parsePwaManifest(manifestJson: String, pageUrl: String) throws -> WebAppManifest
    func preparePwaInstallForPlatform(
        candidate: WebAppManifest, iconsRootDir: String, platform: ApplePlatform
    ) throws -> PwaAppInfo
    func exportSafariContentBlockerBatches(maxRulesPerBatch: UInt32) throws -> SafariExport
    func importCustomFilterList(name: String, rawRules: String) throws -> BrowserViewModel
    func saveTabNativeState(tabId: String, kind: TabNativeStateKind, payload: Data) throws
    func getTabNativeState(tabId: String, kind: TabNativeStateKind) throws -> Data?
    func deleteTabNativeState(tabId: String, kind: TabNativeStateKind) throws
    func evaluateMemoryPolicyTick(nowUnixMs: Int64) throws -> [MemoryRecommendation]
    func closeWithTimeoutMs(_ timeout: UInt64) -> Bool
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
    private let closing = Mutex(false)

    // Race the queue against a wall-clock deadline. An in-flight synchronous call
    // cannot be interrupted. Leave its engine on the queue for eventual teardown.
    func close(timeoutMs: UInt64) async -> Bool {
        closing.withLock { $0 = true }
        let (results, sink) = AsyncStream<Bool>.makeStream()
        let deadline = DispatchTime.now() + .milliseconds(Int(clamping: timeoutMs))
        DispatchQueue.global().asyncAfter(deadline: deadline) {
            sink.yield(false)
            sink.finish()
        }
        queue.async { [slot] in
            let now = DispatchTime.now().uptimeNanoseconds
            let end = deadline.uptimeNanoseconds
            let remaining = end > now ? (end - now) / 1_000_000 : 0
            let done = slot.client?.closeWithTimeoutMs(remaining) ?? true
            if done { slot.client = nil }
            sink.yield(done)
            sink.finish()
        }
        for await done in results { return done }
        return false
    }

    init(_ factory: @escaping Factory) { self.factory = factory }

    deinit {
        queue.async { [slot] in slot.client = nil }
    }

    func submit<T: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T,
        completion: @escaping @MainActor @Sendable (Result<T, Error>) -> Void
    ) {
        queue.async { [self] in
            let result = Result<T, Error> {
                guard !closing.withLock({ $0 }) else { throw CancellationError() }
                let client = try slot.client ?? factory()
                slot.client = client
                guard !closing.withLock({ $0 }) else { throw CancellationError() }
                return try operation(client)
            }
            DispatchQueue.main.async { [self] in
                completion(closing.withLock { $0 } ? .failure(CancellationError()) : result)
            }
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
    public let motion = MotionFence()
    public let icons = SiteIcons()
    public private(set) var language = ""
    public private(set) var downloads = Downloads()

    public init(factory: @escaping @Sendable () throws -> any WedgedEngineClient) {
        worker = ProfileWorker(factory)
    }

    public convenience init(configuration: ProfileConfiguration) {
        self.init { try RustEngineClient(configuration: configuration) }
        if configuration.dbPath == Profile.primary.database?.path { downloads = .primary }
    }

    public func closeWithTimeoutMs(_ timeout: UInt64 = 320) async -> Bool {
        await worker.close(timeoutMs: timeout)
    }

    public func localize(_ tag: String = Locale.preferredLanguages.first ?? "en") async throws {
        try await run({ client in
            try (client.setLocale(tag), client.getSettings(), client.execute(.refresh), client.faviconWorker)
        }) { strings, settings, model, worker in
            self.language = strings.locale
            self.icons.worker = worker
            self.settings = settings
            self.model = model
            if ChromeLanguage.shared.locale != strings.locale {
                ChromeLanguage.shared.snapshot = strings
            }
        }
    }

    public func menus(_ context: ChromeContext) async throws -> ChromeMenus {
        try await read { try $0.menus(context) }
    }

    public private(set) var settings: [SettingDescriptor] = []
    public var searchTemplate: String? { settings.first { $0.key == "ux.searchEngine" }?.stringValue }
    public var sidebarCollapsible: Bool { settings.first { $0.key == "ux.sidebarCollapsible" }?.boolValue ?? true }

    @discardableResult
    public func getSettings() async throws -> [SettingDescriptor] {
        try await run({ try $0.getSettings() }) {
            self.settings = $0
            return $0
        }
    }

    public func getTabContextMenu(tabId: String) async throws -> [ContextMenuItem] {
        try await read { try $0.getTabContextMenu(tabId: tabId) }
    }

    public func getSyncStatusJson() async throws -> String {
        try await read { try $0.getSyncStatusJson() }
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
                if self.queryGeneration == generation { self.suggestions = rows.filter { $0.kind != .localProject } }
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
        // WebKit cannot start a load until policy returns. A stalled profile or
        // an interrupted gesture must not hold the decision handler indefinitely.
        let (results, sink) = AsyncStream<Result<CosmeticFilterResult, Error>>.makeStream()
        worker.submit({ try $0.cosmeticFilters(pageURL: pageURL) }) { result in
            sink.yield(result)
            sink.finish()
        }
        let timeout = Task {
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            sink.finish()
        }
        defer { timeout.cancel() }
        for await result in results { return try result.get() }
        throw URLError(.timedOut)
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

    /// Persist the fallback independently of WebKit's opaque bytes, without generating a sync operation.
    public func saveLocalCheckpoint(
        _ history: NavigationHistorySnapshot, native: WebKitCheckpoint?, for token: NavigationToken
    ) async throws -> Bool {
        guard navigations[token.id] == token.generation, history.isRestorable else { return false }
        try await read { engine in
            try engine.saveTabNativeState(
                tabId: token.id, kind: .localHistory, payload: JSONEncoder().encode(history))
            if let native {
                try native.save(to: engine, tabId: token.id)
            } else {
                try engine.deleteTabNativeState(tabId: token.id, kind: .interaction)
                try engine.deleteTabNativeState(tabId: token.id, kind: .snapshot)
            }
        }
        return navigations[token.id] == token.generation
    }

    public func history(for token: NavigationToken, matching url: URL? = nil) async throws -> NavigationHistorySnapshot? {
        let snapshot: NavigationHistorySnapshot? = try await read { engine in
            if let url, let data = try engine.getTabNativeState(tabId: token.id, kind: .localHistory),
                let local = try? JSONDecoder().decode(NavigationHistorySnapshot.self, from: data),
                local.isRestorable, URL.web(local.entries[Int(local.currentIndex)].url) == url
            {
                return local
            }
            guard let history = try engine.history(tabId: token.id), history.isRestorable else { return nil }
            return history
        }
        return navigations[token.id] == token.generation ? snapshot : nil
    }

    // Refresh partial mutations on the same queue turn and publish in commit order.
    private func mutate<T: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T
    ) async throws -> T {
        try await run({ engine in
            let value = try operation(engine)
            return (value, try engine.execute(.refresh))
        }) { value, model in
            self.model = model
            return value
        }
    }

    #if DIRECT_DIST
        public func installExtensionPackageForTarget(
            sourcePath: String, extensionsRootDir: String
        ) async throws -> InstalledExtensionInfo {
            try await mutate {
                try $0.installExtensionPackageForTarget(sourcePath: sourcePath, extensionsRootDir: extensionsRootDir)
            }
        }
    #endif

    public func registerLocalProjectWithIdentity(
        folderIdentity: String, displayName: String, entryRelativePath: String
    ) async throws -> LocalProjectInfo {
        try await mutate {
            try $0.registerLocalProjectWithIdentity(
                folderIdentity: folderIdentity, displayName: displayName, entryRelativePath: entryRelativePath)
        }
    }

    public func parsePwaManifest(manifestJson: String, pageUrl: String) async throws -> WebAppManifest {
        try await read { try $0.parsePwaManifest(manifestJson: manifestJson, pageUrl: pageUrl) }
    }

    public func preparePwaInstallForPlatform(
        candidate: WebAppManifest, iconsRootDir: String, platform: ApplePlatform
    ) async throws -> PwaAppInfo {
        var enriched = candidate
        enriched.faviconCacheDir = icons.worker?.directory
        return try await mutate { [enriched] client in
            try client.preparePwaInstallForPlatform(
                candidate: enriched, iconsRootDir: iconsRootDir, platform: platform)
        }
    }

    public func exportSafariContentBlockerBatches(maxRulesPerBatch: UInt32 = 150_000) async throws -> SafariExport
    {
        try await read { try $0.exportSafariContentBlockerBatches(maxRulesPerBatch: maxRulesPerBatch) }
    }

    public func importCustomFilterList(name: String, rawRules: String) async throws {
        try await run({ try $0.importCustomFilterList(name: name, rawRules: rawRules) }) { self.model = $0 }
    }

    public func saveTabNativeState(tabId: String, kind: TabNativeStateKind, payload: Data) async throws {
        try await read { try $0.saveTabNativeState(tabId: tabId, kind: kind, payload: payload) }
    }

    public func getTabNativeState(tabId: String, kind: TabNativeStateKind) async throws -> Data? {
        try await read { try $0.getTabNativeState(tabId: tabId, kind: kind) }
    }

    public func deleteTabNativeState(tabId: String, kind: TabNativeStateKind) async throws {
        try await read { try $0.deleteTabNativeState(tabId: tabId, kind: kind) }
    }

    public func saveCheckpoint(_ checkpoint: WebKitCheckpoint, for token: NavigationToken) async throws -> Bool {
        guard navigations[token.id] == token.generation, !checkpoint.state.isEmpty, !checkpoint.snapshot.isEmpty
        else { return false }
        try await read { try checkpoint.save(to: $0, tabId: token.id) }
        return navigations[token.id] == token.generation
    }

    public func checkpoint(for token: NavigationToken, url: String) async throws -> WebKitCheckpoint? {
        let result = try await read { try WebKitCheckpoint.load(from: $0, tabId: token.id, url: url) }
        return navigations[token.id] == token.generation ? result : nil
    }

    public func evaluateMemoryPolicyTick(nowUnixMs: Int64) async throws -> [MemoryRecommendation] {
        try await read { try $0.evaluateMemoryPolicyTick(nowUnixMs: nowUnixMs) }
    }

    private func read<T: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T
    ) async throws -> T {
        try await run(operation) { $0 }
    }

    // Publish in queue order, before waking callers whose tasks may resume out of order.
    private func run<T: Sendable, Output: Sendable>(
        _ operation: @escaping @Sendable (any WedgedEngineClient) throws -> T,
        publish: @escaping @MainActor (T) -> Output
    ) async throws -> Output {
        await motion.wait()
        try Task.checkCancellation()
        return try await withCheckedThrowingContinuation { continuation in
            worker.submit(operation) { result in
                continuation.resume(with: result.map(publish))
            }
        }
    }
}

@MainActor public final class MotionFence {
    private var gestures = Set<ObjectIdentifier>()
    private var deferred: [CheckedContinuation<Void, Never>] = []

    /// Multiple windows can share one worker. Hold every new submission until the last flight ends.
    public func setTracking(_ tracking: Bool, owner: AnyObject) {
        let id = ObjectIdentifier(owner)
        if tracking {
            gestures.insert(id)
            return
        }
        gestures.remove(id)
        if gestures.isEmpty {
            let waiting = deferred
            deferred.removeAll()
            for waiter in waiting { waiter.resume() }
        }
    }

    func wait() async {
        while !gestures.isEmpty {
            await withCheckedContinuation { deferred.append($0) }
        }
    }
}
