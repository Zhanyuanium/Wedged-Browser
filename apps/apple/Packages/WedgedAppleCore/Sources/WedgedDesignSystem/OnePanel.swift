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
    var history: [NavigationHistoryEntry] { get }
}

/// Shared by both native hosts. The active field and scroll view have stable
/// identities, including across width changes and interactive drawer pulls.
@MainActor @Observable public final class PanelState {
    public var model: BrowserViewModel? {
        didSet {
            if oldValue?.spaces.map(\.name) != model?.spaces.map(\.name) {
                let font = PanelFont.systemFont(ofSize: 13, weight: .medium)
                widestSpace = model?.spaces.reduce(CGFloat.zero) { width, space in
                    max(width, (space.name as NSString).size(withAttributes: [.font: font]).width)
                } ?? 0
            }
            if oldValue?.spaces.count != model?.spaces.count {
                let ids = Set(model?.spaces.map(\.id) ?? [])
                offsets = offsets.filter { ids.contains($0.key) }
                rows = rows.filter { ids.contains($0.key) }
            }
        }
    }
    fileprivate private(set) var widestSpace: CGFloat = 0
    // Measure once per short address. Never feed the animated text frame back into layout.
    @ObservationIgnored private var measuredLabel: (label: AddressLabel, width: CGFloat)?
    private var compactWidth: CGFloat {
        let label = AddressLabel(tab: model?.selected, fallback: text)
        if let measuredLabel, measuredLabel.label == label { return measuredLabel.width }
        let width = label.compactWidth
        measuredLabel = (label, width)
        return width
    }
    // A local row supplies the stationary stage's hit test even after a
    // re-grab. Scrolling it must not invalidate the whole panel.
    @ObservationIgnored fileprivate var rows: [String: CGRect] = [:]
    public var activeRow: CGRect? { model.flatMap { rows[$0.activeSpaceId] } }
    fileprivate var pageOwnsAddress: Bool { integrated && open == 1 && !focused }
    public var touch = true
    public var resizing: Bool { dock.tracking }

    public func dragSidebar(by delta: CGFloat) {
        var next = min(width, safe.width - 70)
        dock.drag(delta: delta, width: &next,
                  closedX: PanelLayout.closedGrip(bounds: bounds, safe: safe, desktop: Self.desktop),
                  inset: safe.minX + PanelLayout.unit)
        width = next
        toolbar.resize(width, at: CACurrentMediaTime())
    }

