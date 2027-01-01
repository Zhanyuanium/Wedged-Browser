#if WEDGED_SMOKE
    import Network
    import WebKit
    import WedgedCoreBridge

    // Launch twice with the same disposable SIMCTL_CHILD_WEDGED_DB_PATH and
    // --wedged-persistence-seed, then --wedged-persistence-verify. Compare RESTORE lines.
    @MainActor
    enum PersistenceSmoke {
        static func runIfRequested(_ browser: BrowserController) async {
            if CommandLine.arguments.contains("--wedged-chrome") {
                do {
                    try await chrome(browser)
                    print("PASS Apple chrome")
                    fflush(nil)
                    Darwin.exit(0)
                } catch {
                    print("FAIL Apple chrome", error, browser.active?.web.url as Any)
                    fflush(nil)
                    Darwin.exit(1)
                }
            }
            #if targetEnvironment(simulator)
            if CommandLine.arguments.contains("--wedged-document-title") {
                do {
                    try await documentTitle(browser)
                    print("PASS local file title and script update")
                    fflush(nil)
                    Darwin.exit(0)
                } catch {
                    print("FAIL local file title", error, browser.active?.web.title as Any,
                          browser.chrome.model?.selected?.displayTitle as Any)
                    fflush(nil)
                    Darwin.exit(1)
                }
            }
            if CommandLine.arguments.contains("--wedged-dark-reader") {
                await darkReader(browser)
                return
            }
            let seed = CommandLine.arguments.contains("--wedged-persistence-seed")
            guard seed || CommandLine.arguments.contains("--wedged-persistence-verify") else { return }
            do {
                guard let path = ProcessInfo.processInfo.environment["WEDGED_DB_PATH"], !path.isEmpty,
                    let root = browser.pool.profile.database?.deletingLastPathComponent(),
                    browser.pool.blocker.revision != nil
                else { throw CocoaError(.fileNoSuchFile) }
                let store = browser.store
                if seed {
                    let listener = try serve()
                    defer { listener.cancel() }
                    try await wait { (listener.port?.rawValue ?? 0) > 0 }
                    guard let port = listener.port,
                        let url = URL(string: "http://127.0.0.1:\(port.rawValue)/persistence")
                    else { throw URLError(.badURL) }
                    try await store.importCustomFilterList(name: "Probe", rawRules: "/probe.js$script")
                    try await browser.pool.reloadRules()
                    await browser.send(
                        .createSpace(name: "Persistence", iconGlyph: "circle", accentHex: "#458582"))
                    guard let surface = browser.active else { throw URLError(.unknown) }
                    surface.web.load(URLRequest(url: url))
                    try await wait { surface.web.title == "Blocked" && !surface.web.isLoading }
                    await browser.send(.toggleSiteAllowlist(host: "127.0.0.1"))
                    try await wait { surface.web.title == "Allowed" && !surface.web.isLoading && !surface.dirty }
                    let before = store.model?.syncPendingOpCount
                    guard await browser.pool.checkpoint(surface) else { throw CocoaError(.fileWriteUnknown) }
                    try await store.send(.refresh)
                    guard store.model?.syncPendingOpCount == before else { throw CocoaError(.coderInvalidValue) }
                    let manifest = try await store.parsePwaManifest(
                        manifestJson: #"{"name":"Probe","start_url":"/app"}"#, pageUrl: "https://example.org/")
                    let app = try await store.preparePwaInstallForPlatform(
                        candidate: manifest, iconsRootDir: root.appending(path: "Icons").path, platform: .ios)
                    let record = try await store.registerLocalProjectWithIdentity(
                        folderIdentity: "probe", displayName: "Probe", entryRelativePath: "a b.html")
                    guard let image = UIImage(contentsOfFile: app.iconPath), image.size.width > 0,
                        record.entryUrl == "wedged-project://\(record.id)/a%20b.html"
                    else { throw CocoaError(.fileReadCorruptFile) }
                }
                guard let model = store.model, model.selectedSpace?.name == "Persistence",
                    let tab = model.tabs.first(where: { $0.id == model.activeTabId }),
                    let surface = browser.active, surface.key.tab == tab.id,
                    URL(string: tab.url)?.path == "/persistence",
                    model.pwaApps.contains(where: { $0.startUrl == "https://example.org/app" }),
                    model.localProjects.contains(where: { $0.displayName == "Probe" }),
                    browser.pool.blocker.allowlist.contains("127.0.0.1"),
                    let saved = try await store.checkpoint(for: surface.token, url: tab.url),
                    UIImage(data: saved.snapshot) != nil
                else { throw CocoaError(.coderInvalidValue) }
                // On verify the listener has gone away. Only interactionState can restore this item.
                try await wait { surface.web.backForwardList.currentItem?.url.absoluteString == tab.url }
                print("RESTORE", model.activeSpaceId, tab.id, tab.url)
                if seed { surface.changed() }
                let start = ContinuousClock.now
                browser.background()
                guard await browser.pool.shutdown?.value == true, start.duration(to: .now) <= .milliseconds(500)
                else { throw URLError(.timedOut) }
                if seed && surface.dirty { throw CocoaError(.fileWriteUnknown) }
                print("DRAINED", start.duration(to: .now))
                browser.foreground()
                try await wait { browser.store !== store && browser.store.model?.activeTabId == tab.id }
                try await browser.store.send(.refresh)
                print("PASS persistence")
                fflush(nil)
                Darwin.exit(0)
            } catch {
                print("FAIL persistence", error, browser.active?.web.title ?? "", browser.active?.web.url as Any)
                fflush(nil)
                Darwin.exit(1)
            }
            #endif
        }

        private static func chrome(_ browser: BrowserController) async throws {
            guard let scene = browser.view.window?.windowScene else { throw URLError(.unknown) }
            print("LOCALE", ChromeLanguage.shared.locale, chromeText("tab.new"), browser.store.settings.map(\.title))
            scene.requestGeometryUpdate(.iOS(interfaceOrientations: .landscapeLeft))
            try await wait { browser.wide && browser.chrome.wide && !browser.chrome.moving }
            browser.togglePanel()
            try await wait { browser.chrome.open == 0 && !browser.chrome.moving }
            // Replay UIKit pan deltas through the real controller without ending
            // or re-grabbing between the outward and return legs.
            guard let pan = browser.view.gestureRecognizers?.compactMap({ $0 as? StagePan }).first else {
                throw URLError(.unknown)
            }
            browser.grab = .reveal
            let start = browser.chrome.layout.divider.midX
            var x = start
            for dx: CGFloat in [8, 64, 110, 118, -110, -90, -90, -10] {
                x += dx
                let point = pan.location(in: browser.view)
                pan.contact = CGPoint(x: point.x - dx, y: point.y)
                browser.drag(pan)
                let grip = browser.chrome.layout.divider.midX
                print("SIDEBAR", x, grip)
                guard abs(grip - x) < 0.5 else { throw CocoaError(.coderInvalidValue) }
            }
            pan.contact = nil
            browser.release(pan)
            try await wait { !browser.docked && browser.chrome.open == 0 && !browser.chrome.moving }
            print("PASS single contact reversal")
            scene.requestGeometryUpdate(.iOS(interfaceOrientations: .portrait))
            guard let web = browser.active?.web else { throw URLError(.unknown) }
            for host in ["github.com", "xuzhunzhi.github.io"] {
                let url = URL(string: "https://\(host)/")!
                web.load(URLRequest(url: url))
                try await wait { web.url?.host == host && !web.isLoading }
                try await wait { browser.store.icons.artwork(for: url)?.image != nil }
                let app = try await browser.saveWebApp(web.url!)
                let png = UIImage(contentsOfFile: app.iconPath)
                print("FAVICON", host, browser.store.icons.artwork(for: url)?.image?.width ?? 0,
                      "PWA", png?.size.width ?? 0)
                guard png?.size.width == 1024 else { throw CocoaError(.fileReadCorruptFile) }
            }
        }

        private static func documentTitle(_ browser: BrowserController) async throws {
            let file = URL.temporaryDirectory.appending(component: "Title \(UUID()).html")
            try "<title>QA TITLE 321</title><p>Document</p>".write(to: file, atomically: true, encoding: .utf8)
            defer { try? FileManager.default.removeItem(at: file) }
            browser.route(file)
            try await wait { browser.active?.web.title == "QA TITLE 321" && browser.active?.web.isLoading == false }
            guard let web = browser.active?.web,
                  let title = try await web.evaluateJavaScript("document.title") as? String,
                  title == "QA TITLE 321" else { throw CocoaError(.coderInvalidValue) }
            try await wait { browser.chrome.model?.selected?.displayTitle == title }
            _ = try await web.evaluateJavaScript("document.title = 'New document title'")
            try await wait { browser.chrome.model?.selected?.displayTitle == "New document title" }
            try await browser.store.send(.refresh)
            guard browser.store.model?.selected?.title == "New document title",
                  browser.store.model?.selected?.shortAddress == file.lastPathComponent
            else { throw CocoaError(.coderInvalidValue) }
        }

        // Opt-in only. Put the official Dark Reader CRX in Documents/dark.crx
        // in the disposable smoke container. Run twice to verify cold consent.
        private static func darkReader(_ browser: BrowserController) async {
            do {
                let id = "eimadpbcbfnmbkopoojfekhnkhdbieeh"
                let registry = browser.pool.extensions
                let fresh = browser.store.model?.extensions.isEmpty == true
                var requests = 0
                if fresh {
                    registry.ask = { name, _ in
                        requests += 1
                        return name == "Dark Reader" && browser.store.model?.extensions.first?.extensionId == id
                    }
                    let file = URL.documentsDirectory.appending(path: "dark.crx")
                    try await browser.importPackage(Data(contentsOf: file))
                }
                try await wait { registry.controller.extensionContexts.contains { $0.uniqueIdentifier == id } }
                guard requests == (fresh ? 1 : 0), let page = browser.active?.web else {
                    throw CocoaError(.coderInvalidValue)
                }
                var popup: WKWebView?
                let present = registry.present
                registry.present = { action in
                    try present?(action)
                    popup = action.popupWebView
                }
                let url = URL(string: "https://www.iana.org/help/example-domains")!
                page.load(URLRequest(url: url))
                try await wait { page.url == url && !page.isLoading && page.title == "Example Domains" }
                browser.runExtension(id)
                try await wait { popup != nil && popup?.isLoading == false }
                guard let popup else { throw URLError(.resourceUnavailable) }
                try await waitForScript("!!document.querySelector('.site-toggle')", in: popup)
                for (step, mode) in ["dynamic", "off", "dynamic"].enumerated() {
                    if step > 0 {
                        _ = try await popup.evaluateJavaScript("document.querySelector('.site-toggle').click()")
                    }
                    try await waitForScript("""
                        (document.documentElement.dataset.darkreaderMode || 'off') === '\(mode)' &&
                        (getComputedStyle(document.body).backgroundColor === 'rgb(255, 255, 255)') === \(mode == "off")
                        """, in: page)
                    print("DARK READER", mode, "permission prompts", requests)
                }
                if CommandLine.arguments.contains("--wedged-live-sites") {
                    browser.presentedViewController?.dismiss(animated: false)
                    for host in ["github.com", "bing.com"] {
                        let domain = host == "bing.com" ? "www.bing.com" : host
                        let url = URL(string: "https://\(domain)/")!
                        page.load(URLRequest(url: url))
                        try await waitForScript("""
                            (location.hostname === '\(host)' || location.hostname.endsWith('.\(host)')) &&
                            document.documentElement.dataset.darkreaderMode === 'dynamic' &&
                            document.querySelectorAll('style.darkreader').length > 0 &&
                            document.body?.children.length > 1
                            """, in: page)
                        print("PASS Dark Reader dynamic", page.url?.host ?? "")
                        fflush(nil)
                    }
                }
                print("PASS Dark Reader")
                fflush(nil)
                Darwin.exit(0)
            } catch {
                print("FAIL Dark Reader", error, browser.active?.web.url as Any, browser.active?.web.title as Any)
                fflush(nil)
                Darwin.exit(1)
            }
        }

        private static func waitForScript(_ script: String, in web: WKWebView) async throws {
            let deadline = ContinuousClock.now.advanced(by: .seconds(30))
            while try await web.evaluateJavaScript(script) as? Bool != true {
                guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
                try await Task.sleep(for: .milliseconds(100))
            }
        }

        private static func wait(_ condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now.advanced(by: .seconds(30))
            while !condition() {
                guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
                try await Task.sleep(for: .milliseconds(25))
            }
        }

        private static func serve() throws -> NWListener {
            let parameters = NWParameters.tcp
            parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
            let listener = try NWListener(using: parameters)
            listener.newConnectionHandler = { connection in
                connection.start(queue: .global())
                connection.receive(minimumIncompleteLength: 14, maximumLength: 4096) { bytes, _, _, _ in
                    let script = String(decoding: bytes ?? Data(), as: UTF8.self).hasPrefix("GET /probe.js ")
                    let body =
                        script
                        ? "document.title='Allowed'" : "<title>Blocked</title><script src='/probe.js'></script>"
                    let type = script ? "application/javascript" : "text/html"
                    let header =
                        "HTTP/1.1 200 OK\r\nContent-Type: \(type)\r\nContent-Length: \(body.utf8.count)\r\nConnection: close\r\n\r\n"
                    connection.send(
                        content: Data((header + body).utf8),
                        completion: .contentProcessed { _ in connection.cancel() })
                }
            }
            listener.start(queue: .global())
            return listener
        }
    }
#endif
