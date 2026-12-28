import WebKit
import WedgedCoreBridge

@MainActor
final class Extensions {
    weak var owner: BrowserController?
    let controller: WKWebExtensionController
    private let window = ExtensionWindow()
    private var bindings: [String: ExtensionTab] = [:]
    private var contexts: [String: WKWebExtensionContext] = [:]
    private var loading: Set<String> = []
    #if DIRECT_DIST
        private var wanted: Set<String> = []
    #endif
    private lazy var adapter = ExtensionHost { [weak self] action, _ in
        guard let owner = self?.owner, let popup = action.popupViewController,
            owner.presentedViewController == nil
        else { throw URLError(.resourceUnavailable) }
        if owner.traitCollection.userInterfaceIdiom == .pad {
            popup.modalPresentationStyle = .popover
            owner.anchor(popup)
        } else {
            popup.modalPresentationStyle = .pageSheet
            popup.sheetPresentationController?.detents = [.medium(), .large()]
        }
        owner.present(popup, animated: true)
    }

    init(profile: Profile) {
        controller =
            profile.isPrivate
            ? WKWebExtensionController(configuration: .nonPersistent()) : WKWebExtensionController()
        window.privateBrowsing = profile.isPrivate
        adapter.windows = [window]
        adapter.focused = window
        controller.delegate = adapter
        controller.didOpenWindow(window)
        controller.didFocusWindow(window)
    }

    func sync(tabs: [TabNodeSnapshot], selected: String?, pool: SurfacePool) {
        let old = window.activeTabID.flatMap { bindings[$0] }
        let ids = Set(tabs.map(\.id))
        let closed = bindings.values.filter { !ids.contains($0.id) }
        for tab in closed { bindings[tab.id] = nil }
        var opened: [ExtensionTab] = []
        window.contentTabs = tabs.map { item in
            let tab = bindings[item.id] ?? ExtensionTab(id: item.id, view: nil)
            if bindings[item.id] == nil { opened.append(tab) }
            tab.view = pool.live[pool.key(item.id)]?.web
            bindings[item.id] = tab
            return tab
        }
        window.activeTabID = selected
        for tab in closed { controller.didCloseTab(tab) }
        for tab in opened { controller.didOpenTab(tab) }
        if let selected, let tab = bindings[selected], old !== tab {
            controller.didActivateTab(tab, previousActiveTab: old)
        }
    }

    func unbind(_ id: String) { bindings[id]?.view = nil }

    func reconcile(_ items: [InstalledExtensionInfo]) {
        #if DIRECT_DIST
            guard !window.privateBrowsing, let directory = owner?.extensionDirectory else { return }
            let enabled = items.filter {
                $0.enabled && $0.targetProfile == "AppleWKExt" && $0.extensionId.wholeMatch(of: /[a-p]{32}/) != nil
            }
            wanted = Set(enabled.map(\.extensionId))
            for (id, context) in contexts where id != "reader" && !wanted.contains(id) {
                do {
                    try controller.unload(context)
                    contexts[id] = nil
                } catch { owner?.report(error) }
            }
            for item in enabled {
                // iOS can move the container during an update. Resolve the sanitized
                // directory from the current profile and never load an imported absolute path.
                load(item.extensionId, title: item.name, directory: directory.appending(path: item.extensionId))
            }
        #endif
    }

    func run(_ id: String) {
        guard let active = window.activeTabID, let tab = bindings[active] else { return }
        if let context = contexts[id] {
            context.performAction(for: tab)
        } else if id == "reader", let url = Bundle.main.url(forResource: "ReadingTime", withExtension: "bundle") {
            load(id, title: "Reading Time", directory: url)
        }
    }

    private func load(_ id: String, title: String, directory: URL) {
        guard contexts[id] == nil, loading.insert(id).inserted else { return }
        Task {
            defer { loading.remove(id) }
            do {
                let ext = try await WKWebExtension(resourceBaseURL: directory)
                #if DIRECT_DIST
                    guard id == "reader" || wanted.contains(id) else { return }
                #else
                    guard id == "reader" else { return }
                #endif
                let context = WKWebExtensionContext(for: ext)
                context.uniqueIdentifier = id
                try controller.load(context)
                contexts[id] = context
                if id == "reader" {
                    for permission in ext.requestedPermissions
                    where ["activeTab", "scripting"].contains(permission.rawValue) {
                        context.setPermissionStatus(.grantedExplicitly, for: permission)
                    }
                    run(id)
                    return
                }
                #if DIRECT_DIST
                    let all = try WKWebExtension.MatchPattern(string: "<all_urls>")
                    let status = context.permissionStatus(for: all)
                    guard status != .deniedExplicitly, status != .grantedExplicitly else { return }
                    let prompt = UIAlertController(
                        title: title, message: "Allow access to all websites?",
                        preferredStyle: .alert)
                    prompt.item("Allow") { context.setPermissionStatus(.grantedExplicitly, for: all) }
                    prompt.item("Deny", style: .cancel) {
                        context.setPermissionStatus(.deniedExplicitly, for: all)
                    }
                    owner?.present(prompt, animated: true)
                #endif
            } catch { owner?.report(error) }
        }
    }
}

extension BrowserController {
    func extensionsMenu() {
        let sheet = actions("Extensions")
        sheet.item("Reading Time · Built in") { [weak self] in self?.pool.extensions.run("reader") }
        sheet.item("Import Local Rule List") { [weak self] in self?.pick(.rules) }
        #if DIRECT_DIST
            for item in store.model?.extensions ?? [] where item.enabled && item.targetProfile == "AppleWKExt" {
                sheet.item(item.name) { [weak self] in self?.pool.extensions.run(item.extensionId) }
            }
            addInstallActions(to: sheet)
        #endif
        present(sheet, animated: true)
    }
}
