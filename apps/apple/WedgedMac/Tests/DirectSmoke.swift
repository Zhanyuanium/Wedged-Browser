#if DIRECT_DIST && DEBUG
  import WebKit
  import WedgedCoreBridge

  // Drive the actual SwiftUI More menu in AppKit's tracking run loop.
  // No cross-process accessibility or input monitoring grant is needed.
  @MainActor private final class ToolsMenuProbe: NSObject {
    var selected = false
    var extensionName: String?

    func click(_ browser: Browser) {
      guard let window = browser.window else { return }
      let more = browser.c.ui.layout.more
      let center = CGPoint(x: more.midX, y: more.midY)
      let point = browser.stage.convert(center, to: nil)
      NotificationCenter.default.addObserver(self, selector: #selector(tracking(_:)),
          name: NSMenu.didBeginTrackingNotification, object: nil)
      for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
        guard let event = NSEvent.mouseEvent(with: type, location: point, modifierFlags: [],
          timestamp: CACurrentMediaTime(), windowNumber: window.windowNumber, context: nil,
          eventNumber: 1, clickCount: 1, pressure: 1) else { return }
        NSApp.postEvent(event, atStart: false)
      }
    }

    @objc private func tracking(_ notification: Notification) {
      guard let menu = notification.object as? NSMenu else { return }
      perform(#selector(selectItem(_:)), with: menu, afterDelay: 0.1, inModes: [.eventTracking, .default])
    }

    @objc private func selectItem(_ menu: NSMenu) {
      guard let page = menu.item(withTitle: chromeText("more.thisPage"))?.submenu else {
        menu.cancelTracking()
        return
      }
      page.update()
      let target = extensionName == nil ? page : page.item(withTitle: chromeText("page.extensions"))?.submenu
      target?.update()
      let hasInstall = page.item(withTitle: chromeText("page.installPwa")) != nil &&
        target?.item(withTitle: chromeText("extensions.installPackage")) != nil
      menu.cancelTracking()
      guard let target, extensionName == nil || hasInstall else { return }
      let index = target.indexOfItem(withTitle: extensionName ?? chromeText("page.devtools"))
      guard index >= 0, target.item(at: index)?.isEnabled == true else { return }
      selected = true
      target.performActionForItem(at: index)
    }
  }

  extension MacSmoke {
    // Opt in with an external HTML document and a disposable WEDGED_DB_PATH
    // containing the installed extension and its existing user consent.
    static func verifyFileExtensions(_ browser: Browser) async {
      do {
        guard ProcessInfo.processInfo.environment["WEDGED_DB_PATH"] != nil,
              browser.profile == .primary, !browser.standalone else { throw CocoaError(.coderInvalidValue) }
        let registry = browser.pool.extensions
        var prompts = 0
        registry.ask = { _, _ in prompts += 1; return false }
        for _ in 0..<200 where browser.c.model?.selected?.shortAddress != "title.html" {
          try await Task.sleep(for: .milliseconds(40))
        }
        guard let web = browser.pool.current?.web, web.url?.isFileURL == true,
              let record = browser.c.model?.extensions.first(where: { $0.name == "Dark Reader" && $0.enabled })
        else { throw CocoaError(.fileReadUnknown) }
        for _ in 0..<200 where !registry.controller.extensionContexts.contains(where: { $0.uniqueIdentifier == record.extensionId }) {
          try await Task.sleep(for: .milliseconds(40))
        }
        guard prompts == 0, registry.controller.extensionContexts.contains(where: { $0.uniqueIdentifier == record.extensionId })
        else { throw CocoaError(.fileReadNoPermission) }
        print("PASS cold external file with approved Dark Reader, zero permission prompts")
        browser.handle(.submit("https://github.com/"))
        for _ in 0..<400 where browser.c.model?.selected?.shortAddress != "github.com" || web.isLoading {
          try await Task.sleep(for: .milliseconds(50))
        }
        guard web.url?.host == "github.com" else { throw URLError(.cannotLoadFromNetwork) }
        var popup: WKWebView?
        let present = registry.present
        registry.present = { action in
          try present?(action)
          popup = action.popupWebView
        }
        let menu = ToolsMenuProbe()
        menu.extensionName = record.name
        defer { NotificationCenter.default.removeObserver(menu) }
        menu.click(browser)
        for _ in 0..<250 {
          if let popup, !popup.isLoading,
             try await popup.evaluateJavaScript("!!document.querySelector('.site-toggle')") as? Bool == true { break }
          try await Task.sleep(for: .milliseconds(50))
        }
        guard menu.selected, prompts == 0, let popup,
              try await popup.evaluateJavaScript("!!document.querySelector('.site-toggle')") as? Bool == true
        else { throw CocoaError(.coderInvalidValue) }
        print("PASS GitHub install, CRX/ZIP, Dark Reader menu and loaded popup")
        registry.dismiss?()
        browser.window?.close()
      } catch {
        print("FAIL external entry", error, browser.c.banner ?? "")
        fflush(nil)
        Darwin._exit(1)
      }
    }

    // [STORE-GATE: MAC-INSPECTOR] [STORE-GATE: MAC-SANDBOX]
    static func verifyDirect(_ browser: Browser, root: URL, check: (Bool, String) -> Void)
      async throws
    {
      let web = browser.pool.current!.web
      browser.window?.setContentSize(NSSize(width: 1260, height: 780))
      if !browser.c.sidebar { browser.toggleSidebar() }
      // Give the restored tab's SwiftUI toolbar time to settle before posting input.
      try await Task.sleep(for: .milliseconds(400))
      let menu = ToolsMenuProbe()
      defer { NotificationCenter.default.removeObserver(menu) }
      menu.click(browser)
      // WebKit can detach into a separate window when the page is narrow.
      func frontend(in view: NSView) -> WKWebView? {
        if let other = view as? WKWebView, other.url?.scheme == "inspector-resource", other.window?.isVisible == true,
           !other.isHiddenOrHasHiddenAncestor { return other }
        for child in view.subviews {
          if let other = frontend(in: child) { return other }
        }
        return nil
      }
      var populated = false
      for _ in 0..<150 {
        if NativeInspector.visible(web),
           let other = NSApp.windows.compactMap({ $0.contentView.flatMap { frontend(in: $0) } }).first,
           other.visibleRect.height > 60,
           other.visibleRect.width > 100, !other.isLoading,
           let content = try? await other.evaluateJavaScript("document.body.innerText.trim().length") as? Int,
           content > 0 {
          populated = true
          break
        }
        try await Task.sleep(for: .milliseconds(30))
      }
      check(menu.selected, "More > This Page > Developer Tools menu action")
      check(populated, "native Inspector visible with nonempty frontend")
      // Repeat the action after WebKit restores any previously detached frontend.
      browser.inspect()
      for _ in 0..<100 where frontend(in: browser.stage) == nil {
        try await Task.sleep(for: .milliseconds(30))
      }
      guard let window = browser.window, let tools = frontend(in: browser.stage) else {
        check(false, "attached Inspector in the wide window")
        return
      }
      for width in [284.0, 366, 248] {
        browser.c.sidebarWidth = width
        browser.layout()
        try await Task.sleep(for: .milliseconds(380))
        let rect = tools.convert(tools.bounds, to: browser.stage)
        let page = web.convert(web.bounds, to: browser.stage)
        check(tools.window === window && rect.minX >= browser.c.divider.maxX &&
              rect.minX >= browser.c.panel.maxX && !rect.intersects(page) &&
              rect.minX == page.minX && web.obscuredContentInsets.left == 0 &&
              rect.height > 60 && browser.c.pane == nil, "exclusive native inspector clear of sidebar at \(width)")
      }
      check(
        NativeInspector.show(browser.pool.current!.web, detached: true), "native Inspector detach")
      for _ in 0..<100 where tools.window === window || web.convert(web.bounds, to: browser.stage).minX != browser.c.inset {
        try await Task.sleep(for: .milliseconds(30))
      }
      let background = browser.pool.current?.subviews.compactMap { $0 as? NSBackgroundExtensionView }.first
      let center = web.convert(CGPoint(x: web.bounds.midX, y: web.bounds.midY), to: browser.stage)
      let hit = browser.stage.hitTest(center)
      check(hit === web || hit?.isDescendant(of: web) == true, "extended background passes input to WebKit")
      check(tools.window !== window && web.obscuredContentInsets.left == 0 &&
            web.convert(web.bounds, to: browser.stage).minX == browser.c.inset &&
            background?.frame == browser.pool.bounds && background?.contentView === web.superview,
            "detaching restores full web background and inset content")
      let start = URL(string: "https://probe.invalid/\(UUID())")!
      let candidate = try await browser.store.parsePwaManifest(
        manifestJson: #"{"name":"Probe"}"#, pageUrl: start.absoluteString)
      let app = try await browser.store.preparePwaInstallForPlatform(
        candidate: candidate, iconsRootDir: root.path, platform: .macos)
      try await verifyLauncher(browser, app: app, root: root)
    }

    static func verifyLauncher(_ browser: Browser, app: PwaAppInfo, root: URL) async throws {
      let identity = app.id
      defer { UserDefaults.standard.removeObject(forKey: "launcher." + identity) }
      let artifact = try await Task.detached {
        let artifact = try Launcher.install(app: app, hostID: Bundle.main.bundleIdentifier!, output: root)
        let verification = Process()
        verification.executableURL = URL(filePath: "/usr/bin/codesign")
        verification.arguments = ["--verify", "--strict", "--deep", artifact.path]
        try verification.run()
        verification.waitUntilExit()
        guard verification.terminationStatus == 0 else { throw CocoaError(.executableLoad) }
        return artifact
      }.value
      let route = URL(string: "wedged://pwa/" + identity)!
      guard Launcher.resolve(route)?.start.absoluteString == app.startUrl else { throw URLError(.badURL) }
      try await browser.store.send(.updatePwaShortcutPath(id: identity, path: artifact.path))
      guard browser.store.model?.pwaApps.first(where: { $0.id == identity })?.shortcutPath == artifact.path
      else { throw CocoaError(.fileWriteUnknown) }
      print("PASS launcher signature, registration and PWA route")
      let profile = root.appending(path: "ColdStart", directoryHint: .isDirectory)
      try FileManager.default.createDirectory(at: profile, withIntermediateDirectories: true)
      let approvals = profile.appending(path: "ExtensionApprovals.json")
      let saved = try JSONEncoder().encode(["example": "<all_urls>"])
      try saved.write(to: approvals)
      let config = NSWorkspace.OpenConfiguration()
      config.environment = ["WEDGED_DB_PATH": profile.appending(path: "profile.sqlite").path]
      config.arguments = ["--wedged-handoff-smoke"]
      let running = try await NSWorkspace.shared.openApplication(at: artifact, configuration: config)
      defer { if !running.isTerminated { running.terminate() } }
      for _ in 0..<100 where !running.isActive && !running.isTerminated {
        try await Task.sleep(for: .milliseconds(50))
      }
      try await Task.sleep(for: .seconds(1))
      guard running.bundleIdentifier == "app.doubao.wedged.pwa." + identity,
            NSWorkspace.shared.frontmostApplication?.processIdentifier == running.processIdentifier,
            running.processIdentifier != ProcessInfo.processInfo.processIdentifier,
            !running.isTerminated, running.icon != nil, try Data(contentsOf: approvals) == saved
      else { throw CocoaError(.executableLoad) }
      print("PASS persistent PWA foreground identity, icon and untouched primary grants")
      func handoff() -> Browser? {
        NSApp.windows.compactMap { ($0 as? BrowserWindow)?.browser }.first { $0 !== browser }
      }
      for _ in 0..<200 where handoff()?.c.model == nil { try await Task.sleep(for: .milliseconds(50)) }
      guard let opened = handoff(), opened.profile == .primary, !opened.standalone,
            opened.store === browser.store, try Data(contentsOf: approvals) == saved
      else { throw CocoaError(.coderInvalidValue) }
      print("PASS standalone New Window hands off to primary browser process")
      opened.window?.close()
      running.terminate()
      for _ in 0..<100 where !running.isTerminated { try await Task.sleep(for: .milliseconds(30)) }
    }
  }
#endif
