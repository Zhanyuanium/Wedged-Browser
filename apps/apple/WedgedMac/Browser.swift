import SwiftUI
import UniformTypeIdentifiers
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

final class Stage: NSView {
  override var isFlipped: Bool { true }
  // Keep the top activation strip independent of WebKit's and SwiftUI's tracking areas.
  // Width dynamically spans the active sidebar or standalone/floating window island.
  static let corner = CGRect(x: 0, y: 0, width: 220, height: 36)
  private var tracking: NSTrackingArea?
  private var cornerTracking: NSTrackingArea?

  func cornerRect(for chrome: Chrome?) -> CGRect {
    guard let chrome else { return Self.corner }
    let g = chrome.ui.layout
    let span = chrome.sidebar ? g.panel.maxX : g.windowIsland.maxX + 18
    return CGRect(x: 0, y: 0, width: max(Self.corner.width, min(bounds.width, span)), height: Self.corner.height)
  }

  override func updateTrackingAreas() {
    super.updateTrackingAreas()
    if let tracking { removeTrackingArea(tracking) }
    if let cornerTracking { removeTrackingArea(cornerTracking) }
    let browser = (window as? BrowserWindow)?.browser
    let area = NSTrackingArea(
      rect: .zero, options: [.activeAlways, .mouseMoved, .mouseEnteredAndExited, .inVisibleRect], owner: self)
    let corner = NSTrackingArea(
      rect: cornerRect(for: browser?.c), options: [.activeAlways, .mouseMoved, .mouseEnteredAndExited], owner: self)
    addTrackingArea(area)
    addTrackingArea(corner)
    tracking = area
    cornerTracking = corner
  }

  override func layout() {
    super.layout()
    (window as? BrowserWindow)?.browser?.placeLights()
  }

  override func mouseMoved(with event: NSEvent) {
    (window as? BrowserWindow)?.browser?.input.pointerHover(with: event)
  }

  override func mouseEntered(with event: NSEvent) {
    (window as? BrowserWindow)?.browser?.input.pointerHover(with: event)
  }

  override func mouseExited(with event: NSEvent) {
    let point = event.trackingArea === tracking ? nil : convert(event.locationInWindow, from: nil)
    (window as? BrowserWindow)?.browser?.input.pointerHover(at: point, event: event)
  }
}

@MainActor
final class Browser: NSWindowController, NSWindowDelegate {
  let c = Chrome()
  let stage = Stage()
  private let appControls = NSStackView()
  private let appName = NSTextField(labelWithString: "")
  private var placingLights = false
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

  var nativeButtons: [NSButton] {
    guard let window else { return [] }
    return [.closeButton, .miniaturizeButton, .zoomButton].compactMap { window.standardWindowButton($0) }
  }
  var titlebarView: NSView? { nativeButtons.first?.superview }
  var titlebarContainer: NSView? { titlebarView?.superview }

  var nativeLightsFrame: CGRect {
    let rects = nativeButtons.map { $0.convert($0.bounds, to: stage) }
    guard let first = rects.first else { return .zero }
    return rects.dropFirst().reduce(first) { $0.union($1) }
  }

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
    window.isReleasedWhenClosed = false
    window.minSize = .init(width: 350, height: 360)
    window.title = standalone ? Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "Wedged" : "Wedged"
    window.acceptsMouseMovedEvents = true
    window.contentView = stage
    titlebarContainer?.isHidden = true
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
    if let container = titlebarContainer {
      container.postsFrameChangedNotifications = true
      NotificationCenter.default.addObserver(
        self, selector: #selector(titlebarFrameChanged),
        name: NSView.frameDidChangeNotification, object: container)
    }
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
    stage.updateTrackingAreas()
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

  @objc private func titlebarFrameChanged() {
    guard ready, !closed, !placingLights else { return }
    placeLights()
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
    stage.updateTrackingAreas()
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

  func appControlButton(at point: CGPoint) -> NSButton? {
    guard standalone, !appControls.isHidden else { return nil }
    for case let button as NSButton in appControls.arrangedSubviews where button.isEnabled {
      if button.bounds.insetBy(dx: -3, dy: -6).contains(button.convert(point, from: stage)) { return button }
    }
    return nil
  }

  func islandButton(at point: CGPoint) -> NSButton? {
    if titlebarContainer?.isHidden == false {
      for button in nativeButtons where button.isEnabled && !button.isHidden {
        if button.bounds.insetBy(dx: -3, dy: -6).contains(button.convert(point, from: stage)) { return button }
      }
    }
    return appControlButton(at: point)
  }

  func hitsNativeStoplight(at stagePoint: CGPoint, windowPoint: CGPoint? = nil) -> Bool {
    guard c.islandVisible, !c.focused, titlebarContainer?.isHidden == false else { return false }
    if let theme = stage.superview {
      let target = windowPoint ?? stage.convert(stagePoint, to: nil)
      if let hit = theme.hitTest(target), hit !== theme, !hit.isDescendant(of: stage) {
        return true
      }
    }
    let rect = nativeLightsFrame
    return !rect.isEmpty && rect.insetBy(dx: -8, dy: -8).contains(stagePoint)
  }

  func hasActiveStoplightOverlay(at windowPoint: CGPoint) -> Bool {
    guard !(window?.childWindows ?? []).isEmpty else {
      guard let theme = stage.superview, let hit = theme.hitTest(windowPoint),
        hit !== theme, !hit.isDescendant(of: stage)
      else { return false }
      let stagePoint = stage.convert(windowPoint, from: nil)
      return !nativeLightsFrame.insetBy(dx: -4, dy: -4).contains(stagePoint)
    }
    return true
  }

  func cancelNativeStoplightRecognizers() {
    for recognizer in titlebarView?.gestureRecognizers ?? [] where recognizer.isEnabled {
      recognizer.isEnabled = false
      recognizer.isEnabled = true
    }
  }

  func placeLights() {
    guard let window else { return }
    let fullScreen = window.styleMask.contains(.fullScreen)
    let visible = fullScreen || c.islandVisible
    let alpha = fullScreen ? 1 : (c.ui.layout.permanentControls ? 1 - c.ui.layout.minimized : 1)
    if let container = titlebarContainer, let theme = container.superview {
      if !fullScreen, let first = nativeButtons.first {
        let union = nativeButtons.dropFirst().reduce(first.convert(first.bounds, to: container)) {
          $0.union($1.convert($1.bounds, to: container))
        }
        let r = c.buttonRect
        let target = stage.convert(CGPoint(x: r.midX, y: r.midY), to: theme)
        let origin = CGPoint(
          x: (target.x - union.midX).rounded(),
          y: (target.y - union.midY).rounded())
        if container.frame.origin != origin {
          placingLights = true
          container.setFrameOrigin(origin)
          placingLights = false
        }
      }
      if container.isHidden != !visible { container.isHidden = !visible }
      if container.alphaValue != alpha { container.alphaValue = alpha }
    }
    if standalone {
      let frame = c.ui.layout.windowIsland
      let x = c.ui.layout.islandHandle.maxX + 8
      appControls.frame = CGRect(x: x, y: frame.minY, width: max(1, frame.maxX - x - 8), height: frame.height)
      appControls.isHidden = !visible
      appControls.alphaValue = alpha
      let name = window.title.isEmpty ? label : window.title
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
    // Keep floating traffic lights visible while macOS presents a child
    // stoplight zoom overlay or tile menu attached to this window.
    if c.controls && (!NSApp.isActive || (window?.childWindows ?? []).isEmpty) && !input.stoplightRecentlyTouched {
      c.controls = false
    }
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
