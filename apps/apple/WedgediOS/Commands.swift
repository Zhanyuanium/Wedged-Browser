import SwiftUI
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

extension BrowserController: AddressBarInteraction {
    func command(_ command: BrowserCommand) { Task { await send(command) } }

    func send(_ command: BrowserCommand) async {
        do {
            guard !isBackground else { return }
            let store = self.store
            try await store.send(command)
            guard store === self.store, !isBackground else { return }
            switch command {
            case .refresh, .setAdblockEnabled, .toggleSiteAllowlist, .updateSetting:
                try await store.getSettings()
                if !store.sidebarCollapsible { sidebar = true }
                do { try await pool.reloadRules() } catch { report(error) }
            default: break
            }
            if store.model?.activeTabId == nil {
                try await store.send(
                    .openTab(
                        url: workspace?.absoluteString ?? project?.entryURL ?? "about:blank",
                        spaceId: store.model?.activeSpaceId,
                        parentTabId: nil, activate: true, pinned: false))
            }
            guard store === self.store, !isBackground, let model = store.model, !busy else { return }
            if pool.active?.tab != model.activeTabId {
                chrome.activeRow = nil
                closeInspector()
            }
            pool.reconcile(model)
            for page in pool.live.values { page.flushPublication() }
            if let id = model.activeTabId {
                tabPager = Pager(scope: .tabs, ids: model.selectedSpace?.tabs.map(\.id) ?? [], selected: id)
            }
            spacePager = Pager(scope: .spaces, ids: model.spaces.map(\.id), selected: model.activeSpaceId)
            bindSpaces()
            refreshChrome()
            positionChrome()
        } catch { report(error) }
    }

    func refreshChrome() {
        guard !busy else { return }
        let url = active?.lastURL
        let label = url?.isFileURL == true ? url?.lastPathComponent : url?.host
        chrome.text = editingAddress ? draft : (label ?? (isPrivate ? "Private" : ""))
        chrome.follower = active?.follower ?? .init()
        chrome.suggestions = editingAddress ? store.suggestions : []
    }

    func handle(_ intent: AddressIntent) {
        guard !busy else { return }
        switch intent {
        case .focus:
            if !editingAddress {
                draft = active?.lastURL.flatMap { $0.isFileURL ? $0.absoluteString : storedAddress($0) } ?? ""
            }
            editingAddress = true
            query("")
        case .dismiss:
            editingAddress = false
            bar.endEditing(true)
            store.dismissSuggestions()
        case .edit(let value):
            guard editingAddress else { return }
            draft = value
            query(value)
        case .submit(let value):
            handle(.dismiss)
            let address = value
            if let project, let web = active?.web, address.hasPrefix("wedged-project://") {
                project.load(address, in: web)
            } else if let url = URL.address(address, search: store.searchTemplate) {
                if url.isFileURL { openDocument(url) }
                else if allows(url) { active?.web.load(URLRequest(url: url)) }
            } else if address.lowercased().hasPrefix("file:") {
                report(URLError(.unsupportedURL))
            }
        case .choose(let choice):
            handle(.dismiss)
            if let id = choice.tabId {
                activate(id)
            } else if choice.kind == .localProject {
                reopenProject(choice.urlOrAction)
            } else {
                handle(.submit(choice.urlOrAction))
            }
        case .newTab:
            newTab()
        case .tabs: togglePanel()
        case .shield: shield()
        case .menu: menu()
        }
        refreshChrome()
        positionChrome()
    }

    func query(_ string: String) {
        Task {
            do {
                try await store.queryOmniBar(string, limit: 6)
                if editingAddress { chrome.suggestions = store.suggestions }
            } catch { report(error) }
        }
    }

    // Project capabilities are only valid for this listener. Pass logical URLs to Rust.
    func storedAddress(_ url: URL) -> String? {
        if let project { return project.logicalURL(url) }
        return allows(url) ? url.absoluteString : nil
    }

    func newTab(_ url: URL? = nil, parent: String? = nil) {
        let address = url.flatMap(storedAddress)
        if url != nil && address == nil { return }
        if !wide && drawer.open { togglePanel() }
        Task {
            await send(
                .openTab(
                    url: address ?? "about:blank", spaceId: store.model?.activeSpaceId,
                    parentTabId: parent, activate: true, pinned: false))
            if url == nil { handle(.focus) }
        }
    }

    func activate(_ id: String) {
        dismissChrome()
        command(.activateTab(id))
    }

    func createSpace() {
        prompt("New Space", hint: "Name") { [weak self] value in
            self?.command(.createSpace(name: value, iconGlyph: "square.stack", accentHex: "007AFF"))
        }
    }

