import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor @Observable
final class Chrome {
  let ui = PanelState()
  weak var owner: Browser?
  var model: BrowserViewModel? {
    get { ui.model }
    set {
      if ui.model?.activeTabId != newValue?.activeTabId { ui.activeRow = nil }
      ui.model = newValue
    }
  }
  var settingsVisible = false
  var suggestions: [OmniBarSuggestion] {
    get { ui.suggestions }
    set { ui.suggestions = newValue }
  }
  var text: String {
    get { ui.text }
    set { ui.text = newValue }
  }
  var focused: Bool {
    get { ui.focused }
    set { ui.focused = newValue }
  }
  var bounds: CGRect {
    get { ui.bounds }
    set {
      ui.bounds = newValue
      ui.safe = newValue
      ui.wide = wide
      syncPanel()
    }
  }
  var sidebarWidth: CGFloat {
    get { ui.width }
    set {
      ui.width = newValue
      ui.toolbar.resize(newValue, at: CACurrentMediaTime())
      owner?.input.wake()
    }
  }
  var collapsed = false { didSet { syncPanel() } }
  var controls = false {
    didSet {
      ui.island = controls
      owner?.placeLights()
    }
  }
  var drawer = DrawerMotion() { didSet { syncPanel() } }
  var pager: Pager? {
    didSet {
      ui.tabs = pager?.scope == .tabs ? pager : nil
      ui.spaces = pager?.scope == .spaces ? pager : nil
    }
  }
  func syncPanel() { ui.open = wide ? (sidebar ? 1 : 0) : drawer.progress }
  var scroll = ScrollFollower() { didSet { ui.shrink = wide ? 0 : scroll.progress } }
  var pane: InspectorSession?
  var paneHeight = 0.5
  var banner: String?
  var standalone = false
  var regions: [String: CGRect] {
    var result = ui.regions
    if ui.showStrip { result["strip"] = ui.layout.strip }
    return result
  }
  var wide: Bool { bounds.width >= 740 }
  var sidebar: Bool { !standalone && wide && !collapsed }
  var inset: Double { sidebar ? sidebarWidth + 16 : 0 }
  var panel: CGRect { ui.layout.panel }
  var divider: CGRect { ui.layout.divider }
  var tools: CGRect {
    guard pane != nil else { return .zero }
    let w = min(460, (bounds.width - inset) * 0.48)
    let h = bounds.height * paneHeight
    return wide
      ? CGRect(x: bounds.width - w, y: 0, width: w, height: bounds.height)
      : CGRect(x: 0, y: bounds.height - h, width: bounds.width, height: h)
  }
  var bar: CGRect { ui.layout.bar }
  var travel: Double { ui.layout.travel }
  var tabGeometry: PageGeometry { .init(viewportWidth: max(1, bar.width), gap: 8) }
  var spaceGeometry: PageGeometry { .init(viewportWidth: max(1, ui.layout.list.width), gap: 12) }
  var buttonRect: CGRect { CGRect(x: 10, y: 18, width: 80, height: 44) }
  var bannerRect: CGRect {
    CGRect(
      x: max(96, inset + 12), y: 12, width: max(1, bounds.width - max(96, inset + 12) - 12),
      height: 44)
  }

  func pill(at point: CGPoint) -> Bool {
    !standalone && !focused
      && CapsulePose(frame: ui.layout.hit, radius: 22, elevation: 0)
        .acceptsStart(point, in: bounds, viewport: bounds)
  }

  func hits(_ p: CGPoint) -> Bool {
    (banner != nil && bannerRect.contains(p)) || tools.contains(p) || (!standalone && ui.hits(p))
  }

  func draggable(_ p: CGPoint) -> Bool {
    let g = ui.layout
    return sidebar && panel.contains(p) && !focused && !bar.contains(p) && !divider.contains(p)
      && !regions.values.contains { $0.contains(p) } && !buttonRect.contains(p)
      && !g.more.contains(p) && !g.back.contains(p) && !g.forward.contains(p)
      && !(banner != nil && bannerRect.contains(p))
  }
}

