import SwiftUI
import WedgedCoreBridge
import WedgedMotion

@MainActor public protocol PanelActions: AnyObject, AddressBarInteraction {
    var store: BrowserStore { get }
    func select(_ tab: String)
    func switchSpace(_ id: String)
    func newSpace()
    func perform(_ action: TabAction)
    func report(_ error: Error)
    func go(_ delta: Int)
    var history: [String] { get }
}

/// Shared by both native hosts. The active field and scroll view have stable
/// identities, including across width changes and interactive drawer pulls.
@MainActor @Observable public final class PanelState {
    public var model: BrowserViewModel? {
        didSet {
            if oldValue?.spaces.count != model?.spaces.count {
                let ids = Set(model?.spaces.map(\.id) ?? [])
                offsets = offsets.filter { ids.contains($0.key) }
                measured = measured.filter { ids.contains($0.key) }
            }
        }
    }
    // Measure once per short address. Never feed the animated text frame back into layout.
    @ObservationIgnored private var measuredLabel: (label: AddressLabel, width: CGFloat)?
    private var compactWidth: CGFloat {
        let label = AddressLabel(tab: model?.selected, fallback: text)
        if let measuredLabel, measuredLabel.label == label { return measuredLabel.width }
        let width = label.compactWidth
        measuredLabel = (label, width)
        return width
    }
    public var activeRow: CGRect?
    public var touch = true
    public var resizing = false
    @ObservationIgnored public var suppressAddressTap = false
    public var text = ""
    public var focused = false
    public var suggestions: [OmniBarSuggestion] = []
    public var tabs: Pager?
    public var spaces: Pager?
    public var toolbar = ToolbarMotion()
    public var bounds = CGRect.zero
    public var safe = CGRect.zero
    public var width: CGFloat = 284
    public var wide = false
    public private(set) var dock = DockMotion()
    public var open: CGFloat { dock.open }
    public private(set) var expansion: CGFloat = 0
    public var panelMenuTitle: String {
        if wide { return dock.docked ? "Close Sidebar" : "Open Sidebar" }
        return open > 0.5 ? "Close Tab List" : "Open Tab List"
    }
    public var lifted: Bool { !dock.docked && open > 0 && dock.pose < 1 }
    public func sync(wide: Bool, sidebar: Bool, lift: CGFloat, expansion: CGFloat = 0, snap: Bool = false) {
        if !sidebar || !wide { self.expansion = expansion }
        let resized = wide != self.wide
        self.wide = wide
        dock.update(docked: wide && sidebar, lifted: lift, snap: resized || snap, at: CACurrentMediaTime())
    }
    public func frame(at time: TimeInterval) {
        if toolbar.flying { toolbar.frame(at: time) }
        if dock.flying { dock.frame(at: time) }
    }
    public var moving: Bool { toolbar.flying || dock.flying }
    public var shrink: CGFloat = 0
    public var status = CGRect.zero
    public var keyboard: CGFloat?
    public var island = false
    public weak var actions: (any PanelActions)?
    @ObservationIgnored fileprivate var offsets: [String: CGFloat] = [:]
    @ObservationIgnored fileprivate var measured: [String: [String: CGRect]] = [:]
    public var regions: [String: CGRect] {
        guard let id = model?.activeSpaceId, let rows = measured[id] else { return [:] }
        let origin = layout.list.origin
        return rows.mapValues { $0.offsetBy(dx: origin.x, dy: origin.y) }
    }
    public init() {}
    public var top: Bool { preference(.position) == "top" }
    public var integrated: Bool { preference(.style) == "integrated" }
    private func preference(_ key: AddressPreference) -> String? {
        actions?.store.settings.first { $0.key == key.rawValue }?.stringValue
    }
    public var layout: PanelLayout {
        PanelLayout(
            bounds: bounds, safe: safe, wide: wide, desktop: Self.desktop,
            width: width, open: open, morph: toolbar.progress, top: top, integrated: integrated,
            activeRow: activeRow, focus: focused, keyboard: keyboard, shrink: shrink,
            canForward: model?.selected?.canGoForward == true, island: island, suggestionCount: suggestions.count,
            status: status, pose: dock.pose, pins: model?.selectedSpace?.pinnedTabs.count ?? 0,
            activePin: model?.selected?.isPinned == true, expansion: expansion, compactWidth: shrink > 0 && !focused ? compactWidth : 80)
    }
    #if os(macOS)
        static let desktop = true
    #else
        static let desktop = false
    #endif
    public var canResize: Bool { wide && actions?.store.sidebarCollapsible == true }
    // On iOS the collapsed grip is only a hint. Its pan lives on the common
    // ancestor of the web view and chrome, so hit testing can stay with WebKit.
    private var dividerInteractive: Bool { canResize && (Self.desktop || dock.docked) }
    public var showStrip: Bool {
        let g = layout
        return g.sideStrip != nil || (g.minimized < 0.5 && (open > 0 || top))
    }
    public func hits(_ p: CGPoint) -> Bool {
        let g = layout
        return focused || g.hit.contains(p) || (open > 0 && (lifted || g.panel.contains(p)))
            || (dividerInteractive && g.divider.contains(p)) || g.sideStrip?.contains(p) == true
            || (g.minimized < 0.5
                && (g.back.contains(p) || g.more.contains(p) || (showStrip && g.strip.contains(p))))
    }
}

