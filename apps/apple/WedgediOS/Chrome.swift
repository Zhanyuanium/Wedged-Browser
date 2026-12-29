import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor @Observable
final class Chrome: AddressBarInteraction {
    weak var owner: BrowserController?
    var state = AddressBarState.narrowCapsule
    var anchor = CGRect.zero
    var spaceOffset: CGFloat = 0
    var activeRow: CGRect?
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

final class BarContainer: UIView {
    var accepts: (CGPoint) -> Bool = { _ in false }
    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool { accepts(point) }
}

struct SpacePanel: View {
    let space: SpaceSnapshot
    let spaces: [SpaceSnapshot]
    let slots: [String?]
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
                if !narrow { Color.clear.frame(height: 48) }
                ZStack {
                    ForEach(slots.indices, id: \.self) { index in
                        if let page = spaces.first(where: { $0.id == slots[index] }) {
                            tabList(page)
                                .id(page.id)
                                .offset(x: control.spaceOffset + CGFloat(index - 1) * (control.owner?.spaceGeometry.stride ?? 0))
                                .accessibilityHidden(index != 1)
                                .allowsHitTesting(index == 1)
                        }
                    }
                }.clipped()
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
            .coordinateSpace(name: "panel")
            .foregroundStyle(.primary)
        }
    }

    private func tabList(_ space: SpaceSnapshot) -> some View {
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(spacing: 5) {
                    if !narrow && !space.pinnedTabs.isEmpty {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 70))]) {
                            ForEach(space.pinnedTabs) { tab in
                                tabButton(tab, pin: true)
                            }
                        }
                        Divider().padding(.vertical, 6)
                    }
                    ForEach(narrow ? space.tabs : space.treeTabs) { tab in
                        if narrow && tab.id == selected {
                            Color.clear.frame(height: 48)
                                .onGeometryChange(for: CGRect.self) {
                                    $0.frame(in: .named("panel"))
                                } action: { frame in
                                    guard let owner = control.owner, owner.pool.active?.tab == tab.id,
                                        owner.spacePager?.current == space.id
                                    else { return }
                                    control.activeRow = frame
                                    owner.positionChrome()
                                }
                        } else {
                            tabButton(tab, pin: tab.isPinned)
                        }
                    }
                }
            }.onChange(of: selected, initial: true) { _, id in
                if narrow, let id { reader.scrollTo(id, anchor: .center) }
            }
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
        .modifier(
            TabMenu(
                tab, store: control.owner?.store, perform: { control.owner?.perform($0) },
                report: { control.owner?.report($0) }))
    }
}
