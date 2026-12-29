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
    public var model: BrowserViewModel?
    public var activeRow: CGRect?
    public var touch = true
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
    public var open: CGFloat = 0
    public var shrink: CGFloat = 0
    public var status = CGRect.zero
    public var keyboard: CGFloat?
    public var island = false
    public weak var actions: (any PanelActions)?
    @ObservationIgnored public var regions: [String: CGRect] = [:]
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
            status: status)
    }
    #if os(macOS)
        static let desktop = true
    #else
        static let desktop = false
    #endif
    public var showStrip: Bool { layout.sideStrip != nil || open > 0 || (top && !wide) }
    public func hits(_ p: CGPoint) -> Bool {
        let g = layout
        return focused || g.hit.contains(p) || (open > 0 && (!wide || g.panel.contains(p)))
            || (wide && g.divider.contains(p)) || g.sideStrip?.contains(p) == true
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
    let key: String
    func body(content: Content) -> some View {
        content.onGeometryChange(for: CGRect.self) {
            $0.frame(in: .named("stage"))
        } action: {
            state.regions[key] = $0
        }.onDisappear { state.regions[key] = nil }
    }
}

private struct TabList: View {
    let state: PanelState
    let space: SpaceSnapshot
    @State private var hovered: String?
    private var actions: (any PanelActions)? { state.actions }

    private func tabMenu(_ tab: TabNodeSnapshot) -> TabMenu {
        TabMenu(tab, store: actions?.store, perform: { actions?.perform($0) }, report: { actions?.report($0) })
    }

