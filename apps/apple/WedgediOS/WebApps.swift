import AppIntents
import UIKit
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
        if let project { return project.contains(url) }
        guard let workspace else { return url.isWebPage }
        return url.scheme == workspace.scheme && url.host == workspace.host && url.port == workspace.port
    }

    func route(_ input: URL) {
        guard ready, store.model != nil else {
            incoming = input
            return
        }
        if input.isFileURL {
            pendingFile = input
            grantBanner()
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
        browser.modalPresentationStyle = .fullScreen
        present(browser, animated: true)
    }

    func appsMenu() {
        let sheet = actions("Web Apps")
        for app in store.model?.pwaApps ?? [] {
            if let url = URL(string: app.startUrl) {
                sheet.item(app.name) { [weak self] in self?.route(url) }
            }
        }
        if let page = active?.lastURL, page.scheme == "https" {
            sheet.item("Save Web App") { [weak self] in
                guard let self else { return }
                Task {
                    do {
                        let app = try await saveWebApp(page)
                        notice(app.name, "Saved to Web Apps. Use Shortcuts to add it to your Home Screen.")
                    } catch { report(error) }
                }
            }
            sheet.item("Open in Workspace") { [weak self] in self?.route(page) }
            #if DIRECT_DIST
                addProfileAction(to: sheet, page: page)
            #endif
        }
        sheet.item("Add to Home Screen with Shortcuts") { [weak self] in
            self?.notice(
                "Shortcuts",
                "Create a shortcut with Wedged’s Open Web App action. Enter the HTTPS address, then choose Add to Home Screen from the shortcut menu."
            )
        }
        present(sheet, animated: true)
    }

    func saveWebApp(_ page: URL) async throws -> PwaAppInfo {
        guard page.isWebPage, page.scheme == "https", let surface = active, surface.web.url == page,
            let root = pool.profile.database?.deletingLastPathComponent(), project == nil
        else { throw URLError(.badURL) }
        let token = surface.token
        let script = """
            const link = document.querySelector('link[rel~="manifest"]');
            if (!link) return JSON.stringify({name: document.title});
            const response = await fetch(link.href, {signal: AbortSignal.timeout(5000)});
            if (!response.ok) throw Error("Cannot load web app manifest");
            return await response.text();
            """
        let value = try await surface.web.callAsyncJavaScript(script, arguments: [:], contentWorld: .defaultClient)
        guard let json = value as? String else { throw CocoaError(.fileReadCorruptFile) }
        let manifest = try await store.parsePwaManifest(manifestJson: json, pageUrl: page.absoluteString)
        guard active === surface, token == surface.token, surface.web.url == page, !isBackground
        else { throw CancellationError() }
        return try await store.preparePwaInstallForPlatform(
            candidate: manifest, iconsRootDir: root.appending(path: "Icons").path, platform: .ios)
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
        banner.setTitle("Close · Swipe down with two fingers to show", for: .normal)
        banner.isHidden = false
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(4))
            self?.banner.isHidden = true
        }
    }

    @objc func exitWorkspace() { dismiss(animated: true) }
}