    public func releaseSidebar() -> Bool {
        dock.release(at: CACurrentMediaTime())
    }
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
    public var standalone = false
    public var reveal: CGFloat?
    public weak var actions: (any PanelActions)?
    fileprivate struct ScrollOffsets {
        var pinned: CGFloat?
        var regular: CGFloat?
    }
    @ObservationIgnored fileprivate var offsets: [String: ScrollOffsets] = [:]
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
            activePin: model?.selected?.isPinned == true, expansion: expansion, compactWidth: shrink > 0 && !focused ? compactWidth : 80,
            standalone: standalone, reveal: reveal)
    }
    #if os(macOS)
        fileprivate typealias PanelFont = NSFont
        static let desktop = true
    #else
        fileprivate typealias PanelFont = UIFont
        static let desktop = false
    #endif
    public var canResize: Bool { wide && actions?.store.sidebarCollapsible == true }
    // The iOS reveal pan lives on the common ancestor. Keep the collapsed
    // rail free of the divider and leave edge taps with WebKit.
    fileprivate var dividerInteractive: Bool { canResize && (Self.desktop || dock.docked) }
    public var showStrip: Bool {
        let g = layout
        return g.hasStrip && (g.sideStrip != nil || g.minimized < 0.5)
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

private struct SpacePage<Menu: View>: View, Equatable {
    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.state === rhs.state && lhs.space == rhs.space
    }

    @State private var position = ScrollPosition()
    @State private var pinPosition = ScrollPosition()
    @State private var rowOffset: CGFloat = 0
    @State private var edges = CGPoint.zero
    let page: () -> Menu
    let state: PanelState
    let space: SpaceSnapshot
    @State private var hovered: String?
    private var actions: (any PanelActions)? { state.actions }

    private func tabMenu(_ tab: TabNodeSnapshot) -> TabMenu {
        TabMenu(tab, store: actions?.store, perform: { actions?.perform($0) }, report: { actions?.report($0) })
    }

    private func pins(selection: String?) -> some View {
        ScrollView {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 4), spacing: 8) {
                ForEach(space.pinnedTabs) { tab in
                    Button {
                        actions?.select(tab.id)
                    } label: {
                        SiteIcon(url: URL.web(tab.url), store: actions?.store, local: tab.isLocalProject == true)
                            .frame(maxWidth: .infinity, minHeight: 40)
                            .background(
                                tab.id == selection ? Color.accentColor.opacity(0.24) : .primary.opacity(0.07),
                                in: .capsule)
                    }.help(tab.displayTitle).accessibilityLabel(tab.displayTitle).modifier(tabMenu(tab))
                }
            }
        }.scrollBounceBehavior(.basedOnSize).scrollIndicators(.hidden).scrollEdges()
            .scrollPosition($pinPosition)
            .onAppear {
                if let offset = state.offsets[space.id]?.pinned { pinPosition.scrollTo(y: offset) }
            }
            .onScrollGeometryChange(for: CGFloat.self) { max(0, $0.visibleRect.minY) } action: { _, y in
                state.offsets[space.id, default: .init()].pinned = y
            }

    }

    @ViewBuilder private func row(_ tab: TabNodeSnapshot, selection: String?, height: CGFloat) -> some View {
        if state.integrated && tab.id == selection {
            Color.clear.frame(height: 52)
        } else {
            HStack(spacing: 8) {
                Button {
                    actions?.select(tab.id)
                } label: {
                    HStack(spacing: 8) {
                        SiteIcon(url: URL.web(tab.url), store: actions?.store, local: tab.isLocalProject == true)
                        Text(tab.displayTitle)
                            .font(.system(size: 14, weight: tab.id == selection ? .medium : .regular)).lineLimit(1)
                        Spacer(minLength: 0)
                    }.padding(.leading, 12 + CGFloat(min(6, tab.depth)) * 12)
                        .frame(maxHeight: .infinity).contentShape(Rectangle())
                }
                Button(chromeText("tab.close"), systemImage: "xmark") { actions?.perform(.close(tab.id)) }
                    .labelStyle(.iconOnly).font(.system(size: 12, weight: .medium))
                    .frame(width: 36, height: min(height, 36)).contentShape(Rectangle())
                    .opacity(state.touch || hovered == tab.id ? 1 : 0)
                    .allowsHitTesting(state.touch || hovered == tab.id)
            }
            .frame(height: height)
            .background(
                .primary.opacity(tab.id == selection ? 0.12 : hovered == tab.id ? 0.06 : 0), in: .rect(cornerRadius: 12)
            )
            .onHover { inside in hovered = inside ? tab.id : nil }
            .modifier(tabMenu(tab))
        }
    }

    var body: some View {
        let selected = space.pageSelection
        let activePin = selected?.isPinned == true
        let index = space.treeTabs.firstIndex { $0.id == selected?.id }
        GeometryReader { proxy in
            let height = proxy.size.height
            let metrics = TabListMetrics(height: height, desktop: PanelState.desktop, top: state.top,
                                         lifted: state.lifted, pins: space.pinnedTabs.count,
                                         merged: state.integrated, activePin: activePin)
            let row = state.integrated ? metrics.row(index: index, count: space.treeTabs.count, scrollY: rowOffset) : nil
            let cut = RowOcclusion(row: activePin ? nil : row, origin: metrics.origin,
                                   height: metrics.viewport, overflow: edges)
            ZStack(alignment: .topLeading) {
                if metrics.pinHeight > 0 {
                    pins(selection: selected?.id)
                        .frame(height: metrics.pinHeight)
                        .offset(y: state.top ? 0 : height - metrics.pinHeight)
                }
                tabs(selection: selected?.id, selectedIndex: index, rowHeight: metrics.rowHeight, metricsHeight: metrics.viewport)
                    .frame(height: metrics.viewport)
                    .frame(height: max(0, metrics.viewport - cut.head - cut.tail),
                           alignment: cut.head > 0 ? .bottom : .top)
                    .clipped().fadeEdges(cut.start, cut.end, vertical: true)
                    .offset(y: metrics.origin + cut.head)
                if state.pageOwnsAddress {
                    AddressContent(state: state, tab: selected, merged: true)
                        .frame(width: proxy.size.width, height: 52)
                        .glassEffect(.regular, in: .capsule).contentShape(.capsule)
                        .contextMenu { page() }
                        .offset(y: metrics.dockedY(row))
                }
            }
            .frame(width: proxy.size.width, height: height, alignment: .topLeading)
            .onChange(of: row, initial: true) { _, value in state.rows[space.id] = value }
        }.buttonStyle(.plain)
    }

    private func tabs(selection: String?, selectedIndex: Int?, rowHeight: CGFloat, metricsHeight: CGFloat) -> some View {
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(spacing: TabListMetrics.spacing) {
                    ForEach(space.treeTabs) { tab in
                        row(tab, selection: selection, height: rowHeight)
                    }
                    Button {
                        actions?.handle(.newTab)
                    } label: {
                        Label(chromeText("tab.new"), systemImage: "plus")
                            .font(.system(size: 14, weight: .medium))
                            .frame(maxWidth: .infinity, minHeight: TabListMetrics.newTabHeight, alignment: .leading)
                            .padding(.leading, 12).contentShape(Rectangle())
                    }.foregroundStyle(.secondary)
                }
            }.defaultScrollAnchor(state.top ? .top : .bottom)
                .scrollPosition($position)
                .onAppear {
                    if let offset = state.offsets[space.id]?.regular {
                        position.scrollTo(y: offset)
                    } else if let selection, space.treeTabs.contains(where: { $0.id == selection }) {
                        reader.scrollTo(selection)
                    }
                }
                .scrollIndicators(.hidden)
                .onScrollGeometryChange(for: CGPoint.self) { geometry in
                    let visible = geometry.visibleRect
                    return CGPoint(x: visible.minY, y: geometry.contentSize.height - visible.maxY)
                } action: { _, value in
                    // Between the fades only a moving merged row needs updates.
                    if state.integrated, let selectedIndex {
                        // The active row can only move inside this viewport.
                        // Keep just the first 24 pt beyond each docking edge.
                        let anchor = CGFloat(selectedIndex) * (rowHeight + TabListMetrics.spacing)
                        let y = min(anchor + 24, max(anchor + 52 - metricsHeight - 24, value.x))
                        if rowOffset != y { rowOffset = y }
                    }
                    let next = CGPoint(x: min(24, value.x), y: min(24, value.y))
                    state.offsets[space.id, default: .init()].regular = max(0, value.x)
                    if edges != next { edges = next }
                }
                .onChange(of: state.integrated) { _, _ in
                    rowOffset = state.offsets[space.id]?.regular ?? 0
                }
                .onChange(of: selection) { _, id in
                    rowOffset = state.offsets[space.id]?.regular ?? 0
                    if let id, space.treeTabs.contains(where: { $0.id == id }) { reader.scrollTo(id) }
                }
        }
    }
}