struct ChromeOverlay: View {
  let c: Chrome
  var body: some View {
    ZStack(alignment: .topLeading) {
      if !c.standalone {
        OnePanel(c.ui) {
          page
        } browser: {
          more
        }
      }
      if let session = c.pane {
        InspectorPane(session: session) { c.owner?.closeInspector() }
          .frame(width: c.tools.width, height: c.tools.height)
          .position(x: c.tools.midX, y: c.tools.midY)
      }
      if let message = c.banner {
        GlassChrome(radius: 16) {
          HStack {
            Text(message).lineLimit(1)
            Button("Dismiss", systemImage: "xmark") {
              c.banner = nil
            }.labelStyle(.iconOnly)
          }.padding(10)
        }.frame(maxWidth: c.bannerRect.width)
          .position(x: c.bannerRect.midX, y: c.bannerRect.midY)
      }
      if c.controls && !c.sidebar {
        Capsule().fill(.clear).frame(width: 80, height: 40).glassEffect()
          .position(x: c.buttonRect.midX, y: c.buttonRect.midY)
          .transition(.move(edge: .top))
      }
    }.frame(width: c.bounds.width, height: c.bounds.height).coordinateSpace(name: "stage")
      .sheet(isPresented: Bindable(c).settingsVisible) {
        if let browser = c.owner {
          BrowserSettings(store: browser.store) { browser.send($0) }.frame(width: 480, height: 560)
        }
      }
  }

  @ViewBuilder var page: some View {
    if let b = c.owner, b.pool.current != nil {
      let url = URL.web(c.model?.selected?.url)
      if let url {
        ShareLink(item: url)
        Button("Copy Link", systemImage: "link") {
          NSPasteboard.general.clearContents()
          NSPasteboard.general.setString(url.absoluteString, forType: .string)
        }
      }
      if let tab = c.model?.selected {
        Button(tab.isPinned ? "Unpin Tab" : "Pin Tab", systemImage: "pin") {
          b.send(.togglePinTab(tab.id))
        }
      }
      Divider()
      Button("Find in Page…", systemImage: "magnifyingglass") { b.findText() }
      Menu("Content Blocking", systemImage: "hand.raised") {
        Button(b.pool.blocker.enabled ? "Disable Blocking" : "Enable Blocking") {
          b.toggleBlocking()
        }
        if let host = url?.host {
          Button(b.pool.blocker.allowlist.contains(host) ? "Block on \(host)" : "Allow \(host)") {
            b.toggleHost()
          }
        }
        Button("Import Filter List…") { b.importRules() }
      }
      Menu("Extensions", systemImage: "puzzlepiece.extension") {
        Button("Load Safari Web Extension…") { b.loadExtension() }
        #if DIRECT_DIST
          if !b.profile.isPrivate { Button("Install CRX or ZIP…") { b.importExtension() } }
        #endif
        ForEach(b.pool.extensions.native.keys.sorted(), id: \.self) { id in
          Button(b.pool.extensions.native[id] ?? id) { b.pool.extensions.perform(id) }
        }
        ForEach(c.model?.extensions.filter(\.enabled) ?? [], id: \.extensionId) { ext in
          Button(ext.name) { b.pool.extensions.perform(ext.extensionId) }
        }
      }
      if !b.profile.isPrivate && b.project == nil && url != nil {
        Button("Open as Web App") { b.webApp() }
        #if DIRECT_DIST
          Button("Install as Web App…", systemImage: "plus.app") { b.install() }
        #endif
      }
      Divider()
      Button("Developer Tools", systemImage: "hammer") { b.inspect() }
      #if DIRECT_DIST
        Button("Detached Inspector") { b.detach() }
      #endif
    }
  }
  @ViewBuilder var more: some View {
    if let b = c.owner {
      Button("Private Window", systemImage: "eyeglasses") {
        (NSApp.delegate as? WedgedMacApp)?.newPrivate()
      }
      let history = b.history
      Menu("History", systemImage: "clock") {
        if history.isEmpty { Text("No Previous Pages") }
        ForEach(history.indices, id: \.self) { i in Button(history[i]) { b.go(-i - 1) } }
      }.disabled(history.isEmpty)
      Button("Downloads", systemImage: "arrow.down.circle") {
        NSWorkspace.shared.open(URL.downloadsDirectory)
      }
      Divider()
      Button(c.ui.open > 0.5 ? "Close Tab List" : "Open Tab List", systemImage: "sidebar.left") {
        b.handle(.tabs)
      }
      .disabled(c.wide && !b.store.sidebarCollapsible)
      Button("Settings…", systemImage: "gearshape") { b.showSettings() }
      Divider()
      Button("Open File…") { (NSApp.delegate as? WedgedMacApp)?.chooseFile() }
      Button("Authorize Local Project Folder…") { b.openProject() }
      if !b.profile.isPrivate && UserDefaults.standard.string(forKey: "lastProject") != nil {
        Button("Reopen Last Project") { b.reopenProject() }
      }
      Button("New Window", systemImage: "macwindow.badge.plus") {
        (NSApp.delegate as? WedgedMacApp)?.newWindow()
      }
    }
  }
}

final class ChromeHost: NSHostingView<ChromeOverlay> {
  override func hitTest(_ point: NSPoint) -> NSView? {
    rootView.c.hits(point) ? super.hitTest(point) : nil
  }
}
