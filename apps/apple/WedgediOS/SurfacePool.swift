import UIKit
import WebKit
import WedgedContentBlocking
import WedgedCoreBridge
import WedgedMotion

struct Checkpoint {
    let url: URL
    let state: Data
    let image: UIImage
    let offset: CGPoint
}

/// Owns the viewport independently of the address bar, sidebar and size class.
@MainActor
final class SurfacePool: UIView {
    weak var host: BrowserController?
    private lazy var session = ProfileSession.acquire(profile, owner: self)
    var store: BrowserStore { session.store }
    let dataStore: WKWebsiteDataStore
    let blocker: ContentBlocker
    let profile: Profile
    let extensions: WebExtensions
    private(set) var active: SurfaceKey?
    private(set) var live: [SurfaceKey: Surface] = [:]
    private var checkpoints: [SurfaceKey: Checkpoint] = [:]
    private var recent: [SurfaceKey] = []
    private var policy: Task<Void, Never>?
    private var pressureTask: Task<Void, Never>?
    private var transitioning = Set<SurfaceKey>()
    private var needsTrim = false
    private var closed = false
    private var slots: [String?] = []
    private let previews = [Preview(), Preview(), Preview()]
    private var backgroundTasks: [Task<Void, Never>] = []
    private var deadline: ContinuousClock.Instant?
    private(set) var shutdown: Task<Bool, Never>?
    var tracking = false {
        didSet { store.motion.setTracking(tracking, owner: self) }
    }
    var keyboardAnimating = false {
        didSet { if !keyboardAnimating { live.values.forEach { $0.setNeedsLayout() } } }
    }
    var current: Surface? { active.flatMap { live[$0] } }