extension View {
    func at(_ r: CGRect) -> some View {
        frame(width: r.width, height: r.height).position(x: r.midX, y: r.midY)
    }

    func fadeEdges(_ start: CGFloat, _ end: CGFloat, vertical: Bool) -> some View {
        mask {
            GeometryReader { g in
                let length = max(1, vertical ? g.size.height : g.size.width)
                let a = min(0.5, max(0, min(start, 24)) / length)
                let b = min(0.5, max(0, min(end, 24)) / length)
                LinearGradient(
                    stops: [
                        .init(color: a == 0 ? .black : .clear, location: 0), .init(color: .black, location: a),
                        .init(color: .black, location: 1 - b), .init(color: b == 0 ? .black : .clear, location: 1),
                    ], startPoint: vertical ? .top : .leading, endPoint: vertical ? .bottom : .trailing)
            }
        }
    }
    func scrollEdges() -> some View { modifier(ScrollEdges()) }
}

private struct ScrollEdges: ViewModifier {
    @State var edges = CGPoint.zero
    func body(content: Content) -> some View {
        content.onScrollGeometryChange(for: CGPoint.self) {
            CGPoint(x: $0.visibleRect.minY, y: $0.contentSize.height - $0.visibleRect.maxY)
        } action: { _, value in
            edges = value
        }
        .fadeEdges(edges.x, edges.y, vertical: true)
    }
}

private struct Region: ViewModifier {
    let state: PanelState
    let space: String
    let key: String
    func body(content: Content) -> some View {
        #if os(macOS)
            content.onGeometryChange(for: CGRect.self) {
                $0.frame(in: .named("tabList"))
            } action: {
                state.measured[space, default: [:]][key] = $0
            }.onDisappear { state.measured[space]?[key] = nil }
        #else
            content
        #endif
    }
}