// Only the track observes horizontal progress. Each stable space ID owns
// the complete vertical page, including its pinned block and sticky address.
private struct SpacePages<Menu: View>: View {
    let state: PanelState
    let model: BrowserViewModel
    let list: CGRect
    let page: () -> Menu

    var body: some View {
        let pager = state.spaces
        let position = pager?.position ?? CGFloat(model.spaces.firstIndex { $0.id == model.activeSpaceId } ?? 0)
        let window = SpacePageWindow(position: position, count: model.spaces.count, width: list.width)
        let swiping = pager?.input != nil || pager?.flying == true
        ZStack(alignment: .leading) {
            ForEach(Array(model.spaces[window.indices].enumerated()), id: \.element.id) { local, space in
                let index = window.indices.lowerBound + local
                SpacePage(page: page, state: state, space: space)
                    .equatable()
                    // Freeze row layout during sidebar resize, then reflow once.
                    .frame(width: state.resizing ? 440 : nil, height: state.resizing ? state.safe.height : nil)
                    .frame(width: list.width, height: list.height, alignment: state.top ? .topLeading : .bottomLeading)
                    .clipped()
                    .offset(x: window.offset(index))
                    .allowsHitTesting(!swiping && space.id == model.activeSpaceId)
                    .accessibilityHidden(index != window.center)
            }
        }.frame(width: list.width, height: list.height)
            .scrollDisabled(swiping)
            .fadeEdges(window.fade, window.fade, vertical: false).clipped().position(x: list.midX, y: list.midY)
    }
}

