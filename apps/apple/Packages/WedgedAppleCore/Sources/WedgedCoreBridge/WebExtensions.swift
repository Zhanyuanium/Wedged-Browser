import WebKit

@MainActor
public final class WebExtensions {
    public let controller: WKWebExtensionController
    private let window = ExtensionWindow()
    private let extensionDirectory: URL?
    private var contexts: [String: WKWebExtensionContext] = [:]
    private var declined = Set<String>()
    private var approvals: [String: String] = [:]
    private var approvalsURL: URL? {
        extensionDirectory?.deletingLastPathComponent().appending(path: "ExtensionApprovals.json")
    }

    private func saveApprovals() throws {
        guard let approvalsURL else { return }
        try JSONEncoder().encode(approvals).write(to: approvalsURL, options: .atomic)
    }
    public private(set) var native: [String: String] = [:]
    private var access: [URL] = []
    private var loading = Set<String>()
    private var enabled = Set<String>()
    public var ask: ((String, String) async -> Bool)?
    public var present: ((WKWebExtension.Action) throws -> Void)?
    public var dismiss: (() -> Void)?
    private var closed = false
    private lazy var delegate = ExtensionHost { [weak self] action, _ in
        guard let self, !closed, window.activeTabID != nil, let present else {
            throw URLError(.resourceUnavailable)
        }
        try present(action)
    }

    public init(profile: Profile, dataStore: WKWebsiteDataStore) {
        extensionDirectory = profile.database?.deletingLastPathComponent().appending(path: "Extensions")
        let config: WKWebExtensionController.Configuration
        switch profile {
        case .primary, .workspace: config = .default()
        case .persistent(let id): config = .init(identifier: id)
        case .ephemeral: config = .nonPersistent()
        }
        config.defaultWebsiteDataStore = dataStore
        controller = WKWebExtensionController(configuration: config)
        if let approvalsURL, let bytes = try? Data(contentsOf: approvalsURL) {
            approvals = (try? JSONDecoder().decode([String: String].self, from: bytes)) ?? [:]
        }
        window.privateBrowsing = profile.isPrivate
        delegate.windows = [window]
        delegate.focused = window
        controller.delegate = delegate
        controller.didOpenWindow(window)
        controller.didFocusWindow(window)
    }

    public func update(tabs: [TabNodeSnapshot], active: String?, view: (String) -> WKWebView?) {
        let known = Dictionary(uniqueKeysWithValues: window.contentTabs.map { ($0.id, $0) })
        let old = window.activeTabID.flatMap { known[$0] }
        let live = tabs.map { tab in
            let adapter = known[tab.id] ?? ExtensionTab(id: tab.id, view: nil)
            adapter.view = view(tab.id)
            return adapter
        }
        if window.activeTabID != active { dismiss?() }
        window.activeTabID = active
        window.contentTabs = live
        let ids = Set(tabs.map(\.id))
        for tab in known.values where !ids.contains(tab.id) { controller.didCloseTab(tab) }
        for tab in live where known[tab.id] == nil { controller.didOpenTab(tab) }
        if let selected = live.first(where: { $0.id == active }), selected !== old {
            controller.didActivateTab(selected, previousActiveTab: old)
        }
    }

    public func perform(_ id: String) {
        guard let tab = window.contentTabs.first(where: { $0.id == window.activeTabID }) else { return }
        contexts[id]?.performAction(for: tab)
    }

    public func unbind(_ id: String) {
        window.contentTabs.first { $0.id == id }?.view = nil
    }

    public func performBuiltIn(_ id: String, directory: URL) async throws {
        if contexts[id] == nil {
            guard loading.insert(id).inserted else { return }
            defer { loading.remove(id) }
            let ext = try await WKWebExtension(resourceBaseURL: directory)
            guard !closed else { return }
            let context = WKWebExtensionContext(for: ext)
            context.uniqueIdentifier = id
            for permission in ext.requestedPermissions
            where ["activeTab", "scripting"].contains(permission.rawValue) {
                context.setPermissionStatus(.grantedExplicitly, for: permission)
            }
            try controller.load(context)
            contexts[id] = context
            native[id] = ext.displayName ?? id
        }
        perform(id)
    }