private struct TabList: View, Equatable {
    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.state === rhs.state && lhs.space == rhs.space
    }

    @State private var position = ScrollPosition()
    let state: PanelState
    let space: SpaceSnapshot
    @State private var hovered: String?
    private var actions: (any PanelActions)? { state.actions }

    private func tabMenu(_ tab: TabNodeSnapshot) -> TabMenu {
        TabMenu(tab, store: actions?.store, perform: { actions?.perform($0) }, report: { actions?.report($0) })
    }

    private var activePin: Bool { state.integrated && space.pinnedTabs.contains(where: \.isActive) }

    private var pins: some View {
        ScrollView {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 4), spacing: 6) {
                ForEach(space.pinnedTabs) { tab in
                    Button {
                        actions?.select(tab.id)
                    } label: {
                        SiteIcon(tab: tab)
                            .frame(maxWidth: .infinity, minHeight: 42)
                            .background(
                                tab.isActive ? Color.accentColor.opacity(0.24) : .primary.opacity(0.07),
                                in: .capsule)
                    }.help(tab.displayTitle).accessibilityLabel(tab.displayTitle).modifier(tabMenu(tab))
                }
            }
        }.scrollBounceBehavior(.basedOnSize).scrollIndicators(.hidden).scrollEdges()
            .modifier(Region(state: state, space: space.id, key: "pins" + space.id))
    }

    @ViewBuilder func row(_ tab: TabNodeSnapshot) -> some View {
        if state.integrated && tab.id == state.model?.activeTabId {
            Color.clear.frame(height: 52)
        } else {
            HStack(spacing: 4) {
                Button {
                    actions?.select(tab.id)
                } label: {
                    HStack(spacing: 10) {
                        SiteIcon(tab: tab)
                        Text(tab.displayTitle)
                            .font(.system(size: 14, weight: tab.isActive ? .medium : .regular)).lineLimit(1)
                        Spacer(minLength: 0)
                    }.padding(.leading, 12 + CGFloat(min(6, tab.depth)) * 12)
                        .frame(maxHeight: .infinity).contentShape(Rectangle())
                }
                Button("Close Tab", systemImage: "xmark") { actions?.perform(.close(tab.id)) }
                    .labelStyle(.iconOnly).font(.system(size: 12, weight: .medium))
                    .frame(width: 36, height: 36).contentShape(Rectangle())
                    .opacity(state.touch || hovered == tab.id ? 1 : 0)
                    .allowsHitTesting(state.touch || hovered == tab.id)
            }
            .frame(height: PanelState.desktop ? 36 : 44)
            .background(
                .primary.opacity(tab.isActive ? 0.12 : hovered == tab.id ? 0.06 : 0), in: .rect(cornerRadius: 12)
            )
            .onHover { inside in hovered = inside ? tab.id : nil }
            .modifier(tabMenu(tab)).modifier(Region(state: state, space: space.id, key: "row" + tab.id))
        }
    }

    @State private var edges = CGPoint.zero

    var body: some View {
        GeometryReader { proxy in
            let height = proxy.size.height
            let fixed = PanelLayout.pinHeight(count: space.pinnedTabs.count, height: height, active: activePin, lifted: state.lifted)
            let reserved = fixed + (activePin ? 56 : 0)
            let viewport = max(1, height - reserved)
            let origin = state.top ? reserved : 0
            let row = state.integrated && space.id == state.model?.activeSpaceId && !activePin
                ? state.activeRow : nil
            let cut = RowOcclusion(row: row, origin: origin, height: viewport, overflow: edges)
            ZStack(alignment: .topLeading) {
                if fixed > 0 {
                    pins.frame(height: fixed).offset(y: state.top ? 0 : height - fixed)
                }
                tabs(origin: origin, height: viewport)
                    .frame(height: viewport)
                    .frame(height: max(0, viewport - cut.head - cut.tail),
                           alignment: cut.head > 0 ? .bottom : .top)
                    .clipped().fadeEdges(cut.start, cut.end, vertical: true)
                    .offset(y: origin + cut.head)
            }.frame(width: proxy.size.width, height: height, alignment: .topLeading)
        }.buttonStyle(.plain).coordinateSpace(name: "tabList")
    }

    private func tabs(origin: CGFloat, height: CGFloat) -> some View {
        ScrollViewReader { reader in
            ScrollView {
                VStack(spacing: 4) {
                    ForEach(space.treeTabs) { tab in row(tab).id(tab.id) }
                    Button {
                        actions?.handle(.newTab)
                    } label: {
                        Label("New Tab", systemImage: "plus")
                            .font(.system(size: 14, weight: .medium))
                            .frame(maxWidth: .infinity, minHeight: 40, alignment: .leading)
                            .padding(.leading, 12).contentShape(Rectangle())
                    }.foregroundStyle(.secondary).modifier(Region(state: state, space: space.id, key: "new" + space.id))
                }
            }.defaultScrollAnchor(state.top ? .top : .bottom)
                .scrollPosition($position)
                .onAppear {
                    if let offset = state.offsets[space.id] {
                        position.scrollTo(y: offset)
                    } else if space.id == state.model?.activeSpaceId, let id = state.model?.activeTabId {
                        reader.scrollTo(id)
                    }
                }
                .scrollIndicators(.hidden)
                .onScrollGeometryChange(for: CGRect.self) { geometry in
                    let visible = geometry.visibleRect
                    return CGRect(x: 0, y: visible.minY, width: geometry.contentSize.height, height: visible.height)
                } action: { _, metrics in
                    edges = CGPoint(x: metrics.minY, y: metrics.width - metrics.maxY)
                    if metrics.height > 0 { state.offsets[space.id] = max(0, metrics.minY) }
                    if space.id == state.model?.activeSpaceId {
                        state.activeRow = rowPosition(origin: origin, height: height)
                    }
                }
                .onChange(of: rowPosition(origin: origin, height: height), initial: true) { _, frame in
                    if space.id == state.model?.activeSpaceId { state.activeRow = frame }
                }
                .onChange(of: state.model?.activeTabId) { previous, id in
                    // Selecting a tab within a space should reveal it. Switching
                    // spaces must preserve the user's independent reading position.
                    if let id, space.treeTabs.contains(where: { $0.id == id }),
                       space.tabs.contains(where: { $0.id == previous }) { reader.scrollTo(id) }
                }
        }
    }

    // All rows have fixed metrics. Use the very same scroll sample to clip
    // the occluded region and position the live address field.
    private func rowPosition(origin: CGFloat, height: CGFloat) -> CGRect? {
        guard state.integrated, space.id == state.model?.activeSpaceId else { return nil }
        if activePin { return CGRect(x: 0, y: state.top ? origin - 56 : height + 4, width: 1, height: 52) }
        guard let index = space.treeTabs.firstIndex(where: { $0.id == state.model?.activeTabId }) else { return nil }
        let step: CGFloat = PanelState.desktop ? 40 : 48
        let content = CGFloat(space.treeTabs.count - 1) * step + 56 + 40
        let gravity = state.top ? 0 : max(0, height - content)
        return CGRect(x: 0, y: origin + gravity + CGFloat(index) * step - max(0, edges.x), width: 1, height: 52)
    }
}