    @ViewBuilder var pins: some View {
        if !space.pinnedTabs.isEmpty {
            if !state.top, state.integrated, let pin = space.pinnedTabs.first(where: \.isActive) { row(pin) }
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
                    }.help(tab.title).accessibilityLabel(tab.title).modifier(tabMenu(tab))
                }
            }.modifier(Region(state: state, key: "pins" + space.id))
            if state.top, state.integrated, let pin = space.pinnedTabs.first(where: \.isActive) { row(pin) }
        }
    }

    @ViewBuilder func row(_ tab: TabNodeSnapshot) -> some View {
        if state.integrated && tab.id == state.model?.activeTabId {
            Color.clear.frame(height: 52)
                .onGeometryChange(for: CGRect.self) {
                    $0.frame(in: .named(space.id))
                } action: { frame in
                    if state.model?.activeTabId == tab.id { state.activeRow = frame }
                }
        } else {
            HStack(spacing: 4) {
                Button {
                    actions?.select(tab.id)
                } label: {
                    HStack(spacing: 10) {
                        SiteIcon(tab: tab)
                        Text(tab.title.isEmpty || tab.url == "about:blank" ? "New Tab" : tab.title)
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
            .modifier(tabMenu(tab)).modifier(Region(state: state, key: "row" + tab.id))
        }
    }

    var body: some View {
        ScrollViewReader { reader in
            ScrollView {
                VStack(spacing: 4) {
                    if state.top { pins }
                    ForEach(space.treeTabs) { tab in row(tab).id(tab.id) }
                    Button {
                        actions?.handle(.newTab)
                    } label: {
                        Label("New Tab", systemImage: "plus")
                            .font(.system(size: 14, weight: .medium))
                            .frame(maxWidth: .infinity, minHeight: 40, alignment: .leading)
                            .padding(.leading, 12).contentShape(Rectangle())
                    }.foregroundStyle(.secondary).modifier(Region(state: state, key: "new" + space.id))
                    if !state.top { pins }
                }
            }.defaultScrollAnchor(state.top ? .top : .bottom)
                .scrollIndicators(.hidden).scrollEdges().coordinateSpace(name: space.id)
                .onChange(of: state.model?.activeTabId, initial: true) { _, id in
                    if let id, space.treeTabs.contains(where: { $0.id == id }) { reader.scrollTo(id) }
                }
        }.buttonStyle(.plain)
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
            return (space.name as NSString).size(withAttributes: [.font: font]).width <= (vertical ? 36 : step - 8)
        }
        ZStack {
            Capsule().fill(Color.accentColor.opacity(0.19))
                .frame(width: vertical ? 38 : min(g.strip.width - 6, step), height: 38)
            ForEach(0...model.spaces.count, id: \.self) { index in
                let d = (CGFloat(index) - position) * step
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
                                    .frame(width: vertical ? 42 : step, height: 42).contentShape(Rectangle())
                            }.accessibilityLabel(space.name).help(space.name)
                        }
                    }.offset(x: vertical ? 0 : d, y: vertical ? d : 0)
                }
            }
        }.buttonStyle(.plain).font(.system(size: 13, weight: .medium))
            .frame(width: g.strip.width, height: g.strip.height)
            .fadeEdges(
                position * step + (step - length) / 2,
                (CGFloat(model.spaces.count) - position) * step + (step - length) / 2, vertical: vertical
            )
            .clipShape(.capsule).contentShape(.capsule)
            .glassEffect(.regular, in: .capsule)
            .scaleEffect(g.sideStrip != nil || g.top && !g.wide ? 1 : max(0.001, g.openness))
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
                RoundedRectangle(cornerRadius: 26).fill(.clear)
                    .glassEffect(.regular, in: .rect(cornerRadius: 26)).at(g.panel)
                pages(model, g).accessibilityHidden(g.openness == 0)
                if !g.wide {
                    Button {
                        actions?.handle(.tabs)
                    } label: {
                        Capsule().fill(.secondary.opacity(0.55)).frame(width: 40, height: 5)
                            .frame(width: 100, height: 28).contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityLabel("Close Tab List").at(g.handle).accessibilityHidden(
                        g.openness == 0)
                } else {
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
            .animation(.interactiveSpring(), value: state.wide && state.open > 0)
            .coordinateSpace(name: "stage")
    }

    private func pages(_ model: BrowserViewModel, _ g: PanelLayout) -> some View {
        let z = state.spaces?.position ?? CGFloat(model.spaces.firstIndex { $0.id == model.activeSpaceId } ?? 0)
        let depth = min(24, abs(z - z.rounded()) * g.list.width)
        return ZStack {
            ForEach(Array(model.spaces.enumerated()), id: \.element.id) { i, space in
                let distance = CGFloat(i) - z
                if abs(distance) < 1 {
                    TabList(state: state, space: space)
                        .frame(width: g.list.width, height: g.list.height)
                        .offset(x: distance * (g.list.width + 12))
                        .accessibilityHidden(abs(distance) > 0.5)
                }
            }
        }.frame(width: g.list.width, height: g.list.height)
            .fadeEdges(depth, depth, vertical: false).clipped().position(x: g.list.midX, y: g.list.midY)
    }

    @ViewBuilder private func toolbar(_ model: BrowserViewModel, _ g: PanelLayout) -> some View {
        let titles = actions?.history ?? []
        let forward = model.selected?.canGoForward == true
        Button {
            actions?.go(-1)
        } label: {
            Image(systemName: "chevron.backward").frame(width: 44, height: 44).contentShape(Circle())
        }.buttonStyle(.plain).glassEffect().accessibilityLabel("Back")
            .disabled(titles.isEmpty && !forward)
            .contextMenu {
                if forward && !g.vertical { Button("Forward", systemImage: "chevron.forward") { actions?.go(1) } }
                ForEach(titles.indices, id: \.self) { i in Button(titles[i]) { actions?.go(-1 - i) } }
            }.opacity(titles.isEmpty ? 0.5 : 1).at(g.back)
        if forward && g.vertical && state.showStrip {
            Button("Forward", systemImage: "chevron.forward") { actions?.go(1) }
                .buttonStyle(.plain).labelStyle(.iconOnly).frame(width: 44, height: 44)
                .glassEffect().at(g.forward)
        }
        if state.showStrip {
            SpaceStrip(state: state, model: model, g: g)
        }
        Menu {
            Menu("This Page", systemImage: "doc") { page() }
            Divider()
            browser()
        } label: {
            Image(systemName: "ellipsis").frame(width: 44, height: 44).contentShape(Circle())
        }.menuOrder(.fixed).menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
            .glassEffect().accessibilityLabel("More").at(g.more)
    }
}
