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
        BrowserPanel(state, isPrivate: owner?.isPrivate == true) { item in
            if let owner { command(item, owner) }
        }.ignoresSafeArea()
    }

    @ViewBuilder private func command(_ item: ChromeEntry, _ b: BrowserController) -> some View {
        let url = URL.web(state.model?.selected?.url)
        switch item.id {
        case "page.share":
            if let url { ShareLink(item: url) { Label(item.label, systemImage: "square.and.arrow.up") } }
            else { Text(item.label) }
        case "page.copyLink": Button(item.label, systemImage: "link") { UIPasteboard.general.url = url }
        case "tab.pin":
            Button(item.label, systemImage: "pin") {
                if let tab = state.model?.selected { b.command(.togglePinTab(tab.id)) }
            }
        case "page.find":
            Button(item.label, systemImage: "magnifyingglass") { [weak b] in
                guard let b else { return }
                b.prompt(item.label, hint: chromeText("find.placeholder")) { [weak b] text in
                    b?.active?.web.find(text) { result in
                        if !result.matchFound { b?.notice(item.label, chromeText("find.noMatches")) }
                    }
                }
            }
        case "page.contentBlocking": Button(item.label, systemImage: "hand.raised") { b.shield() }
        case "page.extensions": Button(item.label, systemImage: "puzzlepiece.extension") { b.extensionsMenu() }
            .disabled(b.isPrivate)
        case "page.installPwa": Button(item.label, systemImage: "plus.app") { b.appsMenu() }
        case "page.devtools": Button(item.label, systemImage: "hammer") { b.inspect() }
        case "more.privateWindow":
            Button(b.isPrivate ? chromeText("private.exit") : item.label, systemImage: "eyeglasses") {
                if b.isPrivate { b.dismiss(animated: true) }
                else {
                    let browser = BrowserController(profile: .ephemeral(UUID()))
                    browser.modalPresentationStyle = .fullScreen
                    b.present(browser, animated: true)
                }
            }
        case "more.history":
            Button(item.label, systemImage: "clock") {
                b.present(UIHostingController(rootView: HistoryView(b)), animated: true)
            }
        case "more.downloads":
            Button(item.label, systemImage: "arrow.down.circle") {
                b.present(UIHostingController(rootView: DownloadsView(b.store.downloads)), animated: true)
            }
        case "more.openSidebar", "more.closeSidebar", "more.openTabList", "more.closeTabList":
            Button(item.label, systemImage: "sidebar.left") { b.togglePanel() }
        case "more.settings":
            Button(item.label, systemImage: "gearshape") { [weak b] in
                guard let b else { return }
                let settings = BrowserSettings(store: b.store) { [weak b] in b?.command($0) }
                b.present(UIHostingController(rootView: settings), animated: true)
            }
        case "more.webApps":
            Button(item.label, systemImage: "square.grid.2x2") { [weak b] in
                guard let b else { return }
                let library = WebAppLibrary(apps: state.model?.pwaApps ?? []) { [weak b] url in
                    b?.dismiss(animated: true) { b?.route(url) }
                }
                b.present(UIHostingController(rootView: library), animated: true)
            }
        default: EmptyView()
        }
    }
}

private struct WebAppLibrary: View {
    let apps: [PwaAppInfo]
    let open: (URL) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var icons: [String: UIImage] = [:]

    var body: some View {
        NavigationStack {
            List(apps) { app in
                Button {
                    if let url = URL.web(app.startUrl) { open(url) }
                } label: {
                    Label {
                        Text(app.name)
                    } icon: {
                        if let icon = icons[app.id] {
                            Image(uiImage: icon).resizable().scaledToFit().frame(width: 32, height: 32)
                        } else {
                            Image(systemName: "globe")
                        }
                    }
                }
                .task(id: app.iconPath) { icons[app.id] = await app.thumbnail() }
            }
            .navigationTitle(chromeText("more.webApps"))
            .toolbar { Button(chromeText("common.done")) { dismiss() } }
        }
    }
}
