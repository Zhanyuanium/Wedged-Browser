import WebKit
import WedgedContentBlocking
import WedgedCoreBridge
import WedgedMotion

final class SurfacePool: NSView {
  override var isFlipped: Bool { true }
  let profile: Profile
  let store: BrowserStore
  let dataStore: WKWebsiteDataStore
  lazy var extensions = makeExtensions()
  lazy var blocker = ContentBlocker(profileID: String(describing: profile))
  private var surfaces: [SurfaceKey: Surface] = [:]
  private var previewsByTab: [SurfaceKey: NSImage] = [:]
  private let motion: MotionFence
  private(set) var tracking = false
  private var slots: [String?] = []
  private let previews = [Preview(), Preview(), Preview()]
  private(set) var current: Surface?
  var onChange: (() -> Void)?
  var onScroll: (() -> Void)?
  var onOpen: ((URL) -> Void)?
  var report: ((Error) -> Void)?
  private var closed = false
  private var policy: Task<Void, Never>?
  var geometry: PageGeometry { .init(viewportWidth: max(1, bounds.width), gap: 12) }

  init(profile: Profile, store: BrowserStore) {
    self.profile = profile
    self.store = store
    motion = store.motion
    dataStore = profile.dataStore
    super.init(frame: .zero)
    wantsLayer = true
    clipsToBounds = true
    for preview in previews {
      addSubview(preview)
      preview.isHidden = true
    }
    policy = Task { [weak self] in
      while !Task.isCancelled {
        try? await Task.sleep(for: .seconds(15))
        guard !Task.isCancelled else { return }
        await self?.policyTick()
      }
    }
  }
  required init?(coder: NSCoder) { fatalError() }

  func key(_ tab: String) -> SurfaceKey { .init(profile: profile, tab: tab) }
  func reconcile(_ model: BrowserViewModel) {
    guard !closed, !tracking else { return }
    let tabs = model.tabs
    let ids = Set(tabs.map(\.id))
    for (key, surface) in surfaces where !ids.contains(key.tab) {
      surface.close()
      surfaces[key] = nil
    }
    previewsByTab = previewsByTab.filter { ids.contains($0.key.tab) }
    if current?.key.tab != model.activeTabId || !slots.isEmpty { present(model.selected) }
    for page in surfaces.values { page.flushPublication() }
    extensions.update(tabs: tabs, active: model.activeTabId) { surfaces[key($0)]?.web }
    #if DIRECT_DIST
      extensions.reconcile(model.extensions) { [weak self] in self?.report?($0) }
    #endif
    if blocker.enabled != model.adblock.enabled { blocker.setEnabled(model.adblock.enabled) }
    if let host = URL.web(model.selected?.url)?.host,
      model.adblock.currentSiteAllowlisted != blocker.allowlist.contains(host.lowercased())
    {
      blocker.setAllowlisted(model.adblock.currentSiteAllowlisted, host: host)
    }
  }

  private func obtain(_ tab: TabNodeSnapshot) -> Surface {
    let id = key(tab.id)
    if let existing = surfaces[id] { return existing }
    let surface = Surface(
      key: id, store: store, blocker: blocker, dataStore: dataStore, extensions: extensions)
    surfaces[id] = surface
    surface.isHidden = true
    surface.frame = bounds
    surface.onChange = onChange
    surface.report = report
    surface.onOpen = onOpen
    surface.onScroll = { [weak self, weak surface] in
      if self?.current === surface { self?.onScroll?() }
    }
    addSubview(surface, positioned: .below, relativeTo: previews.first)
    surface.layoutSubtreeIfNeeded()
    previewsByTab[id] = nil
    surface.hydrate(tab)
    return surface
  }

  private func present(_ tab: TabNodeSnapshot?) {
    let next = tab.map(obtain)
    if current !== next {
      current?.refreshImage()
      current = next
      if let next, next.tier == .suspended {
        next.tier = .active
        next.web.setAllMediaPlaybackSuspended(false, completionHandler: nil)
      }
    }
    next?.frame = bounds
    next?.isHidden = false
    slots.removeAll()
    for surface in surfaces.values where surface !== next { surface.isHidden = true }
    for preview in previews {
      preview.isHidden = true
      preview.image = nil
    }
  }