    #if os(macOS)
        // A user-selected, already native Safari app extension. CRX and ZIP never enter this path.
        public func loadNative(_ url: URL) async throws {
            let granted = url.startAccessingSecurityScopedResource()
            var retained = false
            defer { if granted && !retained { url.stopAccessingSecurityScopedResource() } }
            guard url.pathExtension == "appex", let bundle = Bundle(url: url),
                let identifier = bundle.bundleIdentifier
            else { throw CocoaError(.fileReadCorruptFile) }
            let id = "native." + identifier
            guard native[id] == nil else { return }
            let ext = try await WKWebExtension(appExtensionBundle: bundle)
            let name = ext.displayName ?? identifier
            guard try await authorize(ext, name: name, id: id) else {
                return
            }
            native[id] = name
            retained = granted
            if granted { access.append(url) }
        }

    #endif

    private func authorize(_ ext: WKWebExtension, name: String, id: String)
        async throws -> Bool
    {
        let context = WKWebExtensionContext(for: ext)
        context.uniqueIdentifier = id
        let permissions =
            "<all_urls>\n" + ext.requestedPermissions.map(\.rawValue).sorted().joined(separator: ", ")
        guard !closed, let ask else { return false }
        // Only reuse consent for a local installation with the same permission set.
        // A user-picked native bundle has no verified package identity here.
        if approvals[id] != permissions {
            let allowed = await ask(name, permissions)
            guard !closed, enabled.contains(id) || id.hasPrefix("native.") else { return false }
            guard allowed else {
                declined.insert(id)
                return false
            }
            if enabled.contains(id) {
                approvals[id] = permissions
                try saveApprovals()
            }
        }
        let pattern = try WKWebExtension.MatchPattern(string: "<all_urls>")
        context.setPermissionStatus(.grantedExplicitly, for: pattern)
        for permission in ext.requestedPermissions {
            context.setPermissionStatus(.grantedExplicitly, for: permission)
        }
        try controller.load(context)
        contexts[id] = context
        return true
    }

    public func reconcile(_ records: [InstalledExtensionInfo], report: @escaping (Error) -> Void) {
        guard !closed, !window.privateBrowsing, let extensionDirectory else { return }
        let valid = records.filter {
            $0.enabled && $0.targetProfile == "AppleWKExt" && $0.extensionId.wholeMatch(of: /[a-p]{32}/) != nil
        }
        enabled = Set(valid.map(\.extensionId))
        declined.formIntersection(enabled)
        let installed = Set(records.filter { $0.targetProfile == "AppleWKExt" }.map(\.extensionId))
        if !Set(approvals.keys).isSubset(of: installed) {
            approvals = approvals.filter { installed.contains($0.key) }
            do { try saveApprovals() } catch { report(error) }
        }
        for (id, context) in contexts where !enabled.contains(id) && native[id] == nil {
            do {
                try controller.unload(context)
                contexts[id] = nil
            } catch { report(error) }
        }
        for record in valid {
            let id = record.extensionId
            guard contexts[id] == nil, !declined.contains(id), loading.insert(id).inserted else { continue }
            Task {
                defer { loading.remove(id) }
                do {
                    // iOS may relocate its container. Never trust an absolute path from a synced record.
                    let root = extensionDirectory.appending(path: id, directoryHint: .isDirectory)
                    #if DIRECT_DIST
                        try Self.prepareBackground(in: root)
                    #endif
                    let ext = try await WKWebExtension(resourceBaseURL: root)
                    guard enabled.contains(id), !closed else { return }
                    _ = try await authorize(ext, name: record.name, id: id)
                } catch { report(error) }
            }
        }
    }

    #if DIRECT_DIST
        // WKWebExtension fails to start Dark Reader's Chrome service worker
        // on iOS 27. Run the same packaged script in a nonpersistent event
        // page. Keep the CSP, host permissions and both injection worlds intact.
        static func prepareBackground(in root: URL) throws {
            let file = root.appending(path: "manifest.json")
            guard var manifest = try JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any],
                manifest["manifest_version"] as? Int == 3,
                manifest["name"] as? String == "Dark Reader",
                let background = manifest["background"] as? [String: Any], background.count == 1,
                background["service_worker"] as? String == "background/index.js"
            else { return }
            manifest["background"] = ["scripts": ["background/index.js"], "persistent": false] as [String: Any]
            try JSONSerialization.data(withJSONObject: manifest, options: [.sortedKeys]).write(to: file, options: .atomic)
        }
    #endif

    public func close() {
        guard !closed else { return }
        closed = true
        enabled.removeAll()
        dismiss?()
        for context in contexts.values { try? controller.unload(context) }
        controller.didCloseWindow(window)
        controller.delegate = nil
        delegate.windows = []
        contexts.removeAll()
        window.contentTabs = []
        ask = nil
        present = nil
        dismiss = nil
        for url in access { url.stopAccessingSecurityScopedResource() }
        access.removeAll()
    }
}
