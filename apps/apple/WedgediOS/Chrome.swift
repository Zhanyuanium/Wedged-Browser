import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

final class BarContainer: UIView {
    var accepts: (CGPoint) -> Bool = { _ in false }
    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool { accepts(point) }
}

struct MobileChrome: View {
    let state: PanelState
    private var owner: BrowserController? { state.actions as? BrowserController }
    var body: some View {
        ZStack {
            if state.open > 0 && !state.wide {
                Color.black.opacity(0.15 * state.open)
                    .onTapGesture { owner?.dismissChrome() }
            }
            OnePanel(state) {
                page
            } browser: {
                more
            }
        }.ignoresSafeArea()
    }

    @ViewBuilder private var page: some View {
        if let b = owner {
            let url = URL.web(state.model?.selected?.url)
            if let url {
                ShareLink(item: url)
                Button("Copy Link", systemImage: "link") { UIPasteboard.general.url = url }
            }
            if let tab = state.model?.selected {
                Button(tab.isPinned ? "Unpin Tab" : "Pin Tab", systemImage: "pin") {
                    b.command(.togglePinTab(tab.id))
                }
            }
            Divider()
            Button("Find in Page", systemImage: "magnifyingglass") { [weak b] in
                guard let b else { return }
                b.prompt("Find in Page", hint: "Text") { [weak b] text in
                    b?.active?.web.find(text) { result in
                        if !result.matchFound { b?.notice("Find in Page", "No matches") }
                    }
                }
            }
            Button("Content Blocking", systemImage: "hand.raised") { b.shield() }
            if !b.isPrivate && b.project == nil {
                Button("Extensions", systemImage: "puzzlepiece.extension") { b.extensionsMenu() }
                if url?.scheme == "https" {
                    Button("Install as Web App", systemImage: "plus.app") { b.appsMenu() }
                }
            }
            Divider()
            Button("Developer Tools", systemImage: "hammer") { b.inspect() }
        }
    }

    @ViewBuilder private var more: some View {
        if let b = owner {
            if b.isPrivate || b.project != nil {
                Button("Close Window", systemImage: "xmark") { b.dismiss(animated: true) }
            } else {
                Button("Private Window", systemImage: "eyeglasses") {
                    let browser = BrowserController(profile: .ephemeral(UUID()))
                    browser.modalPresentationStyle = .fullScreen
                    b.present(browser, animated: true)
                }
            }
            let titles = b.history
            Menu("History", systemImage: "clock") {
                if titles.isEmpty { Text("No Previous Pages") }
                ForEach(titles.indices, id: \.self) { i in Button(titles[i]) { b.go(-1 - i) } }
            }.disabled(titles.isEmpty)
            if !b.isPrivate && b.project == nil {
                Button("Downloads", systemImage: "arrow.down.circle") {
                    b.pick(.file, directory: .downloadsDirectory)
                }
                Button("Open File…", systemImage: "doc") { b.pick(.file) }
                if !LocalProject.saved.isEmpty {
                    Button("Local Projects", systemImage: "folder") { b.projectsMenu() }
                }
                if state.model?.pwaApps.isEmpty == false {
                    Menu("Web Apps", systemImage: "square.grid.2x2") {
                        ForEach(state.model?.pwaApps ?? []) { app in
                            Button(app.name) { if let url = URL.web(app.startUrl) { b.route(url) } }
                        }
                    }
                }
            }
            Divider()
            Button(state.open > 0.5 ? "Close Tab List" : "Open Tab List", systemImage: "sidebar.left") {
                b.handle(.tabs)
            }.disabled(b.wide && !b.store.sidebarCollapsible)
            Button("Settings", systemImage: "gearshape") { [weak b] in
                guard let b else { return }
                let settings = BrowserSettings(store: b.store) { [weak b] in b?.command($0) }
                b.present(UIHostingController(rootView: settings), animated: true)
            }
        }
    }
}
