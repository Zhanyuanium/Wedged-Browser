#if DIRECT_DIST && DEBUG
  import WebKit
  import WedgedCoreBridge

  extension MacSmoke {
    // [STORE-GATE: MAC-INSPECTOR] [STORE-GATE: MAC-SANDBOX]
    static func verifyDirect(_ browser: Browser, root: URL, check: (Bool, String) -> Void)
      async throws
    {
      let web = browser.pool.current!.web
      browser.inspect()
      for _ in 0..<100 where !NativeInspector.visible(web) {
        try await Task.sleep(for: .milliseconds(30))
      }
      check(NativeInspector.visible(web), "native Inspector visible")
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