private struct SpaceStrip: View {
    let state: PanelState
    let model: BrowserViewModel
    let g: PanelLayout
    @State private var hovered: Int?
    // Bound the working set by the longest possible viewport, independent
    // of the animated clip. Folding must never insert or remove a button.
    private func indices(around position: CGFloat) -> ClosedRange<Int> {
        let radius = Int(ceil(max(state.safe.height, state.safe.width) / 88)) + 1
        let center = min(model.spaces.count, max(0, Int(position.rounded())))
        return max(0, center - radius)...min(model.spaces.count, center + radius)
    }

    var body: some View {
        let vertical = g.vertical
        let length = vertical ? g.strip.height : g.strip.width
        let step = g.stripStep
        let position =
            state.spaces?.position ?? CGFloat(model.spaces.firstIndex { $0.id == model.activeSpaceId } ?? 0)
        let full = state.widestSpace <= g.stripCell - 8
        ZStack {
            Capsule().fill(Color.accentColor.opacity(0.19))
                .frame(width: g.stripCell, height: 38)
                .offset(y: g.stripOffset)
            ForEach(indices(around: position), id: \.self) { index in
                let point = g.stripPosition(CGFloat(index) - position)
                Group {
                    if index == model.spaces.count {
                        Button(chromeText("space.new"), systemImage: "plus") { state.actions?.newSpace() }
                            .labelStyle(.iconOnly)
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
                                .frame(width: g.stripCell, height: 42).contentShape(Rectangle())
                        }.accessibilityLabel(space.name).help(space.name)
                            .background(.primary.opacity(hovered == index && space.id != model.activeSpaceId ? 0.08 : 0), in: .capsule)
                            .onHover { inside in hovered = inside ? index : nil }
                    }
                }.offset(x: point.x, y: point.y)
                    .accessibilityHidden(abs(vertical ? point.y : point.x) >= (length + step) / 2)
            }
        }.buttonStyle(.plain).font(.system(size: 13, weight: .medium))
            .frame(width: g.strip.width, height: g.strip.height)
            .fadeEdges(
                position * step + (step - length) / 2 - g.stripOffset,
                (CGFloat(model.spaces.count) - position) * step + (step - length) / 2 + g.stripOffset, vertical: vertical
            )
            .clipped().contentShape(Rectangle())
            .background {
                // Keep glass at its resting size. Only transform the shell,
                // never stretch the material to the height of the rail.
                Capsule().fill(.clear).frame(width: g.stripShellWidth, height: 44)
                    .glassEffect().scaleEffect(x: g.strip.width / g.stripShellWidth, y: 1)
                    .opacity(1 - min(1, g.turn * 2))
            }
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
                let shape = ConcentricRectangle(corners: g.dock > 0
                    ? .concentric : .fixed(PanelLayout.radius), isUniform: true)
                shape.fill(.clear).glassEffect(.regular, in: shape)
                    .overlay(alignment: .leading) {
                        if g.sideStrip == nil {
                            Rectangle().fill(.primary.opacity(0.055)).frame(width: g.rail.width)
                                .overlay(alignment: .trailing) {
                                    Rectangle().fill(.separator).frame(width: 1).frame(maxHeight: .infinity)
                                }
                                .clipped()
                        }
                    }.clipShape(shape).at(g.panel).opacity(g.openness == 0 ? 0 : 1).allowsHitTesting(false)
                if let side = g.sideStrip {
                    let leading = side.midX < state.bounds.midX
                    Rectangle().fill(.ultraThinMaterial)
                        .mask(LinearGradient(colors: [.black, .black, .clear],
                                             startPoint: leading ? .leading : .trailing,
                                             endPoint: leading ? .trailing : .leading))
                        .at(g.rail).allowsHitTesting(false)
                }
                if g.openness > 0 {
                    SpacePages(state: state, model: model, list: g.list, page: page)
                }
                if g.dock < 1 {
                    Button {
                        actions?.handle(.closeList)
                    } label: {
                        Capsule().fill(.secondary.opacity(0.55)).frame(width: 40, height: 5)
                            .frame(width: g.handle.width, height: g.handle.height).contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityLabel(chromeText("more.closeTabList")).at(g.handle).accessibilityHidden(
                        g.openness == 0)
                }
                if state.dividerInteractive {
                    Capsule().fill(.secondary.opacity(0.45)).frame(width: 4, height: 42)
                        .at(g.divider).opacity(1 - g.turn).accessibilityLabel(chromeText("a11y.resizeTabList"))
                }
                toolbar(model, g)
                    .opacity(g.sideStrip != nil ? 1 : state.focused ? 0 : 1 - g.minimized)
                    .allowsHitTesting(g.sideStrip != nil || g.minimized < 0.5)
                    .accessibilityHidden(g.sideStrip == nil && g.minimized >= 0.5)
                if state.focused {
                    Rectangle().fill(.ultraThinMaterial).contentShape(Rectangle())
                        .onTapGesture { actions?.handle(.dismiss) }
                }
                if !state.pageOwnsAddress {
                    AddressBar(state: state, g: g, page: page)
                }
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
                    Button(chromeText("nav.forward"), systemImage: "chevron.forward") { actions?.go(1) }
                } label: { back }.menuStyle(.button).menuIndicator(.hidden)
            } else {
                Button { actions?.go(-1) } label: { back }
            }
        }.buttonStyle(.plain).toolSurface(g.turn).accessibilityLabel(chromeText("nav.back"))
            .disabled(titles.isEmpty && (!forward || g.vertical))
            .contextMenu {
                if forward && !g.vertical { Button(chromeText("nav.forward"), systemImage: "chevron.forward") { actions?.go(1) } }
                ForEach(titles.indices, id: \.self) { i in Button(titles[i].title) { actions?.go(-1 - i) } }
            }.opacity(titles.isEmpty && (!forward || g.vertical) ? 0.5 : 1).at(g.back)
        if forward && g.hasStrip {
            Button { actions?.go(1) } label: {
                Image(systemName: "chevron.forward").frame(width: g.forward.width, height: 44)
                    .contentShape(Capsule())
            }.buttonStyle(.plain).accessibilityLabel(chromeText("nav.forward")).toolSurface(1).at(g.forward)
                .opacity(max(0, (g.turn - 0.85) / 0.15)).allowsHitTesting(g.turn > 0.85)
                .accessibilityHidden(g.turn <= 0.85)
        }
        if g.hasStrip {
            SpaceStrip(state: state, model: model, g: g)
        }
        Menu {
            browser()
        } label: {
            Image(systemName: "ellipsis").frame(width: g.more.width, height: 44).contentShape(Capsule())
        }.menuOrder(.fixed).menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
            .toolSurface(g.turn).accessibilityLabel(chromeText("menu.more")).at(g.more)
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