  func pause() {
    for page in surfaces.values { page.recovery.pause() }
  }

  func resume() {
    for page in surfaces.values { page.recovery.resume(visible: current === page) }
  }

  func beginTracking() {
    guard !tracking else { return }
    tracking = true
    motion.setTracking(true, owner: self)
    for page in surfaces.values { page.pauseCapture() }
  }

  func endTracking() {
    tracking = false
    motion.setTracking(false, owner: self)
  }

  // Slot ownership changes only at a re-grab. Keep all overlapping live views mounted.
  func pan(_ pager: Pager) {
    if slots.isEmpty || slots[1] != pager.current {
      let ids = pager.slots
      for case let id? in slots where !ids.contains(id) { surfaces[key(id)]?.isHidden = true }
      slots = ids
      for (i, id) in ids.enumerated() {
        let preview = previews[i]
        let page = id.flatMap { surfaces[key($0)] }
        page?.isHidden = false
        preview.image = id.flatMap { previewsByTab[key($0)] }
        preview.isHidden = id == nil || page != nil
      }
    }
    for (i, id) in slots.enumerated() {
      guard let id else { continue }
      let rect = bounds.offsetBy(dx: geometry.offset(slot: i - 1, progress: pager.progress), dy: 0)
      if let page = surfaces[key(id)] {
        page.setFrameOrigin(rect.origin)
      } else {
        previews[i].frame = rect
      }
    }
  }

  override func layout() {
    super.layout()
    for surface in surfaces.values where surface.frame.size != bounds.size {
      surface.setFrameSize(bounds.size)
    }
  }

  private func acknowledge(_ tab: String, _ tier: TabMemoryTier) {
    Task { [weak self, store] in
      do {
        try await store.send(.setTabMemoryTier(id: tab, tier: tier))
        self?.onChange?()
      } catch { self?.report?(error) }
    }
  }

  func reloadRules() async throws {
    try await blocker.sync(from: store)
  }

  private func policyTick() async {
    guard !tracking, !closed else { return }
    do {
      let changes = try await store.evaluateMemoryPolicyTick(
        nowUnixMs: Int64(Date.now.timeIntervalSince1970 * 1000))
      for change in changes {
        if let surface = surfaces[key(change.tabId)] { apply(change.tier, to: surface) }
      }
    } catch { report?(error) }
  }

  func suspend(_ id: String) {
    if let surface = surfaces[key(id)] { apply(.suspended, to: surface) }
  }

  func apply(_ tier: TabMemoryTier, to surface: Surface) {
    let id = surface.key
    func eligible() -> Bool {
      !closed && surfaces[id] === surface && current !== surface && !tracking
        && !surface.signals.isAudible && store.model?.activeTabId != id.tab
        && !surface.web.isLoading
        && store.model?.tabs.first(where: { $0.id == id.tab })?.isAudible == false
    }
    guard eligible(), !surface.transitioning else { return }
    surface.transitioning = true
    Task {
      defer { surface.transitioning = false }
      guard await surface.web.requestMediaPlaybackState() != .playing, eligible() else { return }
      switch tier {
      case .active: return
      case .suspended:
        await surface.web.setAllMediaPlaybackSuspended(true)
        guard eligible() else {
          await surface.web.setAllMediaPlaybackSuspended(false)
          return
        }
        surface.tier = .suspended
      case .disposed:
        do {
          guard let saved = try await surface.checkpoint(), eligible(),
            await surface.web.requestMediaPlaybackState() != .playing, eligible(),
            surface.web.url == saved.url
          else { return }
          previewsByTab[id] = saved.image
          extensions.unbind(id.tab)
          surface.close()
          surfaces[id] = nil
        } catch {
          report?(error)
          return
        }
      }
      acknowledge(id.tab, tier)
    }
  }

  func prepareToClose() {
    closed = true
    endTracking()
    policy?.cancel()
    for surface in surfaces.values { surface.pauseCapture() }
  }

  func close() {
    prepareToClose()
    extensions.close()
    current = nil
    for surface in surfaces.values { surface.close() }
    surfaces.removeAll()
    previewsByTab.removeAll()
  }
}
