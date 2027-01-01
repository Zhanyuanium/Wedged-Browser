import SwiftUI
import WedgedCoreBridge

/// SwiftUI builds context menus synchronously. Fetch the semantic rows on
/// the worker only when the visible row's menu inputs change.
public struct TabMenu: ViewModifier {
    private let tab: TabNodeSnapshot
    private let store: BrowserStore?
    private let perform: (TabAction) -> Void
    private let report: (Error) -> Void
    @State private var items: [ContextMenuItem] = []

    public init(
        _ tab: TabNodeSnapshot, store: BrowserStore?, perform: @escaping (TabAction) -> Void,
        report: @escaping (Error) -> Void
    ) {
        self.tab = tab
        self.store = store
        self.perform = perform
        self.report = report
    }

    private struct Inputs: Equatable {
        let locale: String
        let id: String
        let space: String
        let pinned: Bool
        let active: Bool
        let audible: Bool
        let tier: TabMemoryTier
        let spaces: [String]
    }

    public func body(content: Content) -> some View {
        let inputs = Inputs(
            locale: store?.language ?? "",
            id: tab.id, space: tab.spaceId, pinned: tab.isPinned, active: tab.isActive,
            audible: tab.isAudible, tier: tab.memoryTier,
            spaces: store?.model?.spaces.flatMap { [$0.id, $0.name] } ?? [])
        content.contextMenu {
            ForEach(items, id: \.actionId) { item in
                if item.isSeparator {
                    Divider()
                } else if !item.children.isEmpty {
                    Menu(item.label) {
                        ForEach(item.children, id: \.actionId) { child in button(child) }
                    }.disabled(!item.isEnabled)
                } else {
                    button(item)
                }
            }
        }.task(id: inputs) {
            guard let store else { return }
            do {
                let result = try await store.getTabContextMenu(tabId: tab.id)
                if !Task.isCancelled { items = result }
            } catch is CancellationError {} catch { report(error) }
        }
    }

    private func button(_ item: ContextMenuItem) -> some View {
        let action = TabAction(item, tab: tab)
        return Button(role: item.actionId == "tab.close" ? .destructive : nil) {
            if let action { perform(action) }
        } label: {
            if item.isChecked { Label(item.label, systemImage: "checkmark") } else { Text(item.label) }
        }.disabled(action == nil)
    }
}

private extension SettingDescriptor {
    func choiceLabel(at index: Int) -> String {
        if let choiceLabels, choiceLabels.indices.contains(index) { return choiceLabels[index] }
        return choices[index]
    }
}

private struct MemoryDelaySlider: View {
    let setting: SettingDescriptor
    let commit: (String) -> Void
    @State private var draft: Int?

    var body: some View {
        let selected = setting.choices.firstIndex(of: setting.stringValue)
        let index = draft ?? selected
        let label = index.map(setting.choiceLabel) ?? setting.stringValue
        VStack(alignment: .leading) {
            LabeledContent(setting.title, value: label)
            Slider(
                value: Binding(
                    get: { Double(index ?? 0) },
                    set: { value in
                        let step = Int(value.rounded())
                        if draft != nil { draft = step }
                        else { commit(setting.choices[step]) } // Keyboard or accessibility adjustment
                    }),
                in: 0...Double(setting.choices.count - 1), step: 1,
                onEditingChanged: { editing in
                    if editing { draft = selected ?? 0 }
                    else {
                        if let draft, draft != selected { commit(setting.choices[draft]) }
                        draft = nil
                    }
                }
            )
            .accessibilityLabel(setting.title)
            .accessibilityValue(label)
            .accessibilityIdentifier(setting.key)
        }
    }
}

public struct BrowserSettings: View {
    private let store: BrowserStore
    private let send: (BrowserCommand) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var drafts: [String: String] = [:]
    @State private var status = ""
    @State private var deletion: SpaceSnapshot?

    public init(store: BrowserStore, send: @escaping (BrowserCommand) -> Void) {
        self.store = store
        self.send = send
    }

