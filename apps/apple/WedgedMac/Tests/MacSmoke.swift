#if DEBUG
  import WebKit
  import WedgedCoreBridge
  import WedgedMotion
  import WedgedLocalServer

  // Run the Debug executable with --wedged-smoke. Uses only loopback HTTP and in-process events.
  @MainActor enum MacSmoke {
    static func run(_ browser: Browser) async {
      func check(_ ok: Bool, _ label: String) {
        print(ok ? "PASS" : "FAIL", label)
        fflush(nil)
        if !ok { Darwin._exit(1) }
      }
      func wait(_ condition: () -> Bool) async {
        for _ in 0..<100 {
          if condition() { return }
          try? await Task.sleep(for: .milliseconds(30))
        }
      }
      let c = browser.c
      await wait { c.model != nil && !c.regions.isEmpty }
      guard let window = browser.window, let original = browser.pool.current else {
        check(false, "startup")
        return
      }
      let recording = WindowRecording()
      await recording.start(window: window)
      check(window.isVisible && window.styleMask.contains(.titled) == false, "frameless launch")
      check(
        c.draggable(.init(x: 22, y: 280)) && !c.draggable(.init(x: 22, y: 60)),
        "blank drag and address exclusion")
      check(c.regions.keys.contains(where: { $0.hasPrefix("row") }), "measured rows")
      let web = original.web
      web.loadHTMLString(
        "<title>Probe</title><body style='height:9000px;background:#daefea'><p style='margin-top:3500px'>Deep viewport</p></body>",
        baseURL: nil)
      await wait { web.title == "Probe" && !web.isLoading }
      _ = try? await web.evaluateJavaScript("scrollTo(0,3400)")
      browser.handle(.focus)
      for width in [460, 860, 500, 940, 480] {
        window.setContentSize(.init(width: width, height: 630))
        try? await Task.sleep(for: .milliseconds(65))
        check(
          browser.pool.current?.web === web && web.window === window && c.focused,
          "focused resize \(width)")
      }
      browser.handle(.dismiss)
      let y = try? await web.evaluateJavaScript("scrollY") as? Int
      check(y == 3400, "live viewport deep scroll")
      check(
        c.pill(at: .init(x: c.bar.midX, y: c.bar.midY)) && !c.pill(at: .zero), "physical capsule")
      let first = original.key.tab
      browser.send(
        .openTab(url: "wedged:start", spaceId: nil, parentTabId: nil, activate: true, pinned: false)
      )
      await wait { c.model?.tabs.count == 2 }
      let second = browser.pool.current?.key.tab
      check(second != first, "open tab")
      browser.send(.activateTab(first))
      await wait { browser.pool.current === original }
      check(browser.pool.current?.web === web, "tab reuse")
      browser.toggleSidebar()
      browser.toggleSidebar()
      for scope in [PagingScope.spaces, .tabs] {
        var pager = Pager(scope: scope, ids: ["0", "1", "2", "3"], selected: "0")!
        let geometry = PageGeometry(viewportWidth: 480, gap: 12)
        for step in 0..<3 {
          let start = Double(step) * 0.125
          pager.begin(.precisionTrackpad)
          let before = pager.progress
          pager.drag(.precisionTrackpad, stageDeltaX: -123, geometry: geometry)
          check(
            abs(pager.progress - before + (step > 0 ? 1 : 0) - 0.25) < 1e-8,
            "continuous \(scope) \(step)")
          pager.end(.precisionTrackpad, stageVelocityX: -2000, geometry: geometry, at: start)
          _ = pager.frame(at: start + 0.1)
        }
        check(pager.frame(at: 1)?.id == "3", "single final selection")
        pager.begin(.mouseDrag)
        pager.drag(.mouseDrag, stageDeltaX: 140, geometry: geometry)
        pager.end(.mouseDrag, stageVelocityX: 2200, geometry: geometry, at: 2)
        _ = pager.frame(at: 2.1)
        let before = pager.progress
        pager.begin(.mouseDrag)
        pager.drag(.mouseDrag, stageDeltaX: -0.25, geometry: geometry)
        check(abs(pager.progress - before - 0.25 / geometry.stride) < 1e-8, "100ms reversal")
      }
      // Exercise the AppKit event path as well as the deterministic solver above.
      func mouse(_ type: NSEvent.EventType, at point: CGPoint) {
        let p = browser.stage.convert(point, to: nil)
        guard
          let event = NSEvent.mouseEvent(
            with: type, location: p, modifierFlags: [],
            timestamp: CACurrentMediaTime(), windowNumber: window.windowNumber, context: nil,
            eventNumber: 0, clickCount: 1, pressure: 1)
        else { return }
        _ = browser.input.receive(event)
      }
      func flick(_ point: CGPoint, distance: Double) async {
        mouse(.leftMouseDown, at: point)
        for index in 1...4 {
          try? await Task.sleep(for: .milliseconds(9))
          mouse(
            .leftMouseDragged, at: CGPoint(x: point.x + Double(index) * distance / 4, y: point.y))
        }
        mouse(.leftMouseUp, at: point)
      }
      let middle = CGPoint(x: c.bar.midX, y: c.bar.midY)
      await flick(middle, distance: -160)
      check(c.pager?.flightTarget == 1, "AppKit tab flight")
      await wait { c.pager == nil && c.model?.activeTabId == second }
      check(c.model?.activeTabId == second, "AppKit tab commit")
      await flick(middle, distance: 160)
      await wait { c.pager == nil && c.model?.activeTabId == first }
      let restoredY = try? await web.evaluateJavaScript("scrollY") as? Int
      check(
        browser.pool.current === original && restoredY == 3400, "AppKit swipe back to deep viewport"
      )
      for count in 3...4 {
        browser.send(
          .openTab(
            url: "wedged:start", spaceId: nil, parentTabId: nil, activate: true, pinned: false))
        await wait { c.model?.tabs.count == count }
      }
      let fourth = c.model?.activeTabId
      browser.send(.activateTab(first))
      await wait { c.model?.activeTabId == first }
      func repeatFlicks(_ point: CGPoint) async {
        let began = ContinuousClock.now
        for step in 0...2 {
          try? await Task.sleep(
            until: began.advanced(by: .milliseconds(step * 125)), clock: .continuous)
          print("REGRAB", step, began.duration(to: .now))
          await flick(point, distance: -180)
        }
      }
      await repeatFlicks(middle)
      await wait { c.pager == nil && c.model?.activeTabId == fourth }
      check(c.model?.activeTabId == fourth, "three consecutive tab flicks")
      await flick(middle, distance: 150)
      try? await Task.sleep(for: .milliseconds(95))
      await flick(middle, distance: -160)
      await wait { c.pager == nil }
      check(c.model?.activeTabId == fourth, "reverse tab flight")
      browser.send(.activateTab(first))
      await wait { c.model?.activeTabId == first }
      let space = c.model?.activeSpaceId
      browser.newSpace()
      await wait { c.model?.spaces.count == 2 }
      browser.input.setDrawer(true)
      await wait { c.drawer.open && !c.drawer.flying && c.regions["strip"] != nil }
      guard let strip = c.regions["strip"] else {
        check(false, "drawer strip")
        return
      }
      await flick(CGPoint(x: strip.midX, y: strip.midY), distance: 170)
      await wait { c.pager == nil && c.model?.activeSpaceId == space }
      check(c.model?.activeSpaceId == space, "AppKit Space commit")
      for count in 3...4 {
        browser.newSpace()
        await wait { c.model?.spaces.count == count }
      }
      let fourthSpace = c.model?.activeSpaceId
      browser.send(.switchSpace(space!))
      await wait { c.model?.activeSpaceId == space }
      let point = CGPoint(x: strip.midX, y: strip.midY)
      await repeatFlicks(point)
      await wait { c.pager == nil && c.model?.activeSpaceId == fourthSpace }
      check(c.model?.activeSpaceId == fourthSpace, "three consecutive Space flicks")
      await flick(point, distance: 150)
      try? await Task.sleep(for: .milliseconds(95))
      await flick(point, distance: -160)
      await wait { c.pager == nil }
      check(c.model?.activeSpaceId == fourthSpace, "reverse Space flight")
      browser.send(.switchSpace(space!))
      await wait { c.model?.activeSpaceId == space }
      browser.dismissDrawer()
      await wait { !c.drawer.flying }
      await recording.stop()
      check(URL.web("") == nil && URL.web("about:blank") == nil, "transient URL rejection")
      do {
        let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: root) }
        try "<title>Local</title><script type=module src='probe.mjs'></script>".write(
          to: root.appending(path: "index.html"), atomically: true, encoding: .utf8)
        try "if(isSecureContext)document.title='Secure Module'".write(
          to: root.appending(path: "probe.mjs"), atomically: true, encoding: .utf8)
        let project = ProjectServer(projectID: "test", folder: root)
        let base = try await project.start()
        web.load(URLRequest(url: base))
        await wait { web.title == "Secure Module" }
        check(web.title == "Secure Module", "loopback secure context + ES module")
        check(web.interactionState is Data, "WebKit interaction state representation")
        let tools = InspectorSession()
        try tools.attach(web)
        await wait { !tools.document.isEmpty }
        check(tools.document.contains("Secure Module"), "Chobitsu DOM")
        tools.evaluate("6 * 7")
        await wait { tools.log.contains("42") }
        check(tools.log.contains("42"), "Chobitsu console")
        tools.close()
        try await browser.pool.blocker.replace(
          revision: "smoke",
          batches: [
            #"[{"trigger":{"url-filter":"probe[.]mjs"},"action":{"type":"block"}}]"#
          ])
        web.reload()
        await wait { web.title == "Local" && !web.isLoading }
        check(web.title == "Local", "WebKit blocking")
        browser.pool.blocker.setAllowlisted(true, host: "127.0.0.1")
        await wait { web.title == "Secure Module" }
        check(web.title == "Secure Module", "allowlist")
        guard let second else { return }
        browser.send(.activateTab(second))
        await wait { browser.pool.current?.key.tab == second }
        guard let background = browser.pool.current else { return }
        background.web.loadHTMLString(
          "<title>History</title><p>Memory</p>", baseURL: URL(string: "https://probe.invalid/"))
        await wait { background.web.title == "History" && !background.web.isLoading }
        let incomplete = try await background.checkpoint()
        check(incomplete == nil, "reject missing history")
        // A real HTTP response (the listener rejects this host with 403) supplies a history entry.
        // No project token or granted path enters the navigation model.
        let destination = URL(string: "http://localhost:\(base.port!)/")!
        background.web.load(URLRequest(url: destination))
        await wait {
          background.web.backForwardList.currentItem?.url == destination
            && !background.web.isLoading
        }
        check(background.web.backForwardList.currentItem?.url == destination, "complete history")
        browser.send(.activateTab(first))
        await wait { browser.pool.current === original }
        browser.pool.apply(.suspended, to: background)
        await wait { background.tier == .suspended }
        check(background.tier == .suspended, "suspend background")
        browser.pool.apply(.disposed, to: background)
        await wait { background.superview == nil }
        check(background.superview == nil, "checkpoint and dispose background")
        browser.send(.activateTab(second))
        await wait { browser.pool.current?.web.url == destination }
        check(
          browser.pool.current !== background && browser.pool.current?.web.url == destination,
          "hydrate from checkpoint")
        #if DIRECT_DIST
          try await verifyDirect(browser, root: root, check: check)
        #endif
        await project.stop()
      } catch { check(false, String(describing: error)) }
      print("CLOSING", Date.now.timeIntervalSince1970)
      fflush(nil)
      window.close()
    }
  }
#endif
