import SwiftUI
import UniformTypeIdentifiers
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

final class Stage: NSView {
  override var isFlipped: Bool { true }
  private var tracking: NSTrackingArea?
  override func updateTrackingAreas() {
    super.updateTrackingAreas()
    if let tracking { removeTrackingArea(tracking) }
    let area = NSTrackingArea(
      rect: .zero,
      options: [.activeInKeyWindow, .mouseMoved, .mouseEnteredAndExited, .inVisibleRect],
      owner: self)
    addTrackingArea(area)
    tracking = area
  }
}

@MainActor
final class Browser: NSWindowController, NSWindowDelegate {
  let c = Chrome()
  let stage = Stage()
  let store: BrowserStore
  let profile: Profile
  lazy var pool = SurfacePool(profile: profile, store: store)
  lazy var input = Input(self)
  private var overlay: ChromeHost?
  private(set) var closed = false
  private var ready = false
  var project: LocalProject?
  var pendingProject: (url: URL, file: URL?)?
  var onClose: ((Browser) -> Void)?
  var standalone: Bool { c.standalone }

  private let initialURL: URL?

  init(store: BrowserStore, start: URL? = nil, profile: Profile = .primary, standalone: Bool = false) {
    self.profile = profile
    self.store = store
    initialURL = start
    let window = BrowserWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1100, height: 740),
      styleMask: [.borderless, .resizable, .closable, .miniaturizable],
      backing: .buffered, defer: false)
    super.init(window: window)
    c.standalone = standalone
    c.owner = self
    window.isReleasedWhenClosed = false
    window.minSize = .init(width: 350, height: 360)
    window.title = "Wedged"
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
    stage.addSubview(pool)
    stage.addSubview(host)
    pool.onChange = { [weak self] in self?.refresh() }
    pool.onOpen = { [weak self] url in self?.openPage(url) }
    pool.onScroll = { [weak self] in self?.input.wake() }
    pool.report = { [weak self] in self?.report($0) }
    ready = true
    (window as? BrowserWindow)?.browser = self
    layout()
    Task {
      do {
        try await store.send(.refresh)
        if initialURL != nil || store.model?.activeTabId == nil {
          try await store.send(.openTab(
            url: initialURL?.absoluteString ?? "about:blank", spaceId: nil,
            parentTabId: nil, activate: true, pinned: false))
        }
        guard !closed else { return }
        do { try await pool.reloadRules() } catch { report(error) }
        refresh()
      } catch { report(error) }
    }
  }

  func layout() {
    guard ready, !closed else { return }
    c.bounds = stage.bounds
    c.bottomInset = stage.safeAreaInsets.bottom
    if c.wide { c.drawer = .init() }
    overlay?.frame = stage.bounds
    let right = c.wide ? c.tools.width : 0
    pool.frame = CGRect(
      x: c.inset, y: 0, width: max(1, stage.bounds.width - c.inset - right),
      height: stage.bounds.height)
    pool.layoutSubtreeIfNeeded()
    if c.pager == nil { pool.current?.frame = pool.bounds }
  }

  func windowDidResize(_ notification: Notification) { layout() }
  func windowDidResignKey(_ notification: Notification) { if ready { input.finish() } }
  func windowWillClose(_ notification: Notification) {
    (NSApp.delegate as? WedgedMacApp)?.willClose(self)
    shutdown()
    onClose?(self)
  }
  func shutdown() {
    guard !closed else { return }
    closed = true
    (window as? BrowserWindow)?.browser = nil
    if ready {
      input.close()
      c.pane?.close()
      pool.close()
    }
    project?.stop()
    project = nil
    c.owner = nil
  }

  func send(_ command: BrowserCommand, completion: (() -> Void)? = nil) {
    Task { [weak self, store] in
      guard self?.closed == false else { return }
      do {
        try await store.send(command)
        guard let self, !closed else { return }
        if case .createSpace = command, store.model?.activeTabId == nil {
          try await store.send(.openTab(
            url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false))
        }
        refresh()
        switch command {
        case .toggleSiteAllowlist, .setAdblockEnabled: try await pool.reloadRules()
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
    guard ready, !closed, let model = store.model else { return }
    if model.activeTabId != c.model?.activeTabId { closeInspector() }
    c.model = model
    pool.reconcile(model, tracking: c.pager != nil)
    loadPendingProject()
    if !c.focused && c.pager == nil { c.text = label }
    input.wake()
  }
  var label: String {
    let tab = c.model?.selected
    if let project { return project.title }
    return URL.web(tab?.url)?.host ?? tab?.title ?? "Wedged"
  }
  func report(_ error: Error) {
    guard !closed else { return }
    c.grant = nil
    c.banner = error.localizedDescription
  }

  func toggleSidebar() {
    c.collapsed.toggle()
    c.hover = false
    layout()
  }
  func dismissDrawer() { input.setDrawer(false) }
  func openPage(_ url: URL) {
    if standalone || project != nil {
      (NSApp.delegate as? WedgedMacApp)?.open(start: url)
      return
    }
    send(
      .openTab(
        url: url.absoluteString, spaceId: nil, parentTabId: nil, activate: true, pinned: false))
  }
  func closeTab(_ id: String) {
    if standalone || project != nil || store.model?.tabs.count == 1 {
      window?.close()
    } else {
      send(.closeTab(id))
    }
  }
  func newSpace() {
    let number = (c.model?.spaces.count ?? 0) + 1
    send(.createSpace(name: "Space \(number)", iconGlyph: "circle", accentHex: "#458582"))
  }

  func handle(_ intent: AddressIntent) {
    guard !standalone else { return }
    switch intent {
    case .focus:
      guard !c.focused else { return }
      dismissDrawer()
      c.drawer = .init()
      c.focused = true
      c.text = URL.web(c.model?.selected?.url)?.absoluteString ?? ""
      query(c.text)
      DispatchQueue.main.async { [weak self] in
        (self?.window?.firstResponder as? NSTextView)?.selectAll(nil)
      }
    case .dismiss:
      store.dismissSuggestions()
      c.suggestions = []
      c.focused = false
      c.text = label
    case .edit(let text):
      c.text = text
      query(text)
    case .submit(let text):
      guard let url = URL.address(text) else { return }
      handle(.dismiss)
      if project != nil || pool.current == nil {
        openPage(url)
      } else {
        pool.current?.web.load(URLRequest(url: url))
      }
    case .choose(let item):
      if item.kind == .localProject {
        handle(.dismiss)
        openRegisteredProject(item.urlOrAction)
      } else if let id = item.tabId {
        handle(.dismiss)
        send(.activateTab(id))
      } else {
        handle(.submit(item.urlOrAction))
      }
    case .tabs:
      if c.wide { toggleSidebar() } else { input.setDrawer(!c.drawer.open) }
    case .newTab:
      if project != nil {
        (NSApp.delegate as? WedgedMacApp)?.open()
        return
      }
      dismissDrawer()
      send(
        .openTab(url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false)
      ) {
        [weak self] in self?.handle(.focus)
      }
    case .shield, .menu: menu()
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

  func menu() {
    let menu = NSMenu()
    func add(_ label: String, _ action: Selector, checked: Bool = false, value: String? = nil) {
      let item = menu.addItem(withTitle: label, action: action, keyEquivalent: "")
      item.target = self
      item.state = checked ? .on : .off
      item.representedObject = value
    }
    add("Block Content", #selector(toggleBlocking), checked: pool.blocker.enabled)
    if let host = pool.current?.web.url?.host {
      add("Allow \(host)", #selector(toggleHost), checked: pool.blocker.allowlist.contains(host))
    }
    add("Import Filter List…", #selector(importRules))
    menu.addItem(.separator())
    add("Load Safari Web Extension…", #selector(loadExtension))
    #if DIRECT_DIST
      if !profile.isPrivate && !standalone { add("Install CRX or ZIP…", #selector(importExtension)) }
    #endif
    for (id, name) in pool.extensions.native.sorted(by: { $0.key < $1.key }) {
      add(name, #selector(extensionAction), value: id)
    }
    for record in c.model?.extensions ?? [] where record.enabled {
      add(record.name, #selector(extensionAction), value: record.extensionId)
    }
    add("Authorize Local Project Folder…", #selector(openProject))
    if !profile.isPrivate { add("Reopen Last Project", #selector(reopenProject)) }
    add("Web Inspector", #selector(inspect))
    #if DIRECT_DIST
      add("Detached Inspector", #selector(detach))
    #endif
    if !standalone && !profile.isPrivate && project == nil {
      add("Open as Web App", #selector(webApp))
      #if DIRECT_DIST
        add("Install Web App…", #selector(install))
      #endif
    }
    menu.popUp(positioning: nil, at: .init(x: c.bar.midX, y: c.bar.maxY), in: stage)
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
    panel.allowedContentTypes = [.plainText, .json, .init(filenameExtension: "adblock") ?? .text]
    panel.beginSheetModal(for: window) { [weak self] response in
      guard response == .OK, let url = panel.url, let self else { return }
      Task {
        do {
          let granted = url.startAccessingSecurityScopedResource()
          defer { if granted { url.stopAccessingSecurityScopedResource() } }
          let rules = try await Task.detached { try String(contentsOf: url, encoding: .utf8) }.value
          if url.pathExtension.lowercased() == "json" {
            try await pool.blocker.replace(revision: UUID().uuidString, batches: [rules])
          } else {
            try await store.importCustomFilterList(name: url.lastPathComponent, rawRules: rules)
            refresh()
            try await pool.reloadRules()
          }
          pool.current?.web.reload()
        } catch { report(error) }
      }
    }
  }

  @objc func inspect() {
    guard let web = pool.current?.web else { return }
    if c.pane != nil {
      closeInspector()
      return
    }
    #if DIRECT_DIST
      if NativeInspector.show(web, detached: false) { return }
    #endif
    do {
      let session = InspectorSession()
      try session.attach(web)
      c.pane = session
      layout()
    } catch { report(error) }
  }
  func closeInspector() {
    guard let inspector = c.pane else { return }
    inspector.close()
    c.pane = nil
    layout()
  }

  func manifest() async throws -> WebAppManifest {
    guard let web = pool.current?.web, let url = URL.web(web.url?.absoluteString),
      !profile.isPrivate, project == nil else { throw URLError(.badURL) }
    let script = """
      const link = document.querySelector('link[rel~="manifest"]');
      if (!link) return JSON.stringify({name: document.title});
      const response = await fetch(link.href, {signal: AbortSignal.timeout(5000)});
      if (!response.ok) throw Error("Cannot load web app manifest");
      return await response.text();
      """
    let json = try await web.callAsyncJavaScript(script, arguments: [:], contentWorld: .defaultClient)
    guard let json = json as? String, web === pool.current?.web, web.url == url, !closed
    else { throw CancellationError() }
    return try await store.parsePwaManifest(manifestJson: json, pageUrl: url.absoluteString)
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
        (NSApp.delegate as? WedgedMacApp)?.open(start: url, standalone: true)
      } catch { report(error) }
    }
  }
  @objc func openProject() { authorize(parentOf: nil) }
}
