import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor @Observable
final class Chrome {
  let ui = PanelState()
  init() { ui.reveal = 0 }
  weak var owner: Browser?
  var model: BrowserViewModel? {
    get { ui.model }
    set { ui.model = newValue }
  }
  var settingsVisible = false
  var historyVisible = false
  var downloadsVisible = false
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
  var resizing: Bool { ui.resizing }
  var collapsed = false { didSet { syncPanel() } }
  var controls = false {
    didSet {
      ui.island = controls
      owner?.input.animateIsland()
      owner?.placeLights()
    }
  }
  var drawer = DrawerMotion() { didSet { syncPanel() } }
  var pager: Pager? {
    didSet {
      if pager?.scope == .tabs || ui.tabs != nil { ui.tabs = pager?.scope == .tabs ? pager : nil }
      if pager?.scope == .spaces || ui.spaces != nil { ui.spaces = pager?.scope == .spaces ? pager : nil }
    }
  }
  func syncPanel() {
    ui.sync(wide: wide, sidebar: sidebar, lift: drawer.progress, expansion: drawer.expansion * ui.layout.travel)
    if ui.moving { owner?.input.wake() }
  }
  var scroll = ScrollFollower() { didSet { ui.shrink = sidebar ? 0 : scroll.progress } }
  var pane: InspectorSession?
  var paneHeight = 0.5
  var banner: String?
  var standalone = false { didSet { ui.standalone = standalone } }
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
  var spaceGeometry: PageGeometry { .spaces(width: ui.layout.list.width) }
  var buttonRect: CGRect { ui.layout.lights }
  var islandVisible: Bool {
    let g = ui.layout
    if g.permanentControls { return !focused && g.minimized < 1 }
    return sidebar || controls || (ui.reveal ?? 0) > 0
  }
  var islandSettled: Bool {
    let g = ui.layout
    if g.permanentControls { return !focused && g.minimized == 0 && !drawer.tracking && !drawer.flying }
    return sidebar || (controls && ui.reveal == 1)
  }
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
    islandVisible && !focused && ui.layout.windowIsland.contains(p) && (standalone || !bar.contains(p))
  }

  var revealCorner: CGRect {
    let g = ui.layout
    let span = sidebar ? g.panel.maxX : g.windowIsland.maxX + 18
    return CGRect(x: 0, y: 0, width: max(Stage.corner.width, min(max(Stage.corner.width, bounds.width), span)),
                  height: Stage.corner.height)
  }
}

struct ChromeOverlay: View {
  let c: Chrome
  @GestureState private var dragging = false

  private var panelDrag: some Gesture {
    DragGesture(minimumDistance: Input.touchSlop, coordinateSpace: .local, inputKinds: .directTouch)
      .updating($dragging) { _, active, _ in active = true }
      .onChanged { value in
        c.owner?.input.changeTouch(.panel, from: value.startLocation, to: value.location)
      }
      .onEnded { value in c.owner?.input.endTouch(.panel, at: value.location) }
  }