// Reading the pager here keeps the glass, address editor and menus out of
// horizontal animation updates. Retain the adjacent scroll views across settlement.
private struct SpacePages: View {
    let state: PanelState
    let model: BrowserViewModel
    let list: CGRect

    @ViewBuilder private func page(_ space: SpaceSnapshot, swiping: Bool) -> some View {
        let tabs = TabList(state: state, space: space)
        tabs.equatable().scrollDisabled(swiping)
            // Keep the row layout stable while the divider and rail move.
            .frame(width: state.resizing ? 440 : nil, height: state.resizing ? state.safe.height : nil)
            .frame(width: list.width, height: list.height, alignment: state.top ? .topLeading : .bottomLeading)
            .clipped()
    }

    var body: some View {
        let pager = state.spaces
        let position = pager?.position ?? CGFloat(model.spaces.firstIndex { $0.id == model.activeSpaceId } ?? 0)
        let depth = min(24, abs(position - position.rounded()) * list.width)
        let swiping = pager?.input != nil || pager?.flying == true
        ZStack(alignment: .leading) {
            ForEach(Array(model.spaces.enumerated()), id: \.element.id) { index, space in
                let distance = CGFloat(index) - position
                if abs(distance) <= 1.5 && state.open > 0 {
                    page(space, swiping: swiping)
                        .offset(x: distance * (list.width + 12))
                        .allowsHitTesting(!swiping && space.id == model.activeSpaceId)
                        .accessibilityHidden(abs(distance) > 0.5)
                }
            }
        }.frame(width: list.width, height: list.height)
            .fadeEdges(depth, depth, vertical: false).clipped().position(x: list.midX, y: list.midY)
    }
}

