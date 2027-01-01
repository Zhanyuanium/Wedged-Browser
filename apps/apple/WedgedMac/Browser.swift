import SwiftUI
import UniformTypeIdentifiers
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

final class Stage: NSView {
  override var isFlipped: Bool { true }
  // Keep the corner independent of WebKit's and SwiftUI's tracking areas.
  // Neither the activation area nor the exit boundary moves with the island.
  static let corner = CGRect(x: 0, y: 0, width: 210, height: 36)
  private var tracking: NSTrackingArea?
  override func updateTrackingAreas() {
    super.updateTrackingAreas()
    guard tracking == nil else { return }
    let area = NSTrackingArea(
      rect: .zero, options: [.activeAlways, .mouseMoved, .mouseEnteredAndExited, .inVisibleRect], owner: self)
    let corner = NSTrackingArea(
      rect: Self.corner, options: [.activeAlways, .mouseEnteredAndExited], owner: self)
    addTrackingArea(area)
    addTrackingArea(corner)
    tracking = area
  }

  override func mouseEntered(with event: NSEvent) {
    (window as? BrowserWindow)?.browser?.input.hover(at: convert(event.locationInWindow, from: nil))
  }

  override func mouseExited(with event: NSEvent) {
    let point = event.trackingArea === tracking ? nil : convert(event.locationInWindow, from: nil)
    (window as? BrowserWindow)?.browser?.input.hover(at: point)
  }
}

@MainActor
final class Browser: NSWindowController, NSWindowDelegate {
  let c = Chrome()
  let stage = Stage()
  private let lights = NSStackView()
  private let appControls = NSStackView()
  private let appName = NSTextField(labelWithString: "")
  let store: BrowserStore
  let profile: Profile
  lazy var pool = SurfacePool(profile: profile, store: store)
  lazy var input = Input(self)
  private var overlay: ChromeHost?
  private(set) var closed = false
  private var ready = false
  var pendingDocument: URL?
  var standalone: Bool { c.standalone }

  private let initialURL: URL?

