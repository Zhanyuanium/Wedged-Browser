import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor @Observable
final class Chrome: AddressBarInteraction {
  weak var owner: Browser?
  var model: BrowserViewModel?
  var suggestions: [OmniBarSuggestion] = []
  var text = ""
  var focused = false
  var bounds = CGRect.zero
  var bottomInset = 0.0
  var sidebarWidth = 256.0
  var collapsed = false
  var hover = false
  var controls = false
  var drawer = DrawerMotion()
  var pager: Pager?
  var scroll = ScrollFollower()
  var pane: InspectorSession?
  var paneHeight = 0.5
  var banner: String?
  var grant: URL?
  var standalone = false
  @ObservationIgnored var regions: [String: CGRect] = [:]

  var wide: Bool { bounds.width >= 760 }
  var sidebar: Bool { !standalone && wide && (!collapsed || hover) }
  var inset: Double { sidebar && !collapsed ? sidebarWidth : 0 }
  var state: AddressBarState { .init(wide: wide, focused: focused) }
  var panel: CGRect {
    if wide { return CGRect(x: 0, y: 0, width: sidebarWidth, height: bounds.height) }
    return CGRect(
      x: 12, y: bounds.height - drawer.progress * (bounds.height - 64),
      width: bounds.width - 24, height: bounds.height - 84)
  }
  var divider: CGRect { CGRect(x: sidebarWidth - 3, y: 0, width: 6, height: bounds.height) }
  var tools: CGRect {
    guard pane != nil else { return .zero }
    let w = min(460, (bounds.width - inset) * 0.48)
    let h = bounds.height * paneHeight
    return wide
      ? CGRect(x: bounds.width - w, y: 0, width: w, height: bounds.height)
      : CGRect(x: 0, y: bounds.height - h, width: bounds.width, height: h)
  }
  var bar: CGRect {
    let width = max(1, bounds.width - 48)
    let bottom = bounds.height - bottomInset - 70
    switch state {
    case .wideDocked:
      return sidebar
        ? CGRect(x: 12, y: 50, width: sidebarWidth - 24, height: 40)
        : CGRect(x: 12, y: 8, width: 40, height: 36)
    case .wideFocused:
      let w = min(width, 680)
      return CGRect(x: bounds.midX - w / 2, y: 56, width: w, height: 48)
    case .narrowCapsule, .narrowFocused:
      let w = focused ? bounds.width - 24 : min(460, width)
      return CGRect(x: bounds.midX - w / 2, y: bottom, width: w, height: 48)
    }
  }
  var travel: Double { max(1, bar.midY - 98) }
  var pose: CapsulePose {
    let resting = CapsulePose(frame: bar, radius: bar.height / 2, elevation: 5)
    let row = CapsulePose(
      frame: CGRect(x: 24, y: 78, width: bounds.width - 48, height: 40),
      radius: 12, elevation: 0)
    return resting.interpolated(to: row, progress: drawer.progress)
  }
  var tabGeometry: PageGeometry { .init(viewportWidth: max(1, bounds.width), gap: 12) }
  var spaceGeometry: PageGeometry { .init(viewportWidth: max(1, panel.width), gap: 12) }
  var offset: Double {
    guard let pager, pager.scope == .tabs else { return 0 }
    return tabGeometry.offset(slot: 0, progress: pager.progress)
  }
  var buttonRect: CGRect { CGRect(x: bounds.width - 128, y: 4, width: 124, height: 38) }
  var bannerRect: CGRect {
    CGRect(x: inset + 12, y: 48, width: max(1, bounds.width - inset - 24), height: 44)
  }
  var panelHeight: Double { min(260, max(90, bounds.height - 150)) }

  func pill(at point: CGPoint) -> Bool {
    guard !wide, !standalone, !focused else { return false }
    let scale = 1 - 0.15 * scroll.progress
    let frame = pose.frame.insetBy(
      dx: pose.frame.width * (1 - scale) / 2, dy: pose.frame.height * (1 - scale) / 2)
    // A repeat may land on either of the two moving pills.
    for slot in -1...1 {
      if slot != 0 && (pager?.scope != .tabs || (slot < 0 ? pager?.previous : pager?.next) == nil) {
        continue
      }
      let shifted = frame.offsetBy(dx: offset + Double(slot) * tabGeometry.stride, dy: 0)
      if CapsulePose(frame: shifted, radius: pose.radius * scale, elevation: 0)
        .acceptsStart(point, in: bounds, viewport: bounds)
      {
        return true
      }
    }
    return false
  }

  func hits(_ p: CGPoint) -> Bool {
    if controls && buttonRect.contains(p) || banner != nil && bannerRect.contains(p) { return true }
    if tools.contains(p) { return true }
    guard !standalone else { return false }
    if focused || (!wide && drawer.progress > 0) { return true }
    if wide { return bar.contains(p) || sidebar && (panel.contains(p) || divider.contains(p)) }
    return pill(at: p)
  }