private struct SpaceStrip: View {
    let state: PanelState
    let model: BrowserViewModel
    let g: PanelLayout
    var body: some View {
        let vertical = g.vertical
        let length = vertical ? g.strip.height : g.strip.width
        let step = g.stripStep
        let position =
            state.spaces?.position ?? CGFloat(model.spaces.firstIndex { $0.id == model.activeSpaceId } ?? 0)
        let full = model.spaces.allSatisfy { space in
            #if os(macOS)
                let font = NSFont.systemFont(ofSize: 13, weight: .medium)
            #else
                let font = UIFont.systemFont(ofSize: 13, weight: .medium)
            #endif
            return (space.name as NSString).size(withAttributes: [.font: font]).width <= (vertical ? g.strip.width - 8 : step - 8)
        }
        ZStack {
            Capsule().fill(Color.accentColor.opacity(0.19))
                .frame(width: vertical ? g.strip.width : min(g.strip.width - 6, step), height: 38)
                .offset(y: g.stripOffset)
            ForEach(0...model.spaces.count, id: \.self) { index in
                let d = (CGFloat(index) - position) * step + g.stripOffset
                if abs(d) < (length + step) / 2 {
                    Group {
                        if index == model.spaces.count {
                            Button("New Space", systemImage: "plus") { state.actions?.newSpace() }.labelStyle(
                                .iconOnly)
                        } else {
                            let space = model.spaces[index]
                            Button {
                                if space.id == model.activeSpaceId {
                                    state.actions?.handle(.tabs)
                                } else {
                                    state.actions?.switchSpace(space.id)
                                }
                            } label: {
                                Text(full ? space.name : String(space.name.prefix(1))).lineLimit(1)
                                    .frame(width: vertical ? g.strip.width : step, height: 42).contentShape(Rectangle())
                            }.accessibilityLabel(space.name).help(space.name)
                        }
                    }.offset(x: vertical ? 0 : d, y: vertical ? d : 0)
                }
            }
        }.buttonStyle(.plain).font(.system(size: 13, weight: .medium))
            .frame(width: g.strip.width, height: g.strip.height)
            .fadeEdges(
                position * step + (step - length) / 2 - g.stripOffset,
                (CGFloat(model.spaces.count) - position) * step + (step - length) / 2 + g.stripOffset, vertical: vertical
            )
            .clipped().contentShape(Rectangle())
            .background { Capsule().fill(.clear).glassEffect().opacity(1 - min(1, g.turn * 2)) }
            .scaleEffect(g.sideStrip != nil || g.top ? 1 : max(0.001, g.openness * 2 - 1))
            .position(x: g.strip.midX, y: g.strip.midY)
    }
}

public struct OnePanel<Page: View, Browser: View>: View {
    let state: PanelState
    let page: () -> Page
    let browser: () -> Browser
    public init(
        _ state: PanelState, @ViewBuilder page: @escaping () -> Page,
        @ViewBuilder browser: @escaping () -> Browser
    ) {
        self.state = state
        self.page = page
        self.browser = browser
    }
    private var actions: (any PanelActions)? { state.actions }

