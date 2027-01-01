import AppIntents
import UIKit
import SwiftUI
import WebKit
import WedgedCoreBridge

/// Retain one launch request across a cold start. Only the foreground scene consumes it.
@MainActor
final class LaunchRequests {
    static let shared = LaunchRequests()
    weak var scene: BrowserController?
    var pending: URL?

    func launch(_ url: URL) {
        pending = url
        if let scene { deliver(to: scene) }
    }

    func deliver(to browser: BrowserController) {
        guard browser.presentingViewController == nil else { return }
        scene = browser
        if let pending {
            self.pending = nil
            browser.route(pending)
        }
    }
}

struct OpenWebApp: AppIntent {
    static let title: LocalizedStringResource = "Open Web App"
    static let supportedModes: IntentModes = .foreground
    @Parameter(title: "Web Address") var url: URL

    @MainActor
    func perform() async throws -> some IntentResult {
        guard url.scheme == "https", url.isWebPage else { throw URLError(.badURL) }
        LaunchRequests.shared.launch(url)
        return .result()
    }
}

struct WebShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: OpenWebApp(), phrases: ["Open web app in \(.applicationName)"],
            shortTitle: "Open Web App", systemImageName: "safari")
    }
}

extension BrowserController {
    func allows(_ url: URL) -> Bool {
        guard let workspace else { return url.isWebPage }
        return url.scheme == workspace.scheme && url.host == workspace.host && url.port == workspace.port
    }

    func route(_ input: URL) {
        guard ready, !isBackground, pool.shutdown == nil, store.model != nil else {
            incoming = input
            return
        }
        if input.isFileURL {
            openDocument(input)
            return
        }
        var url = input
        if input.scheme == "wedged" {
            if input.host == "app",
                let app = store.model?.pwaApps.first(where: { $0.id == input.lastPathComponent }),
                let start = URL(string: app.startUrl)
            {
                url = start
            } else if input.host == "open",
                let value = URLComponents(url: input, resolvingAgainstBaseURL: false)?.queryItems?.first(where: {
                    $0.name == "url"
                })?.value,
                let target = URL(string: value)
            {
                url = target
            }
        }
        guard url.isWebPage, url.scheme == "https", presentedViewController == nil else { return }
        let browser = BrowserController(profile: .workspace(UUID()))
        browser.workspace = url
        browser.workspaceApp = store.model?.pwaApps.first { $0.startUrl == url.absoluteString }
        browser.modalPresentationStyle = .fullScreen
        present(browser, animated: true)
    }

    func appsMenu() {
        let sheet = actions(chromeText("more.webApps"))
        if let page = active?.lastURL, page.scheme == "https" {
            sheet.item(chromeText("page.installPwa")) { [weak self] in
                guard let self else { return }
                Task {
                    do {
                        let app = try await saveWebApp(page)
                        if let start = URL.web(app.startUrl) { route(start) }
                    } catch { report(error) }
                }
            }
            sheet.item(chromeText("pwa.open")) { [weak self] in self?.route(page) }
            sheet.item(chromeText("pwa.shortcut")) { [weak self] in
                guard let self else { return }
                Task {
                    do {
                        let app = try await saveWebApp(page)
                        let shortcut = ShortcutSheet(app: app)
                        present(UIHostingController(rootView: shortcut), animated: true)
                    } catch { report(error) }
                }
            }
        }
        present(sheet, animated: true)
    }

    func saveWebApp(_ page: URL) async throws -> PwaAppInfo {
        guard page.isWebPage, page.scheme == "https", let surface = active, surface.web.url == page,
            let root = pool.profile.database?.deletingLastPathComponent()
        else { throw URLError(.badURL) }
        let token = surface.token
        let manifest: WebAppManifest
        do {
            manifest = try await store.manifest(in: surface.web)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            // A missing or malformed optional manifest still permits a page shortcut.
            let data = try JSONEncoder().encode(["name": surface.web.title ?? page.host ?? chromeText("more.webApps")])
            manifest = try await store.parsePwaManifest(
                manifestJson: String(decoding: data, as: UTF8.self), pageUrl: page.absoluteString)
        }
        guard active === surface, token == surface.token, surface.web.url == page, !isBackground
        else { throw CancellationError() }
        let app = try await store.preparePwaInstallForPlatform(
            candidate: manifest, iconsRootDir: root.appending(path: "Icons").path, platform: .ios)
        refreshChrome()
        return app
    }

    func installWorkspaceExit() {
        guard workspace != nil else { return }
        let edge = UISwipeGestureRecognizer(target: self, action: #selector(revealExit))
        edge.direction = .down
        edge.numberOfTouchesRequired = 2
        view.addGestureRecognizer(edge)
        let close = UIKeyCommand(
            input: UIKeyCommand.inputEscape, modifierFlags: [], action: #selector(exitWorkspace))
        addKeyCommand(close)
        revealExit()
    }

    @objc func revealExit() {
        banner.configuration = .glass()
        banner.setTitle(chromeText("window.close") + (workspaceApp.map { " · " + $0.name } ?? ""), for: .normal)
        if let app = workspaceApp {
            Task { [weak self] in
                let icon = await app.thumbnail()
                self?.banner.configuration?.image = icon
                self?.banner.configuration?.imagePadding = 8
            }
        }
        banner.isHidden = false
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(4))
            self?.banner.isHidden = true
        }
    }

    @objc func exitWorkspace() { dismiss(animated: true) }
}

extension PwaAppInfo {
    func thumbnail() async -> UIImage? {
        guard let data = try? await Task.detached(priority: .utility, operation: {
            try Data(contentsOf: URL(filePath: iconPath))
        }).value, let image = UIImage(data: data) else { return nil }
        return await image.byPreparingThumbnail(ofSize: CGSize(width: 32, height: 32))
    }
}

/// Shortcuts owns Home Screen creation. Offer the installed PNG as an
/// image and keep the start URL available to the Open Web App intent.
private struct ShortcutSheet: View {
    let app: PwaAppInfo
    @Environment(\.dismiss) private var dismiss
    @State private var png: Data?
    @State private var unavailable = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                if let png, let icon = UIImage(data: png) {
                    Image(uiImage: icon).resizable().scaledToFit().frame(width: 96, height: 96)
                        .clipShape(.rect(cornerRadius: 22))
                        .accessibilityLabel(chromeText("a11y.siteIcon"))
                    ShareLink(item: URL(filePath: app.iconPath)) {
                        Label(chromeText("page.share"), systemImage: "square.and.arrow.up")
                    }
                }
                Text(app.name).font(.title2)
                Text(app.startUrl).textSelection(.enabled)
                Button(chromeText("common.copy") + " · " + chromeText("pwa.shortcut"), systemImage: "doc.on.doc") {
                    var item: [String: Any] = ["public.utf8-plain-text": app.startUrl]
                    item["public.png"] = png
                    UIPasteboard.general.setItems([item], options: [
                        .localOnly: true, .expirationDate: Date().addingTimeInterval(300)
                    ])
                    UIApplication.shared.open(URL(string: "shortcuts://create-shortcut")!) { success in
                        unavailable = !success
                    }
                }.buttonStyle(.glassProminent)
                if unavailable { Text(chromeText("pwa.unavailable")) }
            }.padding()
            .navigationTitle(chromeText("pwa.shortcut"))
            .toolbar { Button(chromeText("common.done")) { dismiss() } }
        }
        .task {
            png = try? await Task.detached(priority: .utility) {
                try Data(contentsOf: URL(filePath: app.iconPath))
            }.value
        }
    }
}
