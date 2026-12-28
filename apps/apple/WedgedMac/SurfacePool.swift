import WebKit
import WedgedContentBlocking
import WedgedCoreBridge
import WedgedMotion

final class SurfacePool: NSView {
  override var isFlipped: Bool { true }
  let profile: Profile
  let store: BrowserStore
  let dataStore: WKWebsiteDataStore
  lazy var extensions = Extensions(anchor: self, profile: profile, dataStore: dataStore)
  lazy var blocker = ContentBlocker(profileID: String(describing: profile))
  private var surfaces: [SurfaceKey: Surface] = [:]
  // These checkpoints belong only to the in-memory fixture, never to a persistent engine.
  private var checkpoints: [SurfaceKey: Checkpoint] = [:]
  private let previews = [Preview(), Preview()]
  private(set) var current: Surface?
  private var protected = Set<String>()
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
        self?.fixtureTick()
      }
    }
  }
  required init?(coder: NSCoder) { fatalError() }

  func key(_ tab: String) -> SurfaceKey { .init(profile: profile, tab: tab) }
  func reconcile(_ model: BrowserViewModel, tracking: Bool) {
    guard !closed else { return }
    let tabs = model.tabs
    let ids = Set(tabs.map(\.id))
    for (key, surface) in surfaces where !ids.contains(key.tab) {
      surface.close()
      surfaces[key] = nil
    }
    checkpoints = checkpoints.filter { ids.contains($0.key.tab) }
    if !tracking {
      if current?.key.tab != model.activeTabId || !protected.isEmpty { present(model.selected) }
      if let selected = model.selected, selected.memoryTier != .active {
        acknowledge(selected.id, .active)
      }
    }
    extensions.update(tabs: tabs, active: model.activeTabId) { surfaces[key($0)]?.web }
    extensions.reconcile(model.extensions) { [weak self] in self?.report?($0) }
    if blocker.enabled != model.adblock.enabled { blocker.setEnabled(model.adblock.enabled) }
    if let host = URL.web(model.selected?.url)?.host,
      model.adblock.currentSiteAllowlisted != blocker.allowlist.contains(host)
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
    surface.frame = bounds
    surface.onChange = onChange
    surface.report = report
    surface.onOpen = onOpen
    surface.onScroll = { [weak self, weak surface] in
      if self?.current === surface { self?.onScroll?() }
    }
    addSubview(surface, positioned: .below, relativeTo: previews.first)
    surface.layoutSubtreeIfNeeded()
    surface.hydrate(tab, checkpoint: checkpoints.removeValue(forKey: id))
    return surface
  }

  func present(_ tab: TabNodeSnapshot?) {
    let next = tab.map(obtain)
    if current !== next {
      current?.refreshImage(immediate: true)
      current?.idleSince = .now
      current = next
      if let next, next.tier == .suspended {
        next.tier = .active
        next.web.setAllMediaPlaybackSuspended(false, completionHandler: nil)
      }
    }
    protected.removeAll()
    for surface in surfaces.values { surface.isHidden = surface !== next }
    for preview in previews {
      preview.isHidden = true
      preview.image = nil
    }
    next?.frame = bounds
  }

  func pan(_ pager: Pager, tabs: [TabNodeSnapshot]) {
    guard let tab = tabs.first(where: { $0.id == pager.current }) else { return }
    if current?.key.tab != tab.id { present(tab) }
    protected = Set([pager.previous, pager.current, pager.next].compactMap { $0 })
    current?.setFrameOrigin(.init(x: geometry.offset(slot: 0, progress: pager.progress), y: 0))
    for (i, neighbor) in [pager.previous, pager.next].enumerated() {
      let preview = previews[i]
      guard let neighbor else {
        preview.isHidden = true
        continue
      }
      let id = key(neighbor)
      let rect = bounds.offsetBy(
        dx: geometry.offset(slot: i == 0 ? -1 : 1, progress: pager.progress), dy: 0)
      let image = surfaces[id]?.image ?? checkpoints[id]?.image
      if let image {
        if preview.image !== image { preview.image = image }
        preview.frame = rect
        preview.isHidden = false
        surfaces[id]?.isHidden = true
      } else if let node = tabs.first(where: { $0.id == neighbor }) {
        let live = obtain(node)
        live.frame = rect
        live.isHidden = false
        preview.isHidden = true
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

  // The scaffold has no evaluate_memory_policy_tick export.
  private func fixtureTick() {
    for surface in surfaces.values where !surface.transitioning && surface !== current {
      let idle = surface.idleSince.duration(to: .now)
      if idle >= .seconds(600) {
        apply(.disposed, to: surface)
      } else if idle >= .seconds(90), surface.tier == .active {
        apply(.suspended, to: surface)
      }
    }
  }

  func apply(_ tier: TabMemoryTier, to surface: Surface) {
    let id = surface.key
    func eligible() -> Bool {
      !closed && surfaces[id] === surface && current !== surface && !protected.contains(id.tab)
        && store.model?.activeTabId != id.tab && !surface.web.isLoading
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
          checkpoints[id] = saved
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

  func close() {
    closed = true
    policy?.cancel()
    extensions.close()
    current = nil
    for surface in surfaces.values { surface.close() }
    surfaces.removeAll()
    checkpoints.removeAll()
  }
}
