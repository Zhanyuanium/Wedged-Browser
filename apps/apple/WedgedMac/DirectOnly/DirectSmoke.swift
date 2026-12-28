#if DIRECT_DIST && DEBUG
  import WebKit

  extension MacSmoke {
    // [STORE-GATE: MAC-INSPECTOR] [STORE-GATE: MAC-SANDBOX]
    static func verifyDirect(_ browser: Browser, root: URL, check: (Bool, String) -> Void)
      async throws
    {
      check(
        NativeInspector.show(browser.pool.current!.web, detached: false), "native Inspector attach")
      check(
        NativeInspector.show(browser.pool.current!.web, detached: true), "native Inspector detach")
      let start = URL(string: "https://probe.invalid/\(UUID())")!
      let identity = Launcher.identity(start)
      defer { UserDefaults.standard.removeObject(forKey: "launcher." + identity) }
      let artifact = try await Task.detached {
        try Launcher.install(
          name: "Probe", start: start, hostID: "app.doubao.wedged", icon: nil, output: root)
      }.value
      let verification = Process()
      verification.executableURL = URL(filePath: "/usr/bin/codesign")
      verification.arguments = ["--verify", "--strict", "--deep", artifact.path]
      try verification.run()
      verification.waitUntilExit()
      check(verification.terminationStatus == 0, "launcher signature")
      let route = URL(string: "wedged://pwa/" + identity)!
      check(Launcher.resolve(route) == start, "PWA route")
    }
  }
#endif