    public var body: some View {
        let g = state.layout
        ZStack(alignment: .topLeading) {
            if let model = state.model, state.bounds.width > 80 {
                if state.lifted {
                    Color.black.opacity(0.15 * g.openness).contentShape(Rectangle())
                        .onTapGesture { actions?.handle(.closeList) }
                }
                let shape = RoundedRectangle(cornerRadius: PanelLayout.radius)
                shape.fill(.clear).glassEffect(.regular, in: shape)
                    .overlay(alignment: .leading) {
                        if g.sideStrip == nil {
                            Rectangle().fill(.primary.opacity(0.055)).frame(width: g.rail.width)
                                .overlay(alignment: .trailing) { Divider() }.clipped()
                        }
                    }.clipShape(shape).at(g.panel).allowsHitTesting(false)
                if let side = g.sideStrip {
                    let leading = side.midX < state.bounds.midX
                    Rectangle().fill(.ultraThinMaterial)
                        .mask(LinearGradient(colors: [.black, .black, .clear],
                                             startPoint: leading ? .leading : .trailing,
                                             endPoint: leading ? .trailing : .leading))
                        .at(g.rail).allowsHitTesting(false)
                }
                SpacePages(state: state, model: model, list: g.list)
                    .accessibilityHidden(g.openness == 0)
                if g.dock < 1 {
                    Button {
                        actions?.handle(.closeList)
                    } label: {
                        Capsule().fill(.secondary.opacity(0.55)).frame(width: 40, height: 5)
                            .frame(width: g.handle.width, height: g.handle.height).contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityLabel("Close Tab List").at(g.handle).accessibilityHidden(
                        g.openness == 0)
                }
                if state.canResize {
                    Capsule().fill(.secondary.opacity(0.45)).frame(width: 4, height: 42)
                        .at(g.divider).accessibilityLabel("Resize Tab List")
                }
                toolbar(model, g)
                    .opacity(g.sideStrip != nil ? 1 : state.focused ? 0 : 1 - g.minimized)
                if state.focused {
                    Rectangle().fill(.ultraThinMaterial).contentShape(Rectangle())
                        .onTapGesture { actions?.handle(.dismiss) }
                }
                AddressBar(state: state, g: g, page: page)
            }
        }.frame(width: state.bounds.width, height: state.bounds.height)
            .coordinateSpace(name: "stage")
    }

    @ViewBuilder private func toolbar(_ model: BrowserViewModel, _ g: PanelLayout) -> some View {
        let titles = actions?.history ?? []
        let forward = model.selected?.canGoForward == true
        let back = Image(systemName: "chevron.backward")
            .frame(width: g.back.width, height: 44).contentShape(Capsule())
        Group {
            if titles.isEmpty && forward && !g.vertical {
                Menu {
                    Button("Forward", systemImage: "chevron.forward") { actions?.go(1) }
                } label: { back }.menuStyle(.button).menuIndicator(.hidden)
            } else {
                Button { actions?.go(-1) } label: { back }
            }
        }.buttonStyle(.plain).toolSurface(g.turn).accessibilityLabel("Back")
            .disabled(titles.isEmpty && (!forward || g.vertical))
            .contextMenu {
                if forward && !g.vertical { Button("Forward", systemImage: "chevron.forward") { actions?.go(1) } }
                ForEach(titles.indices, id: \.self) { i in Button(titles[i]) { actions?.go(-1 - i) } }
            }.opacity(titles.isEmpty && (!forward || g.vertical) ? 0.5 : 1).at(g.back)
        if forward && g.turn > 0.85 && state.showStrip {
            Button { actions?.go(1) } label: {
                Image(systemName: "chevron.forward").frame(width: g.forward.width, height: 44)
                    .contentShape(Capsule())
            }.buttonStyle(.plain).accessibilityLabel("Forward").toolSurface(1).at(g.forward)
        }
        if state.showStrip {
            SpaceStrip(state: state, model: model, g: g)
        }
        Menu {
            Menu("This Page", systemImage: "doc") { page() }
            Divider()
            browser()
        } label: {
            Image(systemName: "ellipsis").frame(width: g.more.width, height: 44).contentShape(Capsule())
        }.menuOrder(.fixed).menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
            .toolSurface(g.turn).accessibilityLabel("More").at(g.more)
    }
}

private extension View {
    func toolSurface(_ turn: CGFloat) -> some View {
        background {
            Capsule().fill(.primary.opacity(0.09 * turn))
                .background { Capsule().fill(.clear).glassEffect().opacity(1 - turn) }
        }
    }
}