    init(profile: Profile) {
        self.profile = profile
        dataStore = profile.dataStore
        blocker = ContentBlocker(profileID: String(describing: profile))
        extensions = WebExtensions(profile: profile, dataStore: dataStore)
        super.init(frame: .zero)
        policy = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(15)) } catch { return }
                await self?.policyTick()
            }
        }
        clipsToBounds = true
        backgroundColor = .secondarySystemBackground
        for preview in previews {
            preview.isHidden = true
            addSubview(preview)
        }
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        for view in live.values {
            view.bounds = bounds
            view.center = CGPoint(x: bounds.midX, y: bounds.midY)
        }
        for preview in previews {
            preview.bounds = bounds
            preview.center = CGPoint(x: bounds.midX, y: bounds.midY)
        }
    }

    func key(_ id: String) -> SurfaceKey { .init(profile: profile, tab: id) }

    func reloadRules() async throws {
        try await blocker.sync(from: store)
    }

    func reconcile(_ model: BrowserViewModel) {
        let ids = Set(model.tabs.map { key($0.id) })
        for id in live.keys where !ids.contains(id) { remove(id) }
        checkpoints = checkpoints.filter { ids.contains($0.key) }
        recent.removeAll { !ids.contains($0) }
        if let id = model.activeTabId { select(id, in: model) }
        extensions.update(tabs: model.tabs, active: model.activeTabId) { live[key($0)]?.web }
        #if DIRECT_DIST
            extensions.reconcile(model.extensions) { [weak self] in self?.host?.report($0) }
        #endif
    }

    func select(_ id: String, in model: BrowserViewModel) {
        let next = key(id)
        guard let tab = model.tabs.first(where: { $0.id == id }) else { return }
        if let previous = current, previous.key != next {
            previous.capture?.cancel()
            previous.capture = Task { [weak self, weak previous] in
                if let previous { await self?.checkpoint(previous) }
            }
            previous.isHidden = true
            previous.transform = .identity
        }
        active = next
        recent.removeAll { $0 == next }
        recent.insert(next, at: 0)
        if live[next] == nil {
            let surface = Surface(key: next, pool: self, frame: bounds)
            live[next] = surface
            addSubview(surface)
            surface.hydrate(tab, from: checkpoints[next])
        }
        guard let surface = live[next] else { return }
        surface.isHidden = false
        surface.transform = .identity
        surface.setNeedsLayout()
        if surface.suspended {
            surface.suspended = false
            surface.web.setAllMediaPlaybackSuspended(false) { [weak self] in
                self?.acknowledge(next, .active)
            }
        } else if tab.memoryTier != .active && !tracking {
            acknowledge(next, .active)
        }
    }

    /// Rebind existing surfaces only. A cold neighbor stays a preview until settlement.
    func translate(_ pager: Pager, geometry: PageGeometry) {
        if slots.isEmpty || slots[1] != pager.current {
            let ids = pager.slots
            for case let id? in slots where !ids.contains(id) { live[key(id)]?.isHidden = true }
            slots = ids
            for (index, id) in ids.enumerated() {
                let page = id.flatMap { live[key($0)] }
                page?.isHidden = false
                let preview = previews[index]
                preview.image = id.flatMap { checkpoints[key($0)]?.image }
                preview.isHidden = id == nil || page != nil
            }
        }
        for (index, id) in slots.enumerated() {
            guard let id else { continue }
            let delta = geometry.offset(slot: index - 1, progress: pager.progress)
            let target: UIView = live[key(id)] ?? previews[index]
            target.transform = CGAffineTransform(translationX: delta, y: 0)
        }
    }

    func finishTracking() {
        tracking = false
        if needsTrim { trimForPressure() }
        for case let id? in slots {
            live[key(id)]?.isHidden = id != active?.tab
            live[key(id)]?.transform = .identity
        }
        current?.transform = .identity
        current?.isHidden = false
        for page in live.values { page.flushPublication() }
        slots.removeAll()
        for preview in previews {
            preview.isHidden = true
            preview.image = nil
        }
    }

    @discardableResult
    func checkpoint(_ page: Surface, disposing: Bool = false) async -> Bool {
        let store = self.store
        let view = page.web
        let revision = page.revision
        let token = page.token
        func valid() -> Bool {
            !closed && self.store === store && !Task.isCancelled && live[page.key] === page && page.token == token
                && page.revision == revision
                && !view.isLoading && !tracking && (deadline.map { .now < $0 } ?? true)
        }
        guard valid(), !view.bounds.isEmpty else { return false }
        let url = view.url
        let offset = view.scrollView.contentOffset
        let config = WKSnapshotConfiguration()
        config.rect = view.bounds
        config.afterScreenUpdates = false
        config.snapshotWidth = NSNumber(value: min(720, view.bounds.width))
        do {
            let image = try await view.takeSnapshot(configuration: config)
            guard valid(), url == view.url, view.scrollView.contentOffset == offset else { return false }
            // A preview is useful even for a new tab or an incomplete history.
            page.preview = image
            guard let url, url == page.lastURL, host?.project == nil,
                let history = page.history.snapshot(
                    in: view, offset: offset, skipWelcome: page.startedWithWelcome),
                history.isRestorable
            else { return false }
            // Only eviction publishes syncable history. Routine captures are device-local.
            if disposing && page.eligibleForPersistence {
                guard try await store.saveHistory(history, for: token), valid() else { return false }
            }
            let state = page.history.portable ? nil : view.interactionState as? Data
            var native: WebKitCheckpoint?
            if let state, !state.isEmpty {
                if page.eligibleForPersistence {
                    guard let bytes = await Self.encode(image), valid() else { return false }
                    native = WebKitCheckpoint(url: url.absoluteString, state: state, snapshot: bytes)
                }
                checkpoints[page.key] = Checkpoint(url: url, state: state, image: image, offset: offset)
            } else {
                checkpoints[page.key] = nil
            }
            guard try await store.saveLocalCheckpoint(history, native: native, for: token), valid() else {
                return false
            }
            page.dirty = false
            return true
        } catch { return false }
    }

    @concurrent private static func encode(_ image: UIImage) async -> Data? {
        image.jpegData(compressionQuality: 0.82)
    }

    private func policyTick() async {
        guard !closed, !tracking, deadline == nil, pressureTask == nil, host?.isBackground == false else { return }
        do {
            let changes = try await store.evaluateMemoryPolicyTick(
                nowUnixMs: Int64(Date.now.timeIntervalSince1970 * 1000))
            for change in changes {
                if let page = live[key(change.tabId)] { await apply(change.tier, to: page) }
            }
        } catch { if !Task.isCancelled { host?.report(error) } }
    }

    func suspend(_ tab: String) async {
        if let page = live[key(tab)] { await apply(.suspended, to: page) }
    }

    // Release image buffers synchronously. Two workers save only portable
    // history, never starting a new snapshot or retaining a queue of views.
    func trimForPressure() {
        guard !closed else { return }
        checkpoints.removeAll()
        for page in live.values {
            page.capture?.cancel()
            page.preview = nil
        }
        needsTrim = tracking || deadline != nil
        guard !needsTrim, pressureTask == nil else { return }
        let candidates = recent.reversed().filter { $0 != active && live[$0] != nil }
        pressureTask = Task { [weak self] in
            guard let self else { return }
            defer { pressureTask = nil }
            let limit = ContinuousClock.now.advanced(by: .milliseconds(120))
            let workers = (0..<2).map { lane in
                Task { @MainActor in
                    for index in stride(from: lane, to: candidates.count, by: 2) {
                        guard !Task.isCancelled, !closed, !tracking, .now < limit else { return }
                        if let page = live[candidates[index]] { await apply(.disposed, to: page, until: limit) }
                    }
                }
            }
            defer { workers.forEach { $0.cancel() } }
            try? await Task.sleep(until: limit, clock: .continuous)
        }
    }

    private func apply(_ tier: TabMemoryTier, to page: Surface, until limit: ContinuousClock.Instant? = nil) async
    {
        let id = page.key
        func protected() -> Bool {
            closed || active == id || live[id] !== page || tracking || deadline != nil
                || Task.isCancelled || (limit.map { .now >= $0 } ?? false)
                || page.signals.isAudible || page.web.isLoading
                || store.model?.tabs.first(where: { $0.id == id.tab })?.isAudible != false
        }
        guard !protected(), transitioning.insert(id).inserted else { return }
        defer { transitioning.remove(id) }
        guard await page.web.requestMediaPlaybackState() != .playing, !protected() else { return }
        switch tier {
        case .active: return
        case .suspended:
            guard !page.suspended else { return }
            page.suspended = true
            await page.web.setAllMediaPlaybackSuspended(true)
            guard !protected(), page.suspended else { return }
        case .disposed:
            if limit != nil {
                let revision = page.revision
                if page.dirty && page.web.url?.isWebPage == true {
                    guard host?.project == nil,
                        let history = page.history.snapshot(
                            in: page.web, offset: page.web.scrollView.contentOffset,
                            skipWelcome: page.startedWithWelcome),
                        (try? await store.saveLocalCheckpoint(history, native: nil, for: page.token)) == true,
                        revision == page.revision, !protected()
                    else { return }
                }
            } else {
                guard await checkpoint(page, disposing: true), !protected(), await page.web.requestMediaPlaybackState() != .playing,
                    !protected(), !page.dirty
                else { return }
            }
            remove(id)
        }
        acknowledge(id, tier)
    }

    private func acknowledge(_ id: SurfaceKey, _ tier: TabMemoryTier) {
        Task { [weak self] in
            guard let self, (tier == .active) == (id == active) else { return }
            try? await store.send(.setTabMemoryTier(id: id.tab, tier: tier))
        }
    }

    private func remove(_ id: SurfaceKey) {
        if active == id { active = nil }
        live.removeValue(forKey: id)?.teardown()
        extensions.unbind(id.tab)
    }

    func background(until end: ContinuousClock.Instant) {
        guard !closed, shutdown == nil else { return }
        pressureTask?.cancel()
        deadline = end
        for page in live.values { page.capture?.cancel() }
        // In-memory private and standalone sessions must survive a foreground round trip.
        guard profile.database != nil else { return }
        let pending = live.values.filter { $0.dirty && $0.eligibleForPersistence && $0.lastURL != nil }
        let (events, sink) = AsyncStream<Void>.makeStream()
        for page in pending {
            backgroundTasks.append(
                Task { [weak self, weak page] in
                    defer { sink.yield(()) }
                    if let page { await self?.checkpoint(page) }
                })
        }
        // A cancelled WebKit snapshot may never call back. Race all captures against
        // one cutoff and reserve the rest of the same 500 ms budget for SQLite.
        let cutoff = Task {
            try? await Task.sleep(until: end.advanced(by: .milliseconds(-100)), clock: .continuous)
            sink.finish()
        }
        shutdown = Task {
            var remaining = pending.count
            if remaining > 0 {
                for await _ in events {
                    remaining -= 1
                    if remaining == 0 { break }
                }
            }
            cutoff.cancel()
            backgroundTasks.forEach { $0.cancel() }
            backgroundTasks.removeAll()
            deadline = .now
            let ms = ContinuousClock.now.duration(to: end).components.attoseconds / 1_000_000_000_000_000
            return await session.release(self, timeoutMs: UInt64(clamping: ms))
        }
    }

    func foreground() async {
        if let shutdown {
            _ = await shutdown.value
            guard !closed, host?.isBackground == false else { return }
            self.shutdown = nil
            session = ProfileSession.acquire(profile, owner: self)
            for page in live.values { page.token = store.beginNavigation(tabId: page.key.tab) }
        }
        deadline = nil
        if needsTrim { trimForPressure() }
    }

    func close() {
        guard !closed else { return }
        closed = true
        policy?.cancel()
        pressureTask?.cancel()
        backgroundTasks.forEach { $0.cancel() }
        finishTracking()
        for id in live.keys { remove(id) }
        extensions.close()
        checkpoints.removeAll()
        if shutdown == nil { shutdown = Task { await session.release(self) } }
    }
}
