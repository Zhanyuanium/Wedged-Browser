import SwiftUI
import WedgedCoreBridge
import WedgedMotion

public enum AddressIntent: Sendable {
    case focus, dismiss
    case edit(String)
    case submit(String)
    case choose(OmniBarSuggestion)
    case tabs, closeList, newTab, reload, restore
}

@MainActor
public protocol AddressBarInteraction {
    func handle(_ intent: AddressIntent)
}

public struct GlassChrome<Content: View>: View {
    private let radius: CGFloat
    private let content: Content

    public init(radius: CGFloat, @ViewBuilder content: () -> Content) {
        self.radius = radius
        self.content = content()
    }

    public var body: some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        content
            .background(.background.opacity(0.24), in: shape)
            .glassEffect(.regular, in: shape)
            .overlay {
                shape.strokeBorder(
                    LinearGradient(
                        colors: [.white.opacity(0.3), .primary.opacity(0.15)],
                        startPoint: .top, endPoint: .bottom),
                    lineWidth: 1)
            }
            .shadow(color: .black.opacity(0.2), radius: 16, x: 0, y: 6)
    }
}

public struct SuggestionPanel: View {
    let store: BrowserStore?
    let rows: [OmniBarSuggestion]
    let visible: Bool
    let above: Bool
    let choose: (OmniBarSuggestion) -> Void

    public init(
        store: BrowserStore? = nil, rows: [OmniBarSuggestion], visible: Bool, above: Bool,
        choose: @escaping (OmniBarSuggestion) -> Void
    ) {
        self.store = store
        self.rows = rows
        self.visible = visible
        self.above = above
        self.choose = choose
    }