  func region(at point: CGPoint) -> String? {
    guard panel.contains(point), sidebar || !wide && drawer.open else { return nil }
    return regions.first { $0.value.contains(point) }?.key
  }

  func draggable(_ p: CGPoint) -> Bool {
    sidebar && panel.contains(p) && !focused && !bar.contains(p) && !divider.contains(p)
      && region(at: p) == nil && !(controls && buttonRect.contains(p))
      && !(banner != nil && bannerRect.contains(p))
  }
  func handle(_ intent: AddressIntent) { owner?.handle(intent) }
}

private struct Region: ViewModifier {
  let chrome: Chrome
  let key: String
  func body(content: Content) -> some View {
    content.onGeometryChange(for: CGRect.self) {
      $0.frame(in: .named("stage"))
    } action: { frame in
      chrome.regions[key] = frame
    }.onDisappear { chrome.regions[key] = nil }
  }
}

private struct SpacePage: View {
  let space: SpaceSnapshot
  let c: Chrome
  var body: some View {
    VStack(spacing: 6) {
      HStack {
        Text(space.name).font(.headline).lineLimit(1)
        Spacer()
        Button("New Tab", systemImage: "plus") { c.handle(.newTab) }
          .labelStyle(.iconOnly).modifier(Region(chrome: c, key: "plus" + space.id))
      }.padding(.horizontal, 6)
      if !space.pinnedTabs.isEmpty {
        LazyVGrid(columns: [.init(.adaptive(minimum: 54), spacing: 6)], spacing: 6) {
          ForEach(space.pinnedTabs) { tab in
            Button {
              select(tab)
            } label: {
              Text(String(tab.title.prefix(2))).frame(maxWidth: .infinity, minHeight: 38)
                .background(.quaternary, in: .rect(cornerRadius: 10))
            }.help(tab.title).contextMenu { actions(tab) }
          }
        }.modifier(Region(chrome: c, key: "pins" + space.id))
      }
      ScrollView {
        LazyVStack(spacing: 3) {
          ForEach(space.treeTabs) { tab in
            if c.wide || !tab.isActive || space.id != c.model?.activeSpaceId {
              HStack(spacing: 8) {
                Button {
                  select(tab)
                } label: {
                  HStack {
                    Image(systemName: tab.isLoading ? "clock" : "globe")
                    Text(tab.title).lineLimit(1)
                    Spacer(minLength: 0)
                  }.contentShape(Rectangle())
                }
                Button("Close Tab", systemImage: "xmark") { c.owner?.closeTab(tab.id) }
                  .labelStyle(.iconOnly).foregroundStyle(.secondary)
              }
              .padding(.leading, CGFloat(tab.depth) * 12 + 10).padding(.trailing, 10)
              .frame(height: 36)
              .background(.primary.opacity(tab.isActive ? 0.10 : 0), in: .rect(cornerRadius: 10))
              .contextMenu { actions(tab) }
              .modifier(Region(chrome: c, key: "row" + tab.id))
            }
          }
        }
      }
    }.buttonStyle(.plain).padding(.horizontal, 12)
  }
  private func select(_ tab: TabNodeSnapshot) {
    c.owner?.send(.activateTab(tab.id))
    c.owner?.dismissDrawer()
  }
  @ViewBuilder private func actions(_ tab: TabNodeSnapshot) -> some View {
    Button(tab.isPinned ? "Unpin" : "Pin") { c.owner?.send(.togglePinTab(tab.id)) }
    Button("Close Tab") { c.owner?.closeTab(tab.id) }
  }
}

