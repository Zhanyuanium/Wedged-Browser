import SwiftUI
import WedgedCoreBridge
import WedgedMotion

public enum AddressBarState: Sendable {
    case wideDocked, wideFocused, narrowCapsule, narrowFocused

    public init(wide: Bool, focused: Bool) {
        self = wide ? (focused ? .wideFocused : .wideDocked) : (focused ? .narrowFocused : .narrowCapsule)
    }

    public var focused: Bool { self == .wideFocused || self == .narrowFocused }
    public var narrow: Bool { self == .narrowCapsule || self == .narrowFocused }
}

public enum AddressIntent: Sendable {
    case focus, dismiss
    case edit(String)
    case submit(String)
    case choose(OmniBarSuggestion)
    case shield, tabs, newTab, menu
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
        content.glassEffect(.regular, in: RoundedRectangle(cornerRadius: radius, style: .continuous))
    }
}

public struct SuggestionPanel: View {
    let rows: [OmniBarSuggestion]
    let visible: Bool
    let above: Bool
    let choose: (OmniBarSuggestion) -> Void

    public init(
        rows: [OmniBarSuggestion], visible: Bool, above: Bool,
        choose: @escaping (OmniBarSuggestion) -> Void
    ) {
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
                            VStack(alignment: .leading) {
                                Text(row.title).lineLimit(1)
                                Text(row.subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(1)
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
        .compositingGroup()
        .opacity(visible ? 1 : 0)
        .scaleEffect(visible ? 1 : 0.96)
        .offset(y: visible ? 0 : (above ? 10 : -10))
        .allowsHitTesting(visible)
        .accessibilityHidden(!visible)
    }
}

/// Mount once in a stationary overlay. Hosts resolve the current anchor in
/// stage coordinates including safe area, sidebar and keyboard clearance.
public struct AddressBar: View {
    public let state: AddressBarState
    public let anchor: CGRect
    public let panelHeight: CGFloat
    public let text: String
    public let suggestions: [OmniBarSuggestion]
    public let interaction: any AddressBarInteraction
    private let shrink: Double
    private let pose: CapsulePose?
    @FocusState private var editing: Bool
    @State private var draft = ""

    public init(
        state: AddressBarState, anchor: CGRect, panelHeight: CGFloat, text: String,
        suggestions: [OmniBarSuggestion], scroll: ScrollFollower = .init(),
        pose: CapsulePose? = nil, interaction: any AddressBarInteraction
    ) {
        self.state = state
        self.anchor = pose?.frame ?? anchor
        self.pose = pose
        self.panelHeight = panelHeight
        self.text = text
        self.suggestions = suggestions
        self.interaction = interaction
        shrink = state == .narrowCapsule ? scroll.progress : 0
    }

    public var body: some View {
        let visible = state.focused && !suggestions.isEmpty
        let flank = state.focused ? 0.0 : 1 - shrink
        GlassChrome(radius: pose?.radius ?? anchor.height / 2) {
            HStack(spacing: 0) {
                control("Shield", "shield", .shield, flank)
                TextField(
                    "Search or enter address",
                    text: Binding(
                        get: { state.focused ? draft : text },
                        set: { value in
                            draft = value
                            interaction.handle(.edit(value))
                        }
                    )
                )
                .textFieldStyle(.plain)
                .focused($editing)
                .onSubmit { interaction.handle(.submit(draft)) }
                .onChange(of: editing) { _, value in
                    if value != state.focused { interaction.handle(value ? .focus : .dismiss) }
                }
                #if os(iOS)
                    if state.focused {
                        Button("Cancel") {
                            editing = false
                            interaction.handle(.dismiss)
                        }.buttonStyle(.plain).padding(.leading, 8).frame(minHeight: 44)
                    }
                #endif
                control("Tabs", "square.on.square", .tabs, flank)
                control("New tab", "plus", .newTab, flank)
                control("Menu", "ellipsis", .menu, flank)
            }
            .padding(.horizontal, 12)
            .frame(width: anchor.width, height: anchor.height)
        }
        .shadow(color: .black.opacity(0.14), radius: pose?.elevation ?? 0)
        .contentShape(RoundedRectangle(cornerRadius: pose?.radius ?? anchor.height / 2))
        .scaleEffect(1 - 0.15 * shrink)
        .overlay {
            SuggestionPanel(rows: suggestions, visible: visible, above: state.narrow) {
                interaction.handle(.choose($0))
            }
            .frame(width: anchor.width, height: panelHeight)
            .offset(y: (state.narrow ? -1 : 1) * (anchor.height / 2 + panelHeight / 2 + 8))
            .animation(.interactiveSpring(), value: visible)
        }
        .background {
            Button("Focus address") { interaction.handle(.focus) }
                .keyboardShortcut("l", modifiers: .command).opacity(0).accessibilityHidden(true)
            Button("Dismiss") { interaction.handle(.dismiss) }
                .keyboardShortcut(.cancelAction).disabled(!state.focused).opacity(0).accessibilityHidden(true)
        }
        .position(x: anchor.midX, y: anchor.midY)
        .animation(pose == nil ? .interactiveSpring() : nil, value: anchor)
        .animation(.interactiveSpring(), value: state)
        .onChange(of: state.focused, initial: true) { _, value in
            if value { draft = text }
            editing = value
        }
    }

    private func control(
        _ label: LocalizedStringKey, _ icon: String, _ intent: AddressIntent,
        _ visibility: Double
    ) -> some View {
        Button(label, systemImage: icon) { interaction.handle(intent) }
            .labelStyle(.iconOnly).buttonStyle(.plain)
            .frame(width: state.focused ? 0 : 32)
            .opacity(visibility)
            .allowsHitTesting(visibility > 0.5)
            .accessibilityHidden(visibility <= 0.5)
    }
}

/// Mirror the address bar's chrome without mounting extra fields or shortcuts.
public struct NeighborCapsule: View {
    let text: String
    let progress: Double
    public init(text: String, progress: Double) {
        self.text = text
        self.progress = progress
    }

    public var body: some View {
        GeometryReader { proxy in
            GlassChrome(radius: proxy.size.height / 2) {
                HStack(spacing: 0) {
                    Image(systemName: "shield").frame(width: 32).opacity(1 - progress)
                    Text(text).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                    ForEach(["square.on.square", "plus", "ellipsis"], id: \.self) {
                        Image(systemName: $0).frame(width: 32).opacity(1 - progress)
                    }
                }
                .padding(.horizontal, 12)
                .frame(width: proxy.size.width, height: proxy.size.height)
            }
        }.allowsHitTesting(false).accessibilityHidden(true)
    }
}
