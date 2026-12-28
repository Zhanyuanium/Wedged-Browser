import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor @Observable
final class Chrome: AddressBarInteraction {
    weak var owner: BrowserController?
    var state = AddressBarState.narrowCapsule
    var anchor = CGRect.zero
    var pose: CapsulePose?
    var follower = ScrollFollower()
    var text = ""
    var suggestions: [OmniBarSuggestion] = []
    var panelHeight: CGFloat = 210
    func handle(_ intent: AddressIntent) { owner?.handle(intent) }
}

struct CurrentBar: View {
    let model: Chrome
    var body: some View {
        AddressBar(
            state: model.state, anchor: model.anchor, panelHeight: model.panelHeight, text: model.text,
            suggestions: model.suggestions, scroll: model.follower, pose: model.pose, interaction: model
        )
        .keyboardType(.URL)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .submitLabel(.go)
        .ignoresSafeArea()
    }
}

struct Neighbor: View {
    let text: String
    var body: some View {
        GlassChrome(radius: 28) {
            Label(text, systemImage: "globe").lineLimit(1).padding(.horizontal)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}

final class BarContainer: UIView {
    var accepts: (CGPoint) -> Bool = { _ in false }
    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool { accepts(point) }
}

struct SpacePanel: View {
    let space: SpaceSnapshot
    let spaces: [SpaceSnapshot]
    let selected: String?
    let narrow: Bool
    let control: Chrome

    var body: some View {
        GlassChrome(radius: 28) {
            VStack(spacing: 10) {
                HStack {
                    Menu {
                        ForEach(spaces) { item in
                            Button(item.name) { control.owner?.command(.switchSpace(item.id)) }
                        }
                        Divider()
                        Button("New Space", systemImage: "plus") { control.owner?.createSpace() }
                    } label: {
                        Label(space.name, systemImage: "square.stack.3d.up").font(.headline)
                        Image(systemName: "chevron.down").font(.caption)
                    }
                    Spacer()
                    Button("Close", systemImage: narrow ? "chevron.down" : "sidebar.left") {
                        control.handle(.tabs)
                    }.labelStyle(.iconOnly)
                }.frame(height: 34)
                // The persistent address bar occupies this slot, including during a pull.
                Color.clear.frame(height: 48)
                ScrollView {
                    LazyVStack(spacing: 5) {
                        if !space.pinnedTabs.isEmpty {
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: 70))]) {
                                ForEach(space.pinnedTabs) { tab in
                                    tabButton(tab, pin: true)
                                }
                            }
                            Divider().padding(.vertical, 6)
                        }
                        ForEach(space.treeTabs) { tab in
                            if !narrow || tab.id != selected {
                                tabButton(tab, pin: false)
                            }
                        }
                    }
                }
                HStack {
                    Button("New Tab", systemImage: "plus") { control.handle(.newTab) }
                    Spacer()
                    if let selected {
                        Button("Close Tab", systemImage: "xmark.square") {
                            control.owner?.command(.closeTab(selected))
                        }
                    }
                }.font(.subheadline).padding(.vertical, 5)
            }
            .padding(14)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .foregroundStyle(.primary)
        }
    }

    func tabButton(_ tab: TabNodeSnapshot, pin: Bool) -> some View {
        Button {
            control.owner?.activate(tab.id)
        } label: {
            HStack {
                Image(systemName: pin ? "pin.fill" : "globe")
                Text(tab.title).font(.subheadline).lineLimit(1)
                if !pin { Spacer() }
            }
            .padding(.leading, CGFloat(tab.depth) * 14)
            .padding(10)
            .frame(maxWidth: .infinity)
            .background(
                tab.id == selected ? Color.accentColor.opacity(0.18) : Color.secondary.opacity(0.08),
                in: RoundedRectangle(cornerRadius: 13)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button(tab.isPinned ? "Unpin" : "Pin", systemImage: "pin") {
                control.owner?.command(.togglePinTab(tab.id))
            }
            Button("Close Tab", systemImage: "xmark", role: .destructive) {
                control.owner?.command(.closeTab(tab.id))
            }
        }
    }
}