private struct Sidebar: View {
  let c: Chrome
  let model: BrowserViewModel
  var body: some View {
    VStack(spacing: 12) {
      if c.wide {
        HStack(spacing: 16) {
          Button("Toggle Sidebar", systemImage: "sidebar.left") { c.owner?.toggleSidebar() }
          Button("Back", systemImage: "chevron.left") { c.owner?.pool.current?.web.goBack() }
          Button("Forward", systemImage: "chevron.right") { c.owner?.pool.current?.web.goForward() }
          Button("Reload", systemImage: "arrow.clockwise") { c.owner?.pool.current?.web.reload() }
        }.labelStyle(.iconOnly).buttonStyle(.plain).frame(height: 32)
          .modifier(Region(chrome: c, key: "toolbar"))
          .frame(maxWidth: .infinity, alignment: .leading).padding(.leading, 20).padding(.top, 10)
          .padding(.bottom, 48)
      } else {
        Color.clear.frame(height: 54)
      }
      ZStack {
        ForEach([-1, 0, 1], id: \.self) { slot in
          if let space = page(slot) {
            SpacePage(space: space, c: c).id(space.id)
              .offset(
                x: c.spaceGeometry.offset(
                  slot: slot, progress: c.pager?.scope == .spaces ? c.pager!.progress : 0))
          }
        }
      }.clipped()
      HStack {
        ScrollView(.horizontal) {
          HStack {
            ForEach(model.spaces) { space in
              Button(space.name) { c.owner?.send(.switchSpace(space.id)) }
                .buttonStyle(.borderless)
                .fontWeight(space.id == model.activeSpaceId ? .bold : .regular)
            }
          }
        }.scrollIndicators(.hidden)
        Button("New Space", systemImage: "plus.circle") { c.owner?.newSpace() }.labelStyle(
          .iconOnly)
      }.frame(height: 40).padding(.horizontal, 14)
        .modifier(Region(chrome: c, key: "strip"))
    }
    .frame(width: c.panel.width, height: c.panel.height)
    .background {
      if c.wide && !c.collapsed {
        Color(nsColor: .windowBackgroundColor)
      } else {
        RoundedRectangle(cornerRadius: 24).fill(.clear).glassEffect(
          .regular, in: .rect(cornerRadius: 24))
      }
    }
    .opacity(c.wide ? 1 : c.drawer.progress)
    .position(x: c.panel.midX, y: c.panel.midY)
  }
  private func page(_ slot: Int) -> SpaceSnapshot? {
    guard let pager = c.pager, pager.scope == .spaces else {
      return slot == 0 ? model.selectedSpace : nil
    }
    let id = slot < 0 ? pager.previous : slot > 0 ? pager.next : pager.current
    return model.spaces.first { $0.id == id }
  }
}

struct ChromeOverlay: View {
  let c: Chrome
  var body: some View {
    ZStack(alignment: .topLeading) {
      if !c.standalone, let model = c.model {
        if c.sidebar || !c.wide && c.drawer.progress > 0 {
          Sidebar(c: c, model: model)
        }
        if c.focused {
          Color.black.opacity(0.12).onTapGesture { c.handle(.dismiss) }
        }
        if let pager = c.pager, pager.scope == .tabs {
          neighbor(pager.previous, slot: -1)
          neighbor(pager.next, slot: 1)
        }
        AddressBar(
          state: c.state, anchor: c.bar, panelHeight: c.panelHeight, text: c.text,
          suggestions: c.suggestions, scroll: c.scroll,
          pose: c.drawer.progress > 0 && !c.wide ? c.pose : nil, interaction: c
        )
        .offset(x: c.offset)
        .opacity(c.wide && !c.sidebar && !c.focused ? 0 : 1)
        if c.wide && !c.sidebar && !c.focused {
          Button("Address", systemImage: "magnifyingglass") { c.handle(.focus) }
            .labelStyle(.iconOnly).buttonStyle(.glass).position(x: c.bar.midX, y: c.bar.midY)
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
            if let url = c.grant {
              Button("Authorize Folder") { c.owner?.authorize(parentOf: url) }
            }
            Button("Dismiss", systemImage: "xmark") {
              c.banner = nil
              c.grant = nil
            }.labelStyle(.iconOnly)
          }.padding(10)
        }.frame(maxWidth: c.bannerRect.width)
          .position(x: c.bannerRect.midX, y: c.bannerRect.midY)
      }
      if c.controls {
        HStack(spacing: 16) {
          Button("Minimize", systemImage: "minus") { c.owner?.window?.miniaturize(nil) }
          Button("Zoom", systemImage: "arrow.up.left.and.arrow.down.right") {
            c.owner?.window?.zoom(nil)
          }
          Button("Close", systemImage: "xmark") { c.owner?.window?.close() }
        }.buttonStyle(.plain).labelStyle(.iconOnly).padding(10).glassEffect()
          .position(x: c.buttonRect.midX, y: c.buttonRect.midY)
          .transition(.move(edge: .top).combined(with: .opacity))
      }
    }.frame(width: c.bounds.width, height: c.bounds.height).coordinateSpace(name: "stage")
  }

  @ViewBuilder private func neighbor(_ id: String?, slot: Int) -> some View {
    if let tab = c.model?.selectedSpace?.tabs.first(where: { $0.id == id }) {
      GlassChrome(radius: c.bar.height / 2) {
        HStack(spacing: 0) {
          Image(systemName: "shield").frame(width: 32)
          Text(URL.web(tab.url)?.host ?? tab.title).lineLimit(1).frame(
            maxWidth: .infinity, alignment: .leading)
          Image(systemName: "square.on.square").frame(width: 32)
          Image(systemName: "plus").frame(width: 32)
          Image(systemName: "ellipsis").frame(width: 32)
        }
        .padding(.horizontal, 12).frame(width: c.bar.width, height: c.bar.height)
      }
      .position(x: c.bar.midX + c.offset + Double(slot) * c.tabGeometry.stride, y: c.bar.midY)
    }
  }
}

final class ChromeHost: NSHostingView<ChromeOverlay> {
  override func hitTest(_ point: NSPoint) -> NSView? {
    rootView.c.hits(point) ? super.hitTest(point) : nil
  }
}