    public var body: some View {
        GlassChrome(radius: 20) {
            ScrollView {
                LazyVStack(spacing: 4) {
                    ForEach(rows) { row in
                        Button {
                            choose(row)
                        } label: {
                            HStack(spacing: 8) {
                                if row.kind == .history || row.kind == .openTab {
                                    SiteIcon(url: URL.web(row.urlOrAction), store: store)
                                }
                                VStack(alignment: .leading) {
                                    Text(row.title).lineLimit(1)
                                    Text(row.subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(8)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }.padding(8)
            }
        }
        .scrollEdges()
        .compositingGroup()
        .opacity(visible ? 1 : 0)
        .scaleEffect(visible ? 1 : 0.96)
        .offset(y: visible ? 0 : (above ? 10 : -10))
        .allowsHitTesting(visible)
        .accessibilityHidden(!visible)
    }
}

struct SiteIcon: View {
    let url: URL?
    let store: BrowserStore?
    var local = false

    var body: some View {
        let image = url.flatMap { store?.icons.artwork(for: $0)?.image }
        ZStack {
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFit()
            } else {
                Image(systemName: local ? "folder" : "globe").foregroundStyle(.secondary)
            }
        }.frame(width: 18, height: 18)
            .animation(.easeIn(duration: 0.15), value: image != nil)
            .accessibilityLabel(chromeText("a11y.siteIcon"))
    }
}

@MainActor struct AddressLabel: Equatable {
    let text: String
    let insecure: Bool

    init(tab: TabNodeSnapshot?, fallback: String, new: Bool = false) {
        let value = new ? chromeText("tab.new") : tab?.shortAddress ?? fallback
        text = value.isEmpty || value == "about:blank" ? chromeText("address.placeholder") : value
        insecure = URL.web(tab?.url)?.scheme == "http" && tab?.isLocalProject != true
    }

    static let smallFont: CGFloat = 11
    var side: CGFloat { insecure ? 24 : 10 }
    var compactWidth: CGFloat {
        #if os(macOS)
            let font = NSFont.systemFont(ofSize: Self.smallFont)
        #else
            let font = UIFont.systemFont(ofSize: Self.smallFont)
        #endif
        let width = (text as NSString).size(withAttributes: [.font: font]).width
        return ceil(width) + 2 * side + 2
    }
}

struct AddressBar<Page: View>: View {
    let state: PanelState
    let g: PanelLayout
    let page: () -> Page
    private var actions: (any PanelActions)? { state.actions }

    var body: some View {
        let r = g.bar
        let visible = state.focused && !state.suggestions.isEmpty
        let flat = g.dock > 0.5 && g.openness > 0.6 && !state.focused
        let shadowOpacity = state.focused ? 0.22 : (flat ? 0 : 0.16 * Double(1 - g.minimized * 0.45))
        let shadowRadius: CGFloat = state.focused ? 18 : 10
        let shadowY: CGFloat = state.focused ? 7 : 4
        ZStack(alignment: .topLeading) {
            SuggestionPanel(store: actions?.store, rows: state.suggestions, visible: visible, above: g.above) {
                actions?.handle(.choose($0))
            }.at(g.suggestions).animation(.interactiveSpring(), value: visible)
            if g.minimized > 0 {
                Color.clear.contentShape(Capsule()).at(g.hit)
                    .onTapGesture { actions?.handle(.restore) }
            }
            ForEach(-1...1, id: \.self) { slot in
                let slice = g.slice(slot: slot, progress: state.tabs?.progress ?? 0)
                if !slice.isNull && slice.width > 0 {
                    let id = state.tabs?.slots[slot + 1] ?? state.model?.activeTabId
                    let tab = state.model?.selectedSpace?.tabs.first { $0.id == id }
                    AddressContent(state: state, tab: tab, merged: g.merged, minimized: g.minimized,
                                   new: id == BrowserViewModel.newTabSlot, editable: slot == 0)
                        .frame(width: r.width, height: r.height)
                        .frame(width: slice.width, height: slice.height)
                        .background(
                            flat
                                ? AnyShapeStyle(.primary.opacity(0.065))
                                : AnyShapeStyle(.background.opacity(state.focused ? 0.48 : 0.2)),
                            in: .capsule
                        )
                        .clipShape(.capsule)
                        .glassEffect(.regular, in: .capsule)
                        .overlay {
                            Capsule().strokeBorder(
                                LinearGradient(
                                    colors: [
                                        .white.opacity(state.focused ? 0.36 : flat ? 0.14 : 0.28),
                                        .primary.opacity(state.focused ? 0.2 : 0.14),
                                    ],
                                    startPoint: .top, endPoint: .bottom),
                                lineWidth: 1)
                        }
                        .shadow(color: .black.opacity(shadowOpacity), radius: shadowRadius, x: 0, y: shadowY)
                        .contentShape(.capsule)
                        .contextMenu { if !state.focused { page() } }
                        .position(x: slice.midX, y: slice.midY)
                }
            }
        }
        .frame(width: state.bounds.width, height: state.bounds.height)
        .animation(.interactiveSpring(), value: state.focused)
        .animation(.interactiveSpring(), value: state.keyboard)
        .animation(.interactiveSpring(), value: state.model?.activeTabId)
    }
}

/// Shared face for a floating capsule and the live row owned by a space.
struct AddressContent: View {
    let state: PanelState
    let tab: TabNodeSnapshot?
    let merged: Bool
    var minimized: CGFloat = 0
    var new = false
    var editable = false
    @FocusState private var editing: Bool
    @State private var draft = ""
    @State private var hovered = false
    private var actions: (any PanelActions)? { state.actions }

    var body: some View {
        let label = AddressLabel(tab: tab, fallback: editable ? state.text : "", new: new)
        let bad = label.insecure
        let t = minimized
        let side = 42 * (1 - t) + label.side * t
        HStack(spacing: 0) {
            Group {
                if bad {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.system(size: 15 - 5 * t)).foregroundStyle(.red).accessibilityLabel(chromeText("address.notSecure"))
                } else if new {
                    Image(systemName: "plus")
                } else {
                    SiteIcon(url: URL.web(tab?.url), store: actions?.store, local: tab?.isLocalProject == true)
                }
            }.frame(width: side).opacity(bad ? 1 : 1 - t)
            if editable && state.focused {
                TextField(
                    chromeText("address.placeholder"),
                    text: Binding(
                        get: { draft },
                        set: {
                            draft = $0
                            actions?.handle(.edit($0))
                        })
                )
                .textFieldStyle(.plain).focused($editing).onSubmit { actions?.handle(.submit(draft)) }
                .onChange(of: editing) { _, value in if !value && state.focused { actions?.handle(.dismiss) } }
                .onExitAddress { actions?.handle(.dismiss) }
                Button(chromeText("common.cancel"), systemImage: "xmark.circle.fill") {
                    actions?.handle(.dismiss)
                }.labelStyle(.iconOnly).frame(width: 42, height: 44)
            } else {
                Button {
                    guard !state.suppressAddressTap else { return }
                    actions?.handle(t > 0.5 ? .restore : .focus)
                } label: {
                    VStack(alignment: merged ? .leading : .center, spacing: 1) {
                        if merged {
                            Text(tab?.displayTitle ?? chromeText("tab.new")).font(
                                .system(size: 14, weight: .medium)
                            ).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                        }
                        Text(verbatim: label.text).lineLimit(1).truncationMode(.tail)
                            .font(.system(size: merged ? 12 : 15 + (AddressLabel.smallFont - 15) * t))
                            .frame(maxWidth: .infinity, alignment: merged ? .leading : .center)
                            .foregroundStyle(bad ? Color.red : merged ? .secondary : .primary)
                    }.frame(maxWidth: .infinity, maxHeight: .infinity)
                        .contentShape(Rectangle())
                }.accessibilityIdentifier("Address")
                    .accessibilityLabel(chromeText("a11y.addressBar"))
                    .accessibilityValue(label.text)
                Button(chromeText("nav.reload"), systemImage: "arrow.clockwise") { actions?.handle(.reload) }
                    .labelStyle(.iconOnly).frame(width: side).opacity(new ? 0 : 1 - t)
                    .allowsHitTesting(!new && t < 0.5)
                if merged, let tab {
                    Button(chromeText("tab.close"), systemImage: "xmark") { actions?.perform(.close(tab.id)) }
                        .labelStyle(.iconOnly).frame(width: 34).opacity(state.touch || hovered ? 1 : 0)
                        .allowsHitTesting(state.touch || hovered)
                }
            }
        }.buttonStyle(.plain).font(.system(size: 15))
        .onHover { hovered = $0 }
        .onChange(of: editable && state.focused, initial: true) { _, value in
            if value { draft = state.text }
            editing = value
        }
    }
}

extension View {
    @ViewBuilder fileprivate func onExitAddress(_ cancel: @escaping () -> Void) -> some View {
        #if os(macOS)
            onExitCommand(perform: cancel)
        #else
            keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled().submitLabel(.go)
        #endif
    }
}