  var body: some View {
    ZStack(alignment: .topLeading) {
      if !c.standalone {
        BrowserPanel(c.ui, isPrivate: c.owner?.profile.isPrivate == true) { item in
          if let browser = c.owner { command(item, browser) }
        }
        .simultaneousGesture(panelDrag)
        .onChange(of: dragging) { _, active in
          // SwiftUI resets GestureState even when cancellation skips onEnded.
          if !active { c.owner?.input.endTouch(.panel) }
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
            Button(chromeText("common.dismiss"), systemImage: "xmark") {
              c.banner = nil
            }.labelStyle(.iconOnly)
          }.padding(10)
        }.frame(maxWidth: c.bannerRect.width)
          .position(x: c.bannerRect.midX, y: c.bannerRect.midY)
      }
      WindowIsland(c: c)
    }.frame(width: c.bounds.width, height: c.bounds.height).coordinateSpace(name: "stage")
      .sheet(isPresented: Bindable(c).historyVisible) {
        if let browser = c.owner { HistoryView(browser).frame(width: 480, height: 420) }
      }
      .sheet(isPresented: Bindable(c).downloadsVisible) {
        if let browser = c.owner {
          DownloadsView(browser.store.downloads).frame(width: 480, height: 420)
        }
      }
      .sheet(isPresented: Bindable(c).settingsVisible) {
        if let browser = c.owner {
          BrowserSettings(store: browser.store) { browser.send($0) }.frame(width: 480, height: 560)
        }
      }
  }

  @ViewBuilder private func command(_ item: ChromeEntry, _ b: Browser) -> some View {
    let url = URL.web(c.model?.selected?.url)
    let app = WedgedMacApp.shared
    switch item.id {
    case "page.share":
      if let url { ShareLink(item: url) { Label(item.label, systemImage: "square.and.arrow.up") } }
      else { Text(item.label) }
    case "page.copyLink":
      Button(item.label, systemImage: "link") {
        guard let url else { return }
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(url.absoluteString, forType: .string)
      }
    case "tab.pin":
      Button(item.label, systemImage: "pin") {
        if let tab = c.model?.selected { b.send(.togglePinTab(tab.id)) }
      }
    case "page.find": Button(item.label, systemImage: "magnifyingglass") { b.findText() }
    case "page.contentBlocking":
      Menu(item.label, systemImage: "hand.raised") {
        Toggle(chromeText("adblock.enabled.title"), isOn: Binding(
          get: { b.pool.blocker.enabled }, set: { b.send(.setAdblockEnabled($0)) }))
        if let host = url?.host {
          Button(chromeText(b.pool.blocker.allowlist.contains(host)
            ? "blocking.removeFromAllowlist" : "blocking.addToAllowlist") + " · " + host) { b.toggleHost() }
        }
        Button(chromeText("blocking.import")) { b.importRules() }
      }
    case "page.extensions":
      Menu(item.label, systemImage: "puzzlepiece.extension") {
        Button(chromeText("extensions.loadSafari")) { b.loadExtension() }
        #if DIRECT_DIST
          if !b.profile.isPrivate { Button(chromeText("extensions.installPackage")) { b.importExtension() } }
        #endif
        ForEach(b.pool.extensions.native.keys.sorted(), id: \.self) { id in
          Button(b.pool.extensions.native[id] ?? id) { b.pool.extensions.perform(id) }
        }
        ForEach(c.model?.extensions.filter(\.enabled) ?? [], id: \.extensionId) { ext in
          Button(ext.name) { b.pool.extensions.perform(ext.extensionId) }
        }
      }
    case "page.installPwa":
      Button(item.label, systemImage: "plus.app") {
        #if DIRECT_DIST
          b.install()
        #else
          b.webApp()
        #endif
      }
    case "page.devtools": Button(item.label, systemImage: "hammer") { b.inspect() }
    case "more.privateWindow": Button(item.label, systemImage: "eyeglasses") { app?.newPrivate() }
    case "more.history": Button(item.label, systemImage: "clock") { c.historyVisible = true }
    case "more.downloads": Button(item.label, systemImage: "arrow.down.circle") { c.downloadsVisible = true }
    case "more.openSidebar", "more.closeSidebar": Button(item.label, systemImage: "sidebar.left") { b.toggleSidebar() }
    case "more.openTabList", "more.closeTabList": Button(item.label, systemImage: "square.stack") { b.handle(.tabs) }
    case "more.settings": Button(item.label, systemImage: "gearshape") { b.showSettings() }
    case "more.newWindow": Button(item.label, systemImage: "macwindow.badge.plus") { app?.newWindow() }
    case "more.openFile": Button(item.label, systemImage: "doc") { app?.chooseFile() }
    case "more.webApps":
      Menu(item.label, systemImage: "square.grid.2x2") {
        ForEach(c.model?.pwaApps ?? []) { record in
          Button(record.name) {
            if let url = URL.web(record.startUrl) { app?.open(start: url, standalone: true).window?.title = record.name }
          }
        }
      }
    default: EmptyView()
    }
  }
}

final class ChromeHost: NSHostingView<ChromeOverlay> {
  override func hitTest(_ point: NSPoint) -> NSView? {
    rootView.c.hits(convert(point, from: superview)) ? super.hitTest(point) : nil
  }
}

private struct WindowIsland: View {
  let c: Chrome

  var body: some View {
    let g = c.ui.layout
    let frame = g.windowIsland
    let progress = c.ui.reveal ?? 0
    let expanded = g.permanentControls && frame.width > 84
    ZStack(alignment: .topLeading) {
      Color.clear
      if c.islandVisible {
        if !c.sidebar {
          // The AppKit siblings use the window appearance for their labels.
          // Keep their contrast and depth independent of the page underneath.
          Capsule()
            .fill(Color(nsColor: .windowBackgroundColor).opacity(g.permanentControls ? 0.22 : 0.78))
            .glassEffect(.regular, in: .capsule)
            .overlay {
              Capsule().strokeBorder(.primary.opacity(0.14), lineWidth: 1)
            }
            .shadow(color: .black.opacity(g.permanentControls ? 0.12 : 0.2), radius: 10, x: 0, y: 4)
            .frame(width: frame.width, height: frame.height)
            .position(x: frame.midX, y: frame.midY)
        } else if g.vertical && progress > 0.01 {
          RoundedRectangle(cornerRadius: 14, style: .continuous)
            .fill(.primary.opacity(0.055 * progress))
            .overlay {
              RoundedRectangle(cornerRadius: 14, style: .continuous)
                .strokeBorder(.primary.opacity(0.08 * progress), lineWidth: 0.75)
            }
            .frame(width: max(1, frame.width - 8), height: max(1, frame.height - 4))
            .position(x: frame.midX, y: frame.midY + 2)
        }
        if !g.permanentControls || expanded {
          Capsule().fill(.primary.opacity(0.42))
            .frame(width: g.islandHandle.width, height: g.islandHandle.height)
            .position(x: g.islandHandle.midX, y: g.islandHandle.midY)
            .opacity(expanded ? 1 : progress)
        }
      }
    }
    .frame(width: c.bounds.width, height: c.bounds.height, alignment: .topLeading)
    .allowsHitTesting(false)
  }
}
