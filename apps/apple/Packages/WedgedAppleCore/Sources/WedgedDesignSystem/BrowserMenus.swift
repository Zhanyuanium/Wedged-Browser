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
                Text("Settings").font(.headline)
                Spacer()
                Button("Done") { dismiss() }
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
                        case .choice:
                            Picker(
                                setting.title,
                                selection: Binding(
                                    get: { setting.stringValue },
                                    set: {
                                        send(.updateSetting(key: setting.key, value: $0))
                                    })
                            ) {
                                ForEach(setting.choices, id: \.self) { choice in
                                    Text(AddressPreference(rawValue: setting.key)?.label(choice) ?? choice).tag(choice)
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
                                Button("Apply") {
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
                        Section("Spaces") {
                            ForEach(model.spaces) { space in
                                Button("Delete \(space.name)…", role: .destructive) { deletion = space }
                            }
                        }
                    }
                    if !model.extensions.isEmpty {
                        Section("Extensions") {
                            ForEach(model.extensions, id: \.extensionId) { ext in
                                Toggle(
                                    ext.name,
                                    isOn: Binding(
                                        get: { ext.enabled },
                                        set: {
                                            send(.setExtensionEnabled(id: ext.extensionId, enabled: $0))
                                        }))
                                Button("Remove \(ext.name)", role: .destructive) {
                                    send(.removeExtension(ext.extensionId))
                                }
                            }
                        }
                    }
                    Section("Sync status") { Text(status).font(.caption).textSelection(.enabled) }
                }
            }.formStyle(.grouped).scrollEdges()
        }
        .task(id: store.model?.syncPendingOpCount) {
            do {
                let json = try await store.getSyncStatusJson()
                let sync = try JSONDecoder().decode(Status.self, from: Data(json.utf8))
                status = "\(sync.pendingOps) pending · Device \(sync.deviceNodeId)"
            } catch { status = error.localizedDescription }
        }
        .confirmationDialog(
            "Delete this space and all its tabs?",
            isPresented: Binding(
                get: { deletion != nil }, set: { if !$0 { deletion = nil } }), presenting: deletion
        ) { space in
            Button("Delete \(space.name)", role: .destructive) { send(.deleteSpace(space.id)) }
        }
    }
    private struct Status: Decodable {
        let pendingOps: UInt64
        let deviceNodeId: String
    }
}