    func perform(_ action: TabAction) {
        switch action {
        case .command(let command): self.command(command)
        case .close(let id): command(.closeTab(id))
        case .suspend(let id): Task { await pool.suspend(id) }
        case .inspect(let id):
            dismissChrome()
            Task {
                await send(.activateTab(id))
                if active?.key.tab == id { inspect() }
            }
        }
    }

    func menu() {
        let sheet = actions(isPrivate ? "Private Browsing" : "Wedged")
        if let page = active {
            let web = page.web
            if page.history.canMove(-1, in: web) { sheet.item("Back") { page.history.move(-1, in: web) } }
            if page.history.canMove(1, in: web) { sheet.item("Forward") { page.history.move(1, in: web) } }
            sheet.item(web.isLoading ? "Stop" : "Reload") {
                if web.isLoading { web.stopLoading() } else { web.reload() }
            }
        }
        sheet.item("Settings") { [weak self] in
            guard let self else { return }
            let settings = BrowserSettings(store: store) { [weak self] in self?.command($0) }
            present(UIHostingController(rootView: settings), animated: true)
        }
        sheet.item("Inspect Page") { [weak self] in self?.inspect() }
        if isPrivate || project != nil {
            sheet.item("Close Window") { [weak self] in self?.dismiss(animated: true) }
        } else {
            sheet.item("Private Window") { [weak self] in
                let browser = BrowserController(profile: .ephemeral(UUID()))
                browser.modalPresentationStyle = .fullScreen
                self?.present(browser, animated: true)
            }
            sheet.item("Extensions") { [weak self] in self?.extensionsMenu() }
            sheet.item("Open File…") { [weak self] in self?.pick(.file) }
            if !LocalProject.saved.isEmpty {
                sheet.item("Local Projects") { [weak self] in self?.projectsMenu() }
            }
            sheet.item("Web Apps") { [weak self] in self?.appsMenu() }
        }
        if let id = pool.active?.tab {
            sheet.item("Close Tab", style: .destructive) { [weak self] in self?.command(.closeTab(id)) }
        }
        present(sheet, animated: true)
    }

    func shield() {
        let blocker = pool.blocker
        let sheet = actions(blocker.revision == nil ? "Content Blocking · No lists loaded" : "Content Blocking")
        sheet.item(blocker.enabled ? "Disable Blocking" : "Enable Blocking") { [weak self] in
            let enabled = !blocker.enabled
            self?.command(.setAdblockEnabled(enabled))
        }
        if let host = active?.lastURL?.host?.lowercased() {
            let allow = !blocker.allowlist.contains(host)
            sheet.item(allow ? "Allow \(host)" : "Block on \(host)") { [weak self] in
                self?.command(.toggleSiteAllowlist(host: host))
            }
        }
        if !isPrivate {
            sheet.item("Import Local Rule List") { [weak self] in self?.pick(.rules) }
        }
        present(sheet, animated: true)
    }

    func actions(_ title: String) -> UIAlertController {
        let sheet = UIAlertController(title: title, message: nil, preferredStyle: .actionSheet)
        sheet.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        anchor(sheet)
        return sheet
    }

    func anchor(_ controller: UIViewController) {
        controller.popoverPresentationController?.sourceView = view
        controller.popoverPresentationController?.sourceRect = chrome.pose?.frame ?? chrome.anchor
    }

    func prompt(_ title: String, hint: String, action: @escaping (String) -> Void) {
        let sheet = UIAlertController(title: title, message: nil, preferredStyle: .alert)
        sheet.addTextField {
            $0.placeholder = hint
            $0.autocapitalizationType = .none
        }
        sheet.item("Continue") { [weak sheet] in
            if let value = sheet?.textFields?.first?.text?.trimmingCharacters(in: .whitespacesAndNewlines),
                !value.isEmpty
            {
                action(value)
            }
        }
        sheet.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        present(sheet, animated: true)
    }

    func report(_ error: Error) {
        guard !isBackground, !(error is CancellationError) else { return }
        notice("Wedged", error.localizedDescription)
    }
    func notice(_ title: String, _ message: String) {
        guard presentedViewController == nil, view.window != nil else { return }
        let sheet = UIAlertController(title: title, message: message, preferredStyle: .alert)
        sheet.addAction(UIAlertAction(title: "OK", style: .default))
        present(sheet, animated: true)
    }
}

extension UIAlertController {
    func item(_ name: String, style: UIAlertAction.Style = .default, action: @escaping @MainActor () -> Void) {
        addAction(UIAlertAction(title: name, style: style) { _ in action() })
    }
}