  init(
    store: BrowserStore, start: URL? = nil, profile: Profile = .primary, standalone: Bool = false,
    document: URL? = nil
  ) {
    self.profile = profile
    self.store = store
    initialURL = start
    pendingDocument = document
    let window = BrowserWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1100, height: 740),
      styleMask: [.titled, .fullSizeContentView, .resizable, .closable, .miniaturizable],
      backing: .buffered, defer: false)
    super.init(window: window)
    c.standalone = standalone
    c.owner = self
    c.ui.actions = self
    c.ui.touch = false
    window.titleVisibility = .hidden
    window.titlebarAppearsTransparent = true
    window.titlebarSeparatorStyle = .none
    window.isMovableByWindowBackground = false
    window.isMovable = false
    for kind in [NSWindow.ButtonType.closeButton, .miniaturizeButton, .zoomButton] {
      window.standardWindowButton(kind)?.isHidden = true
    }
    window.isReleasedWhenClosed = false
    window.minSize = .init(width: 350, height: 360)
    window.title = standalone ? Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "Wedged" : "Wedged"
    window.acceptsMouseMovedEvents = true
    window.contentView = stage
    window.delegate = self
    window.center()
    window.makeKeyAndOrderFront(nil)
    Task { [weak self] in
      await Task.yield()
      self?.start()
    }
  }
  required init?(coder: NSCoder) { fatalError() }

  private func start() {
    guard !closed else { return }
    let host = ChromeHost(rootView: ChromeOverlay(c: c))
    host.sizingOptions = []
    overlay = host
    host.safeAreaRegions = []
    stage.addSubview(pool)
    stage.addSubview(host)
    lights.spacing = 7
    for kind in [NSWindow.ButtonType.closeButton, .miniaturizeButton, .zoomButton] {
      if let button = NSWindow.standardWindowButton(
        kind, for: [.titled, .closable, .miniaturizable, .resizable])
      {
        button.target = window
        switch kind {
        case .closeButton: button.action = #selector(NSWindow.performClose(_:))
        case .miniaturizeButton: button.action = #selector(NSWindow.performMiniaturize(_:))
        default: button.action = #selector(NSWindow.performZoom(_:))
        }
        lights.addArrangedSubview(button)
      }
    }
    stage.addSubview(lights)
    if standalone {
      appControls.distribution = .fill
      appControls.spacing = 4
      appName.lineBreakMode = .byTruncatingTail
      appName.setContentHuggingPriority(.defaultLow, for: .horizontal)
      appName.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
      appControls.addArrangedSubview(appName)
      for (symbol, action) in [("chevron.backward", #selector(appBack)), ("arrow.clockwise", #selector(appReload))] {
        let button = NSButton(image: NSImage(systemSymbolName: symbol, accessibilityDescription: nil)!,
                              target: self, action: action)
        button.isBordered = false
        button.imagePosition = .imageOnly
        button.contentTintColor = .labelColor
        button.heightAnchor.constraint(equalToConstant: 32).isActive = true
        button.widthAnchor.constraint(equalToConstant: 36).isActive = true
        appControls.addArrangedSubview(button)
      }
      stage.addSubview(appControls)
    }
    input.installTouch()
    let workspace = NSWorkspace.shared.notificationCenter
    workspace.addObserver(self, selector: #selector(sleeping), name: NSWorkspace.willSleepNotification, object: nil)
    workspace.addObserver(self, selector: #selector(awoke), name: NSWorkspace.didWakeNotification, object: nil)
    pool.onChange = { [weak self] in self?.refresh() }
    pool.onOpen = { [weak self] url in self?.openPage(url) }
    pool.onScroll = { [weak self] in self?.input.wake() }
    pool.report = { [weak self] in self?.report($0) }
    NotificationCenter.default.addObserver(self, selector: #selector(languageChanged),
      name: NSLocale.currentLocaleDidChangeNotification, object: nil)
    ready = true
    (window as? BrowserWindow)?.browser = self
    layout()
    Task {
      do {
        try await store.localize()
        if initialURL != nil || pendingDocument != nil || store.model?.activeTabId == nil {
          try await store.send(
            .openTab(
              url: initialURL?.absoluteString ?? "about:blank", spaceId: nil,
              parentTabId: nil, activate: true, pinned: false))
        }
        guard !closed else { return }
        do { try await pool.reloadRules() } catch { report(error) }
        refresh()
      } catch { report(error) }
    }
  }

  @objc private func languageChanged() {
    Task {
      do {
        try await store.localize()
        pool.current?.localizeWelcome()
        refresh()
      } catch { report(error) }
    }
  }

  func layout() {
    guard ready, !closed else { return }
    c.bounds = stage.bounds
    placeLights()
    if c.sidebar {
      c.drawer = .init()
      if c.pager == nil && pool.tracking { pool.endTracking() }
    }
    overlay?.frame = stage.bounds
    clearance()
    let right = c.wide ? c.tools.width : 0
    pool.frame = CGRect(
      x: 0, y: 0, width: max(1, stage.bounds.width - right),
      height: stage.bounds.height)
    pool.layoutSubtreeIfNeeded()
    if c.pager == nil { pool.current?.frame = pool.bounds }
  }

  @objc private func appBack() { go(-1) }
  @objc private func appReload() { pool.current?.web.reload() }

  func islandButton(at point: CGPoint) -> NSButton? {
    for group in [lights, appControls] where !group.isHidden {
      for case let button as NSButton in group.arrangedSubviews where button.isEnabled {
        if button.bounds.insetBy(dx: -3, dy: -6).contains(button.convert(point, from: stage)) { return button }
      }
    }
    return nil
  }

  func placeLights() {
    let r = c.buttonRect
    let size = lights.frame.isEmpty ? lights.fittingSize : lights.frame.size
    lights.frame = CGRect(x: r.midX - size.width / 2, y: r.midY - size.height / 2,
                          width: size.width, height: size.height)
    lights.isHidden = !c.islandVisible
    lights.alphaValue = c.ui.layout.permanentControls ? 1 - c.ui.layout.minimized : 1
    if standalone {
      let frame = c.ui.layout.windowIsland
      let x = c.ui.layout.islandHandle.maxX + 8
      appControls.frame = CGRect(x: x, y: frame.minY, width: max(1, frame.maxX - x - 8), height: frame.height)
      appControls.isHidden = lights.isHidden
      let name = window?.title ?? label
      if appName.stringValue != name { appName.stringValue = name }
      let buttons = appControls.arrangedSubviews.compactMap { $0 as? NSButton }
      buttons.first?.isEnabled = !history.isEmpty
      buttons.first?.setAccessibilityLabel(chromeText("nav.back"))
      buttons.last?.setAccessibilityLabel(chromeText("nav.reload"))
    }
  }

  func clearance() {
    guard !c.resizing, !pool.tracking, !c.drawer.tracking, !c.drawer.flying, let surface = pool.current else { return }
    let layout = c.ui.layout
    let top: CGFloat = standalone || c.sidebar ? 0 : layout.webTop
    let bottom: CGFloat = standalone || c.sidebar ? 0 : layout.webBottom
    surface.setClearance(NSEdgeInsets(top: top, left: c.inset, bottom: bottom, right: 0),
                         dividerEnd: c.sidebar ? c.divider.maxX : 0)
  }

  @objc private func sleeping() {
    input.interrupt()
    pool.pause()
  }

  @objc private func awoke() {
    input.interrupt()
    pool.resume()
    refresh()
  }

  func windowDidResize(_ notification: Notification) { layout() }
  func windowDidResignKey(_ notification: Notification) {
    guard ready else { return }
    input.finish()
    if c.controls { c.controls = false }
  }
  func windowWillClose(_ notification: Notification) {
    WedgedMacApp.shared?.willClose(self)
  }
  func prepareToClose() {
    closed = true
    NotificationCenter.default.removeObserver(self)
    NSWorkspace.shared.notificationCenter.removeObserver(self)
    (window as? BrowserWindow)?.browser = nil
    if ready {
      input.close()
      c.pane?.detach()
      pool.prepareToClose()
    }
  }
  func shutdown() {
    if ready { pool.close() }
    c.owner = nil
  }

  func ensureActiveTab() async throws {
    if !closed, store.model?.activeTabId == nil {
      try await store.send(
        .openTab(url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false))
    }
  }

  func send(_ command: BrowserCommand, completion: (() -> Void)? = nil) {
    Task { [weak self, store] in
      guard self?.closed == false else { return }
      do {
        try await store.send(command)
        guard let self, !closed else { return }
        try await ensureActiveTab()
        refresh()
        switch command {
        case .updateSetting(let key, _) where AddressPreference(rawValue: key) != nil || SettingDescriptor.isMemoryDelay(key):
          try await store.getSettings()
          placeLights()
          clearance()
        case .toggleSiteAllowlist, .setAdblockEnabled, .updateSetting:
          try await store.getSettings()
          placeLights()
          clearance()
          try await pool.reloadRules()
          if !store.sidebarCollapsible {
            c.collapsed = false
            layout()
          }
        default: break
        }
        completion?()
      } catch {
        self?.report(error)
        self?.refresh()
      }
    }
  }

  func refresh() {
    guard ready, !closed, !pool.tracking, let model = store.model else { return }
    if model.activeTabId != c.model?.activeTabId { closeInspector() }
    c.model = model
    pool.reconcile(model)
    placeLights()
    clearance()
    loadPendingDocument()
    if !c.focused && c.pager == nil { c.text = label }
    input.wake()
  }
  var label: String {
    let tab = c.model?.selected
    if let url = pool.current?.web.url, url.isFileURL { return url.lastPathComponent }
    return URL.web(tab?.url)?.host ?? tab?.title ?? "Wedged"
  }
  func report(_ error: Error) {
    guard !closed else { return }
    c.banner = error.localizedDescription
  }

  func toggleSidebar() {
    guard store.sidebarCollapsible else { return }
    c.collapsed.toggle()
    c.controls = false
    layout()
  }
  func dismissDrawer() { input.setDrawer(false) }
  func openPage(_ url: URL) {
    if standalone {
      WedgedMacApp.shared?.openBrowser(url)
      return
    }
    send(
      .openTab(
        url: url.absoluteString, spaceId: nil, parentTabId: nil, activate: true, pinned: false))
  }
  func closeTab(_ id: String) {
    if standalone || store.model?.tabs.count == 1 {
      window?.close()
    } else {
      send(.closeTab(id))
    }
  }
  func newSpace() {
    let number = (c.model?.spaces.count ?? 0) + 1
    send(.createSpace(name: chromeText("space.new") + " \(number)", iconGlyph: "circle", accentHex: "#458582"))
  }

  func handle(_ intent: AddressIntent) {
    guard !standalone else { return }
    switch intent {
    case .focus:
      guard !c.focused else { return }
      c.scroll = .init()
      if c.pager == nil && pool.tracking { pool.endTracking() }
      c.focused = true
      placeLights()
      if let url = pool.current?.web.url, url.isFileURL {
        c.text = url.absoluteString
      } else {
        c.text = URL.web(c.model?.selected?.url)?.absoluteString ?? ""
      }
      query(c.text)
      DispatchQueue.main.async { [weak self] in
        (self?.window?.firstResponder as? NSTextView)?.selectAll(nil)
      }
    case .dismiss:
      store.dismissSuggestions()
      c.suggestions = []
      c.focused = false
      placeLights()
      c.text = label
    case .edit(let text):
      c.text = text
      query(text)
    case .submit(let text):
      guard let url = URL.address(text, search: store.searchTemplate) else { return }
      handle(.dismiss)
      dismissDrawer()
      if url.isFileURL {
        WedgedMacApp.shared?.openDocument(url, privately: profile.isPrivate)
      } else if pool.current == nil {
        openPage(url)
      } else {
        pool.current?.recovery.load(url)
      }
    case .choose(let item):
      if let id = item.tabId {
        handle(.dismiss)
        send(.activateTab(id))
      } else {
        handle(.submit(item.urlOrAction))
      }
    case .closeList: dismissDrawer()
    case .tabs:
      if c.drawer.open { dismissDrawer() }
      else if c.wide { toggleSidebar() } else { input.setDrawer(true) }
    case .newTab:
      dismissDrawer()
      send(
        .openTab(url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false)
      ) {
        [weak self] in self?.handle(.focus)
      }
    case .reload: pool.current?.web.reload()
    case .restore:
      pool.current?.scroll = .init()
      c.scroll = .init()
      clearance()
    }
  }
  private func query(_ text: String) {
    Task { [weak self, store] in
      do {
        try await store.queryOmniBar(text)
        if self?.c.text == text && self?.c.focused == true {
          self?.c.suggestions = store.suggestions
        }
      } catch { self?.report(error) }
    }
  }

  func findText() {
    guard let window, let web = pool.current?.web else { return }
    let prompt = NSAlert()
    prompt.messageText = chromeText("page.find")
    let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 280, height: 24))
    prompt.accessoryView = field
    prompt.addButton(withTitle: chromeText("page.find"))
    prompt.addButton(withTitle: chromeText("common.cancel"))
    prompt.window.initialFirstResponder = field
    prompt.beginSheetModal(for: window) { [weak self] result in
      if result == .alertFirstButtonReturn && !field.stringValue.isEmpty {
        web.find(field.stringValue) { match in
          if !match.matchFound { self?.c.banner = chromeText("find.noMatches") }
        }
      }
    }
  }

  @objc func showSettings() { c.settingsVisible = true }

  func perform(_ action: TabAction) {
    switch action {
    case .command(let command): send(command)
    case .close(let id): closeTab(id)
    case .suspend(let id): pool.suspend(id)
    case .inspect(let id):
      dismissDrawer()
      send(.activateTab(id)) { [weak self] in self?.inspect() }
    }
  }

  @objc func toggleBlocking() { send(.setAdblockEnabled(!pool.blocker.enabled)) }
  @objc func toggleHost() {
    if let host = pool.current?.web.url?.host { send(.toggleSiteAllowlist(host: host)) }
  }
  @objc func extensionAction(_ item: NSMenuItem) {
    if let id = item.representedObject as? String { pool.extensions.perform(id) }
  }
  @objc func loadExtension() {
    guard let window else { return }
    let panel = NSOpenPanel()
    panel.allowedContentTypes = [.init(filenameExtension: "appex") ?? .bundle]
    panel.beginSheetModal(for: window) { [weak self] result in
      guard result == .OK, let self, let url = panel.url else { return }
      Task {
        do { try await pool.extensions.loadNative(url) } catch { report(error) }
      }
    }
  }
  @objc func importRules() {
    guard let window else { return }
    let panel = NSOpenPanel()
    panel.allowedContentTypes = [.plainText, .init(filenameExtension: "adblock") ?? .text]
    panel.beginSheetModal(for: window) { [weak self] response in
      guard response == .OK, let url = panel.url, let self else { return }
      Task {
        do {
          let granted = url.startAccessingSecurityScopedResource()
          defer { if granted { url.stopAccessingSecurityScopedResource() } }
          let rules = try await Task.detached { try String(contentsOf: url, encoding: .utf8) }.value
          try await store.importCustomFilterList(name: url.lastPathComponent, rawRules: rules)
          refresh()
          clearance()
          try await pool.reloadRules()
          pool.current?.web.reload()
        } catch { report(error) }
      }
    }
  }

  @objc func inspect() {
    guard let web = pool.current?.web else { return }
    #if DIRECT_DIST
      // Opening the native frontend is asynchronous. Never start a second
      // inspector based on a timeout or on the visibility of the first frame.
      if !NativeInspector.show(web, detached: false) { report(URLError(.resourceUnavailable)) }
    #else
      if c.pane != nil {
        closeInspector()
        return
      }
      do {
        let session = InspectorSession()
        try session.attach(web)
        c.pane = session
        layout()
      } catch { report(error) }
    #endif
  }
  func closeInspector() {
    guard let inspector = c.pane else { return }
    inspector.detach()
    c.pane = nil
    layout()
  }

  func manifest() async throws -> WebAppManifest {
    guard let web = pool.current?.web, let url = URL.web(web.url?.absoluteString),
      !profile.isPrivate
    else { throw URLError(.badURL) }
    let result = try await store.manifest(in: web)
    guard web === pool.current?.web, web.url == url, !closed else { throw CancellationError() }
    return result
  }

  func register(_ manifest: WebAppManifest) async throws -> PwaAppInfo {
    guard let root = profile.database?.deletingLastPathComponent() else { throw URLError(.badURL) }
    let record = try await store.preparePwaInstallForPlatform(
      candidate: manifest, iconsRootDir: root.appending(path: "Icons").path, platform: .macos)
    refresh()
    return record
  }

  @objc func webApp() {
    Task {
      do {
        let candidate = try await manifest()
        let app = try await register(candidate)
        guard !closed, let url = URL.web(app.startUrl) else { return }
        WedgedMacApp.shared?.open(start: url, standalone: true).window?.title = app.name
      } catch { report(error) }
    }
  }
}

extension Browser: PanelActions {
  func select(_ tab: String) {
    dismissDrawer()
    send(.activateTab(tab))
  }
  func switchSpace(_ id: String) { send(.switchSpace(id)) }
  func go(_ delta: Int) { if let p = pool.current { p.history.move(delta, in: p.web) } }
  var history: [NavigationHistoryEntry] { pool.current.map { $0.history.backEntries(in: $0.web) } ?? [] }
}
