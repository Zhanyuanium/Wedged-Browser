import SwiftUI
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

extension BrowserController: PanelActions {
    func newSpace() { createSpace() }
    func select(_ tab: String) { activate(tab) }
    func switchSpace(_ id: String) { command(.switchSpace(id)) }
    func go(_ delta: Int) { if let p = active { p.history.move(delta, in: p.web) } }
    var history: [NavigationHistoryEntry] { active.map { $0.history.backEntries(in: $0.web) } ?? [] }
    func command(_ command: BrowserCommand) { Task { await send(command) } }

    func send(_ command: BrowserCommand) async {
        do {
            guard !isBackground else { return }
            if pool.shutdown != nil { await pool.foreground() }
            guard !isBackground else { return }
            let store = self.store
            if case .refresh = command {
                try await store.localize()
            } else {
                try await store.send(command)
                switch command {
                case .setAdblockEnabled, .toggleSiteAllowlist, .updateSetting: try await store.getSettings()
                default: break
                }
            }
            guard store === self.store, !isBackground else { return }
            switch command {
            case .updateSetting(let key, _) where AddressPreference(rawValue: key) != nil || SettingDescriptor.isMemoryDelay(key):
                break
            case .refresh, .setAdblockEnabled, .toggleSiteAllowlist, .updateSetting:
                if !store.sidebarCollapsible { sidebar = true }
                do { try await pool.reloadRules() } catch { report(error) }
            default: break
            }
            if store.model?.activeTabId == nil {
                try await store.send(
                    .openTab(
                        url: workspace?.absoluteString ?? "about:blank",
                        spaceId: store.model?.activeSpaceId,
                        parentTabId: nil, activate: true, pinned: false))
            }
            guard store === self.store, !isBackground, let model = store.model, !busy else { return }
            if pool.active?.tab != model.activeTabId {
                closeInspector()
            }
            pool.reconcile(model)
            for page in pool.live.values { page.flushPublication() }
            if let id = model.activeTabId {
                tabPager = Pager(scope: .tabs, ids: model.swipeIDs, selected: id)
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
        chrome.text = editingAddress ? draft : (label ?? (isPrivate ? chromeText("private.title") : ""))
        chrome.model = store.model
        chrome.shrink = exposed || editingAddress ? 0 : active?.follower.progress ?? 0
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
            if !docked && drawer.open { dismissChrome() }
            let address = value
            if let url = URL.address(address, search: store.searchTemplate) {
                if url.isFileURL {
                    openDocument(url)
                } else if allows(url) {
                    if let active { active.recovery.load(url) } else { newTab(url) }
                }
            } else if address.lowercased().hasPrefix("file:") {
                report(URLError(.unsupportedURL))
            }
        case .choose(let choice):
            handle(.dismiss)
            if let id = choice.tabId {
                activate(id)
            } else {
                handle(.submit(choice.urlOrAction))
            }
        case .newTab:
            newTab()
        case .tabs: togglePanel()
        case .closeList: dismissChrome()
        case .reload: active?.web.reload()
        case .restore:
            active?.follower = .init()
            chrome.shrink = 0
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

    func storedAddress(_ url: URL) -> String? {
        return allows(url) ? url.absoluteString : nil
    }

    func newTab(_ url: URL? = nil, parent: String? = nil) {
        let address = url.flatMap(storedAddress)
        if url != nil && address == nil { return }
        if !docked && drawer.open { dismissChrome() }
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
        prompt(chromeText("space.new"), hint: chromeText("space.name")) { [weak self] value in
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

    func shield() {
        let blocker = pool.blocker
        let sheet = actions(chromeText("page.contentBlocking"))
        sheet.item(chromeText("adblock.enabled.title") + " · " + chromeText(blocker.enabled ? "common.disabled" : "common.enabled")) { [weak self] in
            let enabled = !blocker.enabled
            self?.command(.setAdblockEnabled(enabled))
        }
        if let host = active?.lastURL?.host?.lowercased() {
            let allow = !blocker.allowlist.contains(host)
            sheet.item(chromeText(allow ? "blocking.addToAllowlist" : "blocking.removeFromAllowlist") + " · " + host) { [weak self] in
                self?.command(.toggleSiteAllowlist(host: host))
            }
        }
        if !isPrivate {
            sheet.item(chromeText("blocking.import")) { [weak self] in self?.pick(.rules) }
        }
        present(sheet, animated: true)
    }

    func actions(_ title: String) -> UIAlertController {
        let sheet = UIAlertController(title: title, message: nil, preferredStyle: .actionSheet)
        sheet.addAction(UIAlertAction(title: chromeText("common.cancel"), style: .cancel))
        anchor(sheet)
        return sheet
    }

    func anchor(_ controller: UIViewController) {
        controller.popoverPresentationController?.sourceView = view
        controller.popoverPresentationController?.sourceRect = chrome.layout.bar
    }

    func prompt(_ title: String, hint: String, action: @escaping (String) -> Void) {
        let sheet = UIAlertController(title: title, message: nil, preferredStyle: .alert)
        sheet.addTextField {
            $0.placeholder = hint
            $0.autocapitalizationType = .none
        }
        sheet.item(chromeText("common.confirm")) { [weak sheet] in
            if let value = sheet?.textFields?.first?.text?.trimmingCharacters(in: .whitespacesAndNewlines),
                !value.isEmpty
            {
                action(value)
            }
        }
        sheet.addAction(UIAlertAction(title: chromeText("common.cancel"), style: .cancel))
        present(sheet, animated: true)
    }

    func report(_ error: Error) {
        guard !isBackground, !(error is CancellationError) else { return }
        notice("Wedged", error.localizedDescription)
    }
    func notice(_ title: String, _ message: String) {
        guard presentedViewController == nil, view.window != nil else { return }
        let sheet = UIAlertController(title: title, message: message, preferredStyle: .alert)
        sheet.addAction(UIAlertAction(title: chromeText("common.ok"), style: .default))
        present(sheet, animated: true)
    }
}

extension UIAlertController {
    func item(_ name: String, style: UIAlertAction.Style = .default, action: @escaping @MainActor () -> Void) {
        addAction(UIAlertAction(title: name, style: style) { _ in action() })
    }
}
