#if DIRECT_DIST && DEBUG
  import WebKit
  import WedgedCoreBridge

  // Drive the actual SwiftUI More menu in AppKit's tracking run loop.
  // No cross-process accessibility or input monitoring grant is needed.
  @MainActor private final class ToolsMenuProbe: NSObject {
    var selected = false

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
      guard let page = menu.item(withTitle: "This Page")?.submenu else {
        menu.cancelTracking()
        return
      }
      page.update()
      let index = page.indexOfItem(withTitle: "Developer Tools")
      menu.cancelTracking()
      guard index >= 0, page.item(at: index)?.isEnabled == true else { return }
      selected = true
      page.performActionForItem(at: index)
    }
  }

  extension MacSmoke {
    // [STORE-GATE: MAC-INSPECTOR] [STORE-GATE: MAC-SANDBOX]
    static func verifyDirect(_ browser: Browser, root: URL, check: (Bool, String) -> Void)
      async throws
    {
      let web = browser.pool.current!.web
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
      check(
        NativeInspector.show(browser.pool.current!.web, detached: true), "native Inspector detach")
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
        let artifact = try Launcher.install(app: app, hostID: "app.doubao.wedged", output: root)
        let verification = Process()
        verification.executableURL = URL(filePath: "/usr/bin/codesign")
        verification.arguments = ["--verify", "--strict", "--deep", artifact.path]
        try verification.run()
        verification.waitUntilExit()
        guard verification.terminationStatus == 0 else { throw CocoaError(.executableLoad) }
        return artifact
      }.value
      let route = URL(string: "wedged://pwa/" + identity)!
      guard Launcher.resolve(route)?.absoluteString == app.startUrl else { throw URLError(.badURL) }
      try await browser.store.send(.updatePwaShortcutPath(id: identity, path: artifact.path))
      guard browser.store.model?.pwaApps.first(where: { $0.id == identity })?.shortcutPath == artifact.path
      else { throw CocoaError(.fileWriteUnknown) }
      print("PASS launcher signature, registration and PWA route")
    }
  }
#endif
