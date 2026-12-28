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
    private var ruleGeneration = UUID()
    private var closed = false
    let dataStore: WKWebsiteDataStore
    let blocker: ContentBlocker
    let profile: Profile
    let extensions: Extensions
    private(set) var active: SurfaceID?
    private(set) var live: [SurfaceID: Surface] = [:]
    private var checkpoints: [SurfaceID: Checkpoint] = [:]
    private var previewIDs: [String] = []
    private var reboundSurface: Surface?
    private let previews = [Preview(), Preview(), Preview()]
    private var backgroundTasks: [Task<Void, Never>] = []
    private var deadline: ContinuousClock.Instant?
    private(set) var shutdown: Task<Bool, Never>?
    var tracking = false
    var keyboardAnimating = false {
        didSet { if !keyboardAnimating { live.values.forEach { $0.setNeedsLayout() } } }
    }
    var current: Surface? { active.flatMap { live[$0] } }

    init(profile: Profile) {
        self.profile = profile
        dataStore = profile.dataStore()
        blocker = ContentBlocker(profileID: String(describing: profile))
        extensions = Extensions(profile: profile)
        super.init(frame: .zero)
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

    func key(_ id: String) -> SurfaceID { .init(profile: profile, tab: id) }

    func reloadRules() async throws {
        let generation = UUID()
        ruleGeneration = generation
        let export = try await store.exportSafariContentBlockerBatches()
        guard !closed, generation == ruleGeneration else { return }
        if blocker.revision != export.revision {
            try await blocker.replace(revision: export.revision, batches: export.batches)
        }
        guard !closed, generation == ruleGeneration else { return }
        let hosts = Set(export.allowlist)
        for host in blocker.allowlist.subtracting(hosts) { blocker.setAllowlisted(false, host: host) }
        for host in hosts.subtracting(blocker.allowlist) { blocker.setAllowlisted(true, host: host) }
        blocker.setEnabled(export.enabled)
    }

    func reconcile(_ model: BrowserViewModel) {
        let ids = Set(model.tabs.map { key($0.id) })
        for id in live.keys where !ids.contains(id) { remove(id) }
        checkpoints = checkpoints.filter { ids.contains($0.key) }
        if let id = model.activeTabId { select(id, in: model) }
        extensions.sync(tabs: model.tabs, selected: model.activeTabId, pool: self)
        extensions.reconcile(model.extensions)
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
        let ids = [pager.previous, pager.current, pager.next]
        let rebound = ids.map { $0 ?? "" }
        if rebound != previewIDs {
            previewIDs = rebound
            // Re-grabs move the locally rebound live surface too. Keep the
            // original visible and mounted until the entire sequence ends.
            if reboundSurface !== current { reboundSurface?.isHidden = true }
            reboundSurface = live[key(pager.current)]
            reboundSurface?.isHidden = false
            for (index, id) in ids.enumerated() {
                let preview = previews[index]
                preview.image = id.flatMap { live[key($0)]?.preview ?? checkpoints[key($0)]?.image }
                preview.isHidden = id == nil || id == active?.tab || id == reboundSurface?.key.tab
            }
        }
        for index in ids.indices {
            let delta = geometry.offset(slot: index - 1, progress: pager.progress)
            let transform = CGAffineTransform(translationX: delta, y: 0)
            previews[index].transform = transform
            if ids[index] == active?.tab { current?.transform = transform }
            if ids[index] == reboundSurface?.key.tab { reboundSurface?.transform = transform }
        }
        if !ids.contains(active?.tab) {
            current?.transform = CGAffineTransform(translationX: -2 * geometry.stride, y: 0)
        }
    }

    func finishTracking() {
        tracking = false
        if reboundSurface !== current { reboundSurface?.isHidden = true }
        reboundSurface = nil
        current?.transform = .identity
        previewIDs = []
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
            let list = view.backForwardList
            guard let url, url.isWebPage, url == page.lastURL,
                let state = view.interactionState as? Data, !state.isEmpty,
                let item = list.currentItem, item.url == url
            else { return false }
            // WKWebView may include the synthetic welcome document. Never
            // persist it as a visited URL or drop real entries to fix a gap.
            var back = list.backList
            if page.startedWithWelcome && back.first?.url.absoluteString == "about:blank" { back.removeFirst() }
            let entries = (back + [item] + list.forwardList).map {
                NavigationHistoryEntry(url: $0.url.absoluteString, title: $0.title ?? "")
            }
            let history = NavigationHistorySnapshot(
                currentIndex: Int32(back.count), entries: entries,
                scrollX: offset.x, scrollY: offset.y)
            // Local project capabilities and private navigation never leave their session.
            guard history.isRestorable else { return false }
            if page.eligibleForPersistence {
                // Scrolling and previews only update device-local records. The navigation
                // history is syncable and is needed separately only for eviction.
                if disposing {
                    guard try await store.saveHistory(history, for: token), valid() else { return false }
                }
                guard let bytes = await Self.encode(image), valid() else { return false }
                let native = WebKitCheckpoint(url: url.absoluteString, state: state, snapshot: bytes)
                guard try await store.saveCheckpoint(native, for: token), valid() else { return false }
            }
            checkpoints[page.key] = Checkpoint(url: url, state: state, image: image, offset: offset)
            page.dirty = false
            return true
        } catch { return false }
    }

    @concurrent private static func encode(_ image: UIImage) async -> Data? {
        image.jpegData(compressionQuality: 0.82)
    }

    func trim(pressure: Bool) {
        guard !tracking, deadline == nil else { return }
        Task { [weak self] in
            guard let self else { return }
            do {
                if pressure {
                    for page in live.values { await apply(.disposed, to: page) }
                    return
                }
                let changes = try await store.evaluateMemoryPolicyTick(
                    nowUnixMs: Int64(Date.now.timeIntervalSince1970 * 1000))
                for change in changes where change.tier != .active {
                    if let page = live[key(change.tabId)] { await apply(change.tier, to: page) }
                }
            } catch { host?.report(error) }
        }
    }

    private func apply(_ tier: TabMemoryTier, to page: Surface) async {
        let id = page.key
        func protected() -> Bool {
            active == id || live[id] !== page || tracking || deadline != nil
                || store.model?.tabs.first(where: { $0.id == id.tab })?.isAudible != false
        }
        guard !protected(), await page.web.requestMediaPlaybackState() != .playing, !protected() else { return }
        switch tier {
        case .active: return
        case .suspended:
            guard !page.suspended else { return }
            page.suspended = true
            await page.web.setAllMediaPlaybackSuspended(true)
            guard !protected(), page.suspended else { return }
        case .disposed:
            guard await checkpoint(page, disposing: true), !protected(),
                await page.web.requestMediaPlaybackState() != .playing,
                !protected(), !page.dirty
            else { return }
            remove(id)
        }
        acknowledge(id, tier)
    }

    private func acknowledge(_ id: SurfaceID, _ tier: TabMemoryTier) {
        Task { [weak self] in
            guard let self, (tier == .active) == (id == active) else { return }
            try? await store.send(.setTabMemoryTier(id: id.tab, tier: tier))
        }
    }

    private func remove(_ id: SurfaceID) {
        if active == id { active = nil }
        live.removeValue(forKey: id)?.teardown()
        extensions.unbind(id.tab)
    }

    func background(until end: ContinuousClock.Instant) {
        guard !closed, shutdown == nil else { return }
        ruleGeneration = UUID()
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
    }

    func close() {
        guard !closed else { return }
        closed = true
        backgroundTasks.forEach { $0.cancel() }
        finishTracking()
        for id in live.keys { remove(id) }
        checkpoints.removeAll()
        if shutdown == nil { shutdown = Task { await session.release(self) } }
    }
}