    public var body: some View {
        VStack {
            HStack {
                Text(chromeText("more.settings")).font(.headline)
                Spacer()
                Button(chromeText("common.done")) { dismiss() }
            }.padding()
            Form {
                ForEach(store.settings, id: \.key) { setting in
                    Section(setting.section) {
                        switch setting.kind {
                        case .toggle:
                            Toggle(
                                setting.title,
                                isOn: Binding(
                                    get: { setting.boolValue },
                                    set: {
                                        send(.updateSetting(key: setting.key, value: String($0)))
                                    }))
                        case .choice where SettingDescriptor.isMemoryDelay(setting.key):
                            MemoryDelaySlider(setting: setting) { value in
                                send(.updateSetting(key: setting.key, value: value))
                            }
                        case .choice:
                            Picker(
                                setting.title,
                                selection: Binding(
                                    get: { setting.stringValue },
                                    set: {
                                        send(.updateSetting(key: setting.key, value: $0))
                                    })
                            ) {
                                ForEach(setting.choices.indices, id: \.self) { i in
                                    Text(setting.choiceLabel(at: i)).tag(setting.choices[i])
                                }
                            }
                        case .text:
                            TextField(
                                setting.title,
                                text: Binding(
                                    get: {
                                        drafts[setting.key] ?? setting.stringValue
                                    }, set: { drafts[setting.key] = $0 }))
                            if let value = drafts[setting.key] {
                                Button(chromeText("common.apply")) {
                                    send(.updateSetting(key: setting.key, value: value))
                                    drafts[setting.key] = nil
                                }.disabled(!value.contains("{query}") || URL.web(value) == nil)
                            }
                        default: Text(setting.title)
                        }
                        Text(setting.description).font(.caption).foregroundStyle(.secondary)
                    }
                }
                if let model = store.model {
                    if model.spaces.count > 1 {
                        Section(chromeText("space.spaces")) {
                            ForEach(model.spaces) { space in
                                Button(chromeText("space.delete") + " · " + space.name, role: .destructive) { deletion = space }
                            }
                        }
                    }
                    if !model.extensions.isEmpty {
                        Section(chromeText("page.extensions")) {
                            ForEach(model.extensions, id: \.extensionId) { ext in
                                Toggle(
                                    ext.name,
                                    isOn: Binding(
                                        get: { ext.enabled },
                                        set: {
                                            send(.setExtensionEnabled(id: ext.extensionId, enabled: $0))
                                        }))
                                Button(chromeText("common.remove") + " · " + ext.name, role: .destructive) {
                                    send(.removeExtension(ext.extensionId))
                                }
                            }
                        }
                    }
                    Section(chromeText("settings.syncStatus")) { Text(status).font(.caption).textSelection(.enabled) }
                }
            }.formStyle(.grouped).scrollEdges()
        }
        .task(id: ChromeLanguage.shared.locale + String(store.model?.syncPendingOpCount ?? 0)) {
            do {
                let json = try await store.getSyncStatusJson()
                let sync = try JSONDecoder().decode(Status.self, from: Data(json.utf8))
                status = chromeText("settings.pending", ["count": String(sync.pendingOps), "device": sync.deviceNodeId])
            } catch { status = error.localizedDescription }
        }
        .confirmationDialog(
            chromeText("space.deleteConfirm", ["name": deletion?.name ?? ""]),
            isPresented: Binding(
                get: { deletion != nil }, set: { if !$0 { deletion = nil } }), presenting: deletion
        ) { space in
            Button(chromeText("common.delete"), role: .destructive) { send(.deleteSpace(space.id)) }
        }
    }
    private struct Status: Decodable {
        let pendingOps: UInt64
        let deviceNodeId: String
    }
}

private struct MenuRequest: Equatable {
    let context: ChromeContext
    let language: String
}

private struct ChromeMenu<Leaf: View>: View {
    let items: [ChromeEntry]
    let leaf: (ChromeEntry) -> Leaf

    var body: some View {
        ForEach(items) { item in
            if item.visible {
                if item.isSeparator {
                    Divider()
                } else if !item.children.isEmpty {
                    Menu(item.label) {
                        ChromeMenu(items: item.children, leaf: leaf)
                    }.disabled(!item.enabled)
                } else {
                    leaf(item).disabled(!item.enabled)
                }
            }
        }
    }
}

public struct BrowserPanel<Leaf: View>: View {
    let state: PanelState
    let isPrivate: Bool
    let leaf: (ChromeEntry) -> Leaf
    @State private var menus: ChromeMenus?

    public init(_ state: PanelState, isPrivate: Bool, @ViewBuilder leaf: @escaping (ChromeEntry) -> Leaf) {
        self.state = state
        self.isPrivate = isPrivate
        self.leaf = leaf
    }

    public var body: some View {
        let request = MenuRequest(context: ChromeContext(
            model: state.model, wide: state.wide, sidebar: state.dock.docked,
            lifted: state.lifted, collapsible: state.canResize, isPrivate: isPrivate),
            language: state.actions?.store.language ?? "")
        OnePanel(state) {
            ChromeMenu(items: menus?.pageMenu ?? [], leaf: leaf)
        } browser: {
            ChromeMenu(items: menus?.moreMenu ?? [], leaf: leaf)
        }
        .task(id: request) {
            guard let actions = state.actions, !request.language.isEmpty else { return }
            do {
                let result = try await actions.store.menus(request.context)
                if !Task.isCancelled { menus = result }
            } catch is CancellationError {} catch { actions.report(error) }
        }
    }
}

public struct HistoryView: View {
    private let actions: any PanelActions
    @Environment(\.dismiss) private var dismiss
    public init(_ actions: any PanelActions) { self.actions = actions }

    public var body: some View {
        let entries = actions.history
        NavigationStack {
            List(entries.indices, id: \.self) { index in
                let entry = entries[index]
                Button {
                    actions.go(-1 - index)
                    dismiss()
                } label: {
                    HStack {
                        SiteIcon(url: URL.web(entry.url), store: actions.store)
                        Text(entry.title.isEmpty ? entry.url : entry.title).lineLimit(1)
                    }
                }.buttonStyle(.plain)
            }
            .overlay {
                if entries.isEmpty { ContentUnavailableView(chromeText("history.empty"), systemImage: "clock") }
            }
            .navigationTitle(chromeText("more.history"))
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button(chromeText("common.done")) { dismiss() } }
            }
        }
    }
}
