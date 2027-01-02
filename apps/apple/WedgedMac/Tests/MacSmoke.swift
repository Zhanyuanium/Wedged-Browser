#if DEBUG
  import WebKit
  import WedgedCoreBridge
  import WedgedDesignSystem
  import WedgedMotion
  import WedgedLocalServer

  // Run the WedgedMacSmoke Debug executable with --wedged-smoke. Uses only loopback HTTP and in-process events.
  @MainActor enum MacSmoke {
    // Run seed and verify in separate processes with the same disposable WEDGED_DB_PATH.
    static func persistence(_ browser: Browser, seed: Bool) async {
      do {
        guard let path = ProcessInfo.processInfo.environment["WEDGED_DB_PATH"], !path.isEmpty
        else { throw CocoaError(.fileNoSuchFile) }
        for _ in 0..<200 where browser.c.model == nil {
          try await Task.sleep(for: .milliseconds(25))
        }
        guard let window = browser.window, browser.pool.blocker.revision != nil else {
          throw CocoaError(.coderInvalidValue)
        }
        if seed {
          let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
          try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
          defer { try? FileManager.default.removeItem(at: root) }
          try "<title>Blocked</title><script src='probe.js'></script>".write(
            to: root.appending(path: "index.html"), atomically: true, encoding: .utf8)
          try "document.title='Allowed'".write(
            to: root.appending(path: "probe.js"), atomically: true, encoding: .utf8)
          let server = ProjectServer(projectID: "smoke", folder: root)
          let base = try await server.start()
          guard let web = browser.pool.current?.web else { throw URLError(.badURL) }
          try await browser.store.importCustomFilterList(name: "Probe", rawRules: "/probe.js$script")
          try await browser.pool.reloadRules()
          web.load(URLRequest(url: base))
          for _ in 0..<200 {
            if web.title == "Blocked" && !web.isLoading { break }
            try await Task.sleep(for: .milliseconds(25))
          }
          guard web.title == "Blocked", !web.isLoading else { throw URLError(.cannotLoadFromNetwork) }
          try await browser.store.send(.toggleSiteAllowlist(host: "127.0.0.1"))
          try await browser.pool.reloadRules()
          for _ in 0..<200 where web.title != "Allowed" {
            try await Task.sleep(for: .milliseconds(25))
          }
          guard web.title == "Allowed" else { throw URLError(.cannotLoadFromNetwork) }
          print("PASS Rust filter import, WebKit blocking and allowlist")
          try await browser.store.send(.createSpace(name: "Persistence", iconGlyph: "circle", accentHex: "#458582"))
          try await browser.store.send(.openTab(
            url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false))
          browser.refresh()
          // A local listener rejects the localhost Host header with a real HTTP page.
          // Neither the project capability nor a remote service is needed for this navigation.
          let url = URL(string: "http://localhost:\(base.port!)/persistence")!
          guard let surface = browser.pool.current else { throw URLError(.badURL) }
          surface.web.load(URLRequest(url: url))
          for _ in 0..<200 {
            if browser.c.model?.selected?.url == url.absoluteString, !surface.web.isLoading,
              try await browser.store.checkpoint(for: surface.token, url: url.absoluteString) != nil { break }
            try await Task.sleep(for: .milliseconds(25))
          }
          let manifest = try await browser.manifest()
          guard manifest.startUrl == url.absoluteString else { throw URLError(.badURL) }
          #if DIRECT_DIST
            let app = try await browser.register(manifest)
            let output = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: output) }
            try await verifyLauncher(browser, app: app, root: output)
          #endif
          await server.stop()
        } else {
          // Require WebKit to recover the actual list before the network fallback can run.
          for _ in 0..<60 {
            if browser.pool.current?.web.backForwardList.currentItem?.url.absoluteString
              == browser.c.model?.selected?.url { break }
            try await Task.sleep(for: .milliseconds(20))
          }
        }
        guard let model = browser.c.model, let tab = model.selected,
          model.selectedSpace?.name == "Persistence", URL.web(tab.url)?.path == "/persistence",
          let surface = browser.pool.current, surface.key.tab == tab.id,
          surface.web.backForwardList.currentItem?.url.absoluteString == tab.url,
          let history = try await browser.store.history(for: surface.token),
          history.entries[Int(history.currentIndex)].url == tab.url,
          let saved = try await browser.store.checkpoint(for: surface.token, url: tab.url),
          NSImage(data: saved.snapshot)?.isValid == true
        else { throw CocoaError(.coderInvalidValue) }
        print("RESTORE", model.activeSpaceId, tab.id, tab.url)
        print("CLOSING", Date.now.timeIntervalSince1970)
        fflush(nil)
        window.close()
      } catch {
        print("FAIL persistence", error, browser.c.banner ?? "", browser.c.model?.selected?.url ?? "")
        fflush(nil)
        Darwin._exit(1)
      }
    }

    private static func check(_ ok: Bool, _ label: String) {
      print(ok ? "PASS" : "FAIL", label)
      fflush(nil)
      if !ok { Darwin._exit(1) }
    }
    private static func wait(_ condition: () -> Bool) async {
      for _ in 0..<100 {
        if condition() { return }
        try? await Task.sleep(for: .milliseconds(30))
      }
    }

    private static func verifyIsland(_ browser: Browser) async {
      guard let window = browser.window else { check(false, "island window"); return }
      let c = browser.c
      guard let container = browser.titlebarContainer, browser.nativeButtons.count == 3 else {
        check(false, "island traffic lights")
        return
      }
      func move(_ x: CGFloat, _ y: CGFloat) {
        let event = NSEvent.mouseEvent(
          with: .mouseMoved, location: browser.stage.convert(CGPoint(x: x, y: y), to: nil),
          modifierFlags: [], timestamp: CACurrentMediaTime(), windowNumber: window.windowNumber,
          context: nil, eventNumber: 0, clickCount: 0, pressure: 0)!
        window.sendEvent(event)
      }
      let name = browser.standalone ? "PWA" : "browser"
      check(!c.islandVisible && container.isHidden, "\(name) hidden at rest")
      let revealX: CGFloat = browser.standalone ? 260 : 50
      move(revealX, 25)
      move(revealX, 42)
      try? await Task.sleep(for: .milliseconds(550))
      let frame = c.ui.layout.windowIsland
      let lightsRect = browser.nativeLightsFrame
      check(c.islandSettled && !container.isHidden && container.alphaValue == 1
        && frame.contains(lightsRect)
        && c.draggable(CGPoint(x: frame.midX, y: frame.midY)), "\(name) hover through reveal")
      if browser.standalone {
        let groups = browser.stage.subviews.compactMap { $0 as? NSStackView }
        guard let controls = groups.first else { check(false, "PWA controls"); return }
        controls.layoutSubtreeIfNeeded()
        let buttons = controls.arrangedSubviews.compactMap { $0 as? NSButton }
        check(!controls.isHidden && frame.contains(controls.frame)
          && (controls.arrangedSubviews.first as? NSTextField)?.stringValue == window.title
          && buttons.count == 2 && buttons.allSatisfy {
            !$0.isHidden && $0.image != nil && $0.bounds.width > 0 && frame.contains($0.convert($0.bounds, to: browser.stage))
          }, "PWA name, Back and Reload inside capsule")
      }
      // Verify .mouseCancelled releases island press cleanly without deadlocking hover.
      if let down = NSEvent.mouseEvent(
        with: .leftMouseDown, location: browser.stage.convert(CGPoint(x: frame.midX, y: frame.midY), to: nil),
        modifierFlags: [], timestamp: CACurrentMediaTime(), windowNumber: window.windowNumber,
        context: nil, eventNumber: 1, clickCount: 1, pressure: 1),
        let cancelled = NSEvent.mouseEvent(
          with: .mouseCancelled, location: down.locationInWindow,
          modifierFlags: [], timestamp: CACurrentMediaTime(), windowNumber: window.windowNumber,
          context: nil, eventNumber: 1, clickCount: 0, pressure: 0)
      {
        window.sendEvent(down)
        window.sendEvent(cancelled)
      }
      move(510, 300)
      await wait { !c.islandVisible }
      check(container.isHidden, "\(name) withdraws on leave after mouseCancelled")
      let edge = CGPoint(x: 45, y: 7)
      let input = browser.input
      let origin = window.frame.origin
      check(input.beginIsland(edge), "\(name) corner capture")
      input.dragIsland(CGPoint(x: 45, y: 19))
      input.endIsland(CGPoint(x: 45, y: 19))
      await wait { !c.islandVisible }
      check(container.isHidden && c.ui.reveal == 0, "\(name) short pull retracts")
      input.changeTouch(.stage, from: edge, to: CGPoint(x: 45, y: 37))
      check(c.ui.reveal == 0.5 && window.frame.origin == origin, "\(name) follows corner pull")
      input.changeTouch(.stage, from: edge, to: CGPoint(x: 45, y: 79))
      input.endTouch(.stage)
      check(c.islandSettled && abs(window.frame.minY - origin.y + 12) < 1, "\(name) same contact carries window")
      // Verify direct-touch screen-space window dragging on the settled island.
      let dragPoint = CGPoint(x: frame.midX + 18, y: frame.midY)
      let screenStart = window.convertPoint(toScreen: browser.stage.convert(dragPoint, to: nil))
      let token = NSObject()
      check(input.beginIsland(dragPoint, screenPoint: screenStart, touchID: token), "\(name) direct touch drag start")
      input.dragIsland(dragPoint, screenPoint: CGPoint(x: screenStart.x + 24, y: screenStart.y - 15))
      input.endIsland(dragPoint)
      check(abs(window.frame.minX - origin.x - 24) < 1 && abs(window.frame.minY - (origin.y - 12 - 15)) < 1,
            "\(name) screen-space direct touch moves window")
      window.setFrameOrigin(origin)
      await wait { !c.controls }
      await wait { !c.islandVisible }
      check(container.isHidden, "\(name) touch timeout")
    }

    private static func verifyTouch(_ browser: Browser, window: NSWindow, mouse: (NSEvent.EventType, CGPoint) -> Void) async {
      let c = browser.c
      // Exercise the shared drag path with stage coordinates. Hardware delivery
      // and arbitration with AppKit recognizers still need an on-device pass.
      func center(_ rect: CGRect) -> CGPoint { CGPoint(x: rect.midX, y: rect.midY) }
      let input = browser.input
      func sample(_ from: CGPoint, _ dx: Double, _ dy: Double, _ path: Input.TouchPath = .panel) {
        input.changeTouch(path, from: from, to: CGPoint(x: from.x + dx, y: from.y + dy))
      }
      guard let pan = browser.stage.gestureRecognizers.compactMap({ $0 as? NSPanGestureRecognizer })
        .first(where: { $0.delegate === input }) else {
        check(false, "missing touch pan")
        return
      }
      let scroll = NSScrollView()
      check(pan.buttonMask == 0 && pan.allowedTouchTypes == [.direct] && pan.maximumNumberOfTouches == 1,
            "pan only accepts single direct touches")
      check(pan.delegate?.gestureRecognizer?(pan, shouldRecognizeSimultaneouslyWith: scroll.scrollGestureForRelationships) == true,
            "native scroll can recognize alongside touch pan")
      let capsule = center(c.bar)
      sample(capsule, 0, 0)
      sample(capsule, -7, 7)
      check(c.ui.touch && c.pager == nil && !c.drawer.tracking, "touch waits for direction")
      sample(capsule, -20, 3)
      let offset = c.pager?.position
      sample(capsule, -40, 3, .stage)
      input.endTouch(.stage)
      sample(capsule, -20, 60)
      check(c.pager?.scope == .tabs && c.pager?.input == .touch && c.pager?.position == offset,
            "single owner and stable horizontal lock")
      input.endTouch(.panel)
      check(c.ui.suppressAddressTap, "horizontal address drag suppresses the release click")
      await wait { c.pager == nil && !browser.pool.tracking }
      mouse(.mouseMoved, capsule)
      check(!c.ui.touch, "pointer restores hover-only close buttons")
      sample(capsule, 1, -c.travel * 0.7)
      check(c.ui.touch && c.drawer.tracking && c.drawer.progress > 0.6, "touch lifts bottom address")
      input.endTouch(.panel, at: CGPoint(x: capsule.x, y: capsule.y - c.travel * 0.8))
      await wait { !c.drawer.flying && !browser.pool.tracking }
      sample(center(c.bar), -24, 2)
      check(c.pager?.scope == .spaces, "lifted address targets spaces")
      input.endTouch(.panel)
      await wait { c.pager == nil && !browser.pool.tracking }
      sample(center(c.bar), 1, c.travel * 0.7)
      input.endTouch(.panel)
      await wait { !c.drawer.flying && !browser.pool.tracking }
      check(!c.drawer.open, "touch closes lifted panel")
      browser.send(.updateSetting(key: "address_bar.position", value: "top"))
      await wait { c.ui.top }
      sample(center(c.bar), 0, c.travel * 0.7)
      input.endTouch(.panel)
      await wait { !c.drawer.flying && !browser.pool.tracking }
      check(c.drawer.open, "touch lifts top address")
      sample(center(c.ui.layout.handle), 0, -c.travel * 0.7)
      input.endTouch(.panel)
      await wait { !c.drawer.flying && !browser.pool.tracking }
      check(!c.drawer.open, "touch closes via top panel handle")
      browser.send(.updateSetting(key: "address_bar.position", value: "bottom"))
      await wait { !c.ui.top }
      window.setContentSize(.init(width: 1100, height: 740))
      c.collapsed = true
      browser.layout()
      await wait { !c.ui.moving }
      sample(center(c.divider), 265, 0, .stage)
      input.endTouch(.stage)
      await wait { !c.ui.moving }
      check(c.sidebar, "touch reopens edge grip")
      let divider = center(c.divider)
      mouse(.leftMouseDown, divider)
      for x in [200.0, 50, 126, 264, divider.x] {
        mouse(.leftMouseDragged, CGPoint(x: x, y: divider.y))
        check(abs(c.divider.midX - x) < 0.5, "mouse grip follows reversal at \(x)")
      }
      mouse(.leftMouseUp, divider)
      await wait { !c.ui.moving }
      sample(center(c.bar), 0, 40)
      check(!c.drawer.tracking && c.pager == nil, "docked address ignores vertical drag")
      input.endTouch(.panel)
      let list = center(c.ui.layout.list)
      sample(list, 1, 20)
      sample(list, -90, 21)
      check(c.pager == nil && !c.drawer.tracking, "vertical list remains native after drift")
      input.endTouch(.panel)
      for origin in [list, CGPoint(x: c.panel.minX + 4, y: list.y), center(c.ui.layout.strip)] {
        sample(origin, -12, 0, .stage)
        check(c.pager?.scope == .spaces && c.pager?.input == .touch, "list, blank sidebar and strip")
        input.endTouch(.stage)
        await wait { c.pager == nil && !browser.pool.tracking }
      }
      let initialWidth = c.sidebarWidth
      sample(CGPoint(x: c.divider.maxX + 4, y: c.divider.midY), 90, 2)
      check(c.sidebarWidth == initialWidth + 90, "touch preserves grip offset")
      input.endTouch(.panel)
      await wait { !c.ui.moving }
      check(c.ui.layout.vertical, "touch widens sidebar into rail")
      sample(center(c.ui.layout.strip), 0, -12)
      check(c.pager?.scope == .spaces && (c.pager?.progress ?? 0) > 0, "vertical space strip")
      input.endTouch(.panel)
      await wait { c.pager == nil && !browser.pool.tracking }
      let grip = center(c.divider)
      sample(grip, 85 - grip.x, 1)
      check(abs(c.divider.midX - 85) < 1, "continuous partial collapse")
      for x in [110.0, 122, 254, 85] {
        sample(grip, x - grip.x, 1)
        check(abs(c.divider.midX - x) < 1, "reversal follows the same contact")
      }
      input.endTouch(.panel)
      await wait { !c.ui.moving }
      check(!c.sidebar && !browser.pool.tracking, "touch collapses sidebar and releases tracking")
      sample(center(c.bar), -40, 0)
      input.interrupt()
      check(!browser.pool.tracking && c.pager == nil, "sleep releases an interrupted drag")
    }

    static func liveIcons(_ browser: Browser) async {
      await wait { browser.pool.current != nil }
      let store = browser.store
      guard let web = browser.pool.current?.web,
        let path = ProcessInfo.processInfo.environment["WEDGED_DB_PATH"], path.hasPrefix("/tmp/")
      else { check(false, "use a disposable profile"); return }
      print("LOCALE", ChromeLanguage.shared.locale, chromeText("tab.new"), store.settings.map(\.title))
      do {
        for host in ["github.com", "xuzhunzhi.github.io"] {
          let url = URL(string: "https://\(host)/")!
          web.load(URLRequest(url: url))
          for _ in 0..<300 {
            if web.url?.host == host && !web.isLoading && store.icons.artwork(for: url)?.image != nil { break }
            try await Task.sleep(for: .milliseconds(100))
          }
          guard let image = store.icons.artwork(for: url)?.image else { check(false, host); return }
          let candidate = try await browser.manifest()
          let app = try await browser.register(candidate)
          let png = URL(filePath: app.iconPath).deletingPathExtension().appendingPathExtension("macos.png")
          let size = NSImage(contentsOf: png)?.representations.first?.pixelsWide
          print("FAVICON", host, image.width, candidate.iconUrls?.count ?? 0, "PWA", size ?? 0)
          check(size == 1024 && NSImage(contentsOfFile: app.iconPath) != nil, "ICNS + PNG for \(host)")
          _ = try await web.evaluateJavaScript("""
            (()=>{const canvas=document.createElement('canvas');canvas.width=123;canvas.height=123;
            canvas.getContext('2d').fillRect(0,0,123,123);
            const icon=document.createElement('link');icon.rel='apple-touch-icon';icon.sizes='1024x1024';
            icon.href=canvas.toDataURL();document.head.prepend(icon)})()
            """)
          for _ in 0..<150 where store.icons.artwork(for: url)?.image?.width != 123 {
            try await Task.sleep(for: .milliseconds(100))
          }
          check(store.icons.artwork(for: url)?.image?.width == 123, "changed icon for \(host)")
        }
      } catch { check(false, String(describing: error)) }
      browser.window?.close()
    }

    static func run(_ browser: Browser) async {
      let c = browser.c
      await wait { c.model != nil && c.ui.open == 1 }
      guard let window = browser.window, let original = browser.pool.current else {
        check(false, "startup")
        return
      }
      let recording = WindowRecording()
      await recording.start(window: window)
      check(window.isVisible && window.styleMask.contains([.titled, .fullSizeContentView]), "native full-size window")
      check(
        !c.draggable(.init(x: 22, y: 280)) && !c.draggable(.init(x:c.bar.midX, y:c.bar.midY)),
        "blank drag and address exclusion")
      let nativeButtons = browser.nativeButtons
      guard let container = browser.titlebarContainer, nativeButtons.count == 3 else {
        check(false, "missing native window controls")
        return
      }
      let lights = browser.nativeLightsFrame
      let hasDirectStoplightRecognizer = browser.titlebarView?.gestureRecognizers.contains {
        $0.isEnabled && $0.allowedTouchTypes.contains(.direct)
      } == true
      check(nativeButtons.count == 3 && !container.isHidden && hasDirectStoplightRecognizer,
            "native titlebar window controls with macOS 27 direct-touch zoom recognizer")
      let origin = window.frame.origin
      for control in nativeButtons {
        let start = control.convert(CGPoint(x: control.bounds.midX, y: control.bounds.midY), to: browser.stage)
        check(browser.hitsNativeStoplight(at: start)
          && !browser.input.beginIsland(start, touchID: NSObject()),
          "direct touch on native stoplight passes through to AppKit")
        check(browser.input.beginIsland(start), "capture native button for pointer drag")
        browser.input.dragIsland(CGPoint(x: start.x + 20, y: start.y + 12))
        browser.input.endIsland(start)
        check(window.isVisible && !window.isMiniaturized && abs(window.frame.minX - origin.x - 20) < 1,
              "dragging a native button moves the window without clicking")
        window.setFrameOrigin(origin)
      }
      let activeID = original.key.tab
      browser.send(.togglePinTab(activeID))
      await wait { c.model?.selected?.isPinned == true }
      for wide in [false, true] {
        window.setContentSize(.init(width:wide ? 1100 : 460, height:740))
        if !wide {
          browser.input.setDrawer(true)
          await wait { c.drawer.open && !c.drawer.flying }
        }
        for top in [true, false] {
          browser.send(.updateSetting(key:"address_bar.position", value:top ? "top" : "bottom"))
          await wait { c.ui.top == top }
          for merged in [true, false] {
            browser.send(.updateSetting(key:"address_bar.style", value:merged ? "integrated" : "independent"))
            await wait { c.ui.layout.merged == merged && (!merged || c.ui.activeRow != nil) }
            try? await Task.sleep(for:.milliseconds(150))
            check(c.ui.layout.merged == merged && c.ui.top == top && c.panel.contains(c.bar)
                  && (!wide || !browser.nativeLightsFrame.intersects(c.bar)) && (!merged || c.ui.activeRow != nil),
                  "pinned address wide=\(wide) top=\(top) merged=\(merged)")
          }
        }
        if !wide {
          browser.dismissDrawer()
          await wait { !c.drawer.flying }
        }
      }
      browser.send(.togglePinTab(activeID))
      await wait { c.model?.selected?.isPinned == false }
      browser.toggleSidebar()
      check(container.isHidden, "hidden island")
      await wait { !c.ui.moving }
      await verifyIsland(browser)
      if let app = WedgedMacApp.shared {
        let pwa = app.open(standalone: true)
        pwa.window?.title = "Test App"
        await wait { pwa.pool.current?.web.isLoading == false && !pwa.c.ui.moving }
        await verifyIsland(pwa)
        pwa.window?.close()
        window.makeKeyAndOrderFront(nil)
      }
      let wideRest = c.ui.layout
      check(wideRest.more.maxX - wideRest.back.minX <= 420, "bounded closed group")
      browser.input.setDrawer(true)
      await wait { !c.drawer.flying && c.drawer.open }
      check(c.ui.lifted && c.ui.layout.list.width <= 420 && c.ui.layout.back == wideRest.back,
            "lift while wide without moving Back")
      browser.toggleSidebar()
      await wait { !c.ui.moving }
      func lightPixels() -> [NSRect] {
        nativeButtons.map { window.convertToBacking($0.convert($0.bounds, to: nil)) }
      }
      let baseline = lightPixels()
      for width in [368.0, 318, 362, 284] {
        c.sidebarWidth = width
        browser.layout()
        var stable = true
        var intermediate = false
        for _ in 0..<200 where c.ui.toolbar.flying {
          try? await Task.sleep(for: .milliseconds(8))
          stable = stable && lightPixels() == baseline && !container.isHidden
          intermediate = intermediate || (0 < c.ui.layout.turn && c.ui.layout.turn < 1)
        }
        check(intermediate && stable && browser.nativeLightsFrame == lights && !c.ui.moving && c.panel.minX == 8,
              "traffic light pixels throughout morph to \(width)")
        let rail = c.ui.layout.rail
        check(width >= 350 ? rail.width == 80 && abs(rail.midX - browser.nativeLightsFrame.midX) <= 1 : rail.width == 0,
              "rail geometry at \(width)")
      }
      // Verify vertical rail drag-area expansion on hover and touch.
      c.sidebarWidth = 380
      browser.layout()
      await wait { !c.ui.moving && c.ui.layout.vertical }
      let collapsedRailIsland = c.ui.layout.windowIsland
      let collapsedBackY = c.ui.layout.back.minY
      browser.input.hover(at: CGPoint(x: 48, y: 12))
      await wait { c.ui.reveal == 1 }
      check(c.controls && c.ui.layout.windowIsland.height == collapsedRailIsland.height + 14
        && c.ui.layout.back.minY == collapsedBackY + 14,
        "vertical rail expands drag handle area by 14pt")
      c.controls = false
      await wait { c.ui.reveal == 0 }
      c.sidebarWidth = 284
      browser.layout()
      await wait { !c.ui.moving }
      let web = original.web
      let backdrop = original.subviews.compactMap { $0 as? NSBackgroundExtensionView }.first
      check(backdrop?.isFlipped == true && backdrop?.contentView?.isFlipped == true,
            "sidebar backdrop follows the WebKit scroll axis")
      if CommandLine.arguments.contains("--wedged-record") {
        web.loadHTMLString("""
          <title>Motion</title>
          <style>body { margin:0; height:8000px;
            background:repeating-linear-gradient(#b32082,#1669ff 180px,#12ee90 360px,#b32082 540px) }</style>
          <div>Leading edge</div>
          """, baseURL: nil)
        await wait { web.title == "Motion" && !web.isLoading }
        _ = try? await web.evaluateJavaScript("""
          let frames = 0;
          function move() {
            scrollBy(0, 3);
            if (++frames < 180) requestAnimationFrame(move);
          }
          move();
          """)
        try? await Task.sleep(for: .seconds(3.5))
      }
      web.loadHTMLString(
        "<title>Probe</title><body style='height:9000px;background:#daefea'><p style='margin-top:3500px'>Deep viewport</p></body>",
        baseURL: nil)
      await wait { web.title == "Probe" && !web.isLoading }
      browser.toggleSidebar()
      await wait { !c.ui.moving }
      check(c.wide && !c.sidebar && c.bar.height == 44, "wide collapsed address")
      _ = try? await web.evaluateJavaScript("scrollTo(0,3400)")
      await wait { c.ui.layout.minimized > 0.99 }
      check(c.bar.height <= 25 && c.ui.layout.minimized > 0.99, "wide collapsed scroll shrink")
      _ = try? await web.evaluateJavaScript("scrollTo(0,0)")
      await wait { c.ui.layout.minimized == 0 }
      check(c.bar.height == 44, "wide collapsed scroll restoration")
      browser.toggleSidebar()
      await wait { !c.ui.moving }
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
        .openTab(url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false)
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
      // A scrolled page has a different capsule center than a fresh tab.
      var middle: CGPoint { CGPoint(x: c.bar.midX, y: c.bar.midY) }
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
            url: "about:blank", spaceId: nil, parentTabId: nil, activate: true, pinned: false))
        await wait { c.model?.tabs.count == count }
      }
      let fourth = c.model?.activeTabId
      browser.send(.activateTab(first))
      await wait { c.model?.activeTabId == first }
      func repeatFlicks(_ point: @autoclosure () -> CGPoint) async {
        let began = ContinuousClock.now
        for step in 0...2 {
          try? await Task.sleep(
            until: began.advanced(by: .milliseconds(step * 125)), clock: .continuous)
          print("REGRAB", step, began.duration(to: .now))
          await flick(point(), distance: -180)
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
      await wait { c.drawer.open && !c.drawer.flying && c.ui.showStrip }
      let strip = c.ui.layout.strip
      guard c.ui.showStrip else {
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
      let point = CGPoint(x: c.ui.layout.list.midX, y: c.ui.layout.list.midY)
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
      await verifyTouch(browser, window: window, mouse: mouse)
      await recording.stop()
      check(URL.web("") == nil && URL.web("about:blank") == nil, "transient URL rejection")
      do {
        let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: root) }
        let local = root.appending(component: "title.html")
        try "<title>QA TITLE 321</title><p>Document</p>".write(to: local, atomically: true, encoding: .utf8)
        WedgedMacApp.shared?.application(NSApp, open: [local])
        func documentWindow() -> Browser? {
          NSApp.windows.compactMap { ($0 as? BrowserWindow)?.browser }.first { $0 !== browser }
        }
        await wait { documentWindow() != nil }
        guard let opened = documentWindow() else { throw CocoaError(.fileReadUnknown) }
        check(opened.profile == .primary && opened.store === browser.store && !opened.standalone,
              "external file uses the ordinary browser profile")
        await wait { opened.pool.current?.web.title == "QA TITLE 321" && opened.pool.current?.web.isLoading == false }
        guard let document = opened.pool.current?.web,
              let title = try await document.evaluateJavaScript("document.title") as? String
        else { throw CocoaError(.fileReadUnknown) }
        await wait { opened.c.model?.selected?.displayTitle == title }
        check(title == "QA TITLE 321" && opened.c.model?.selected?.displayTitle == title &&
              opened.c.model?.selected?.shortAddress == local.lastPathComponent, "external HTML tab title")
        _ = try await document.evaluateJavaScript("document.title = 'New document title'")
        await wait { opened.c.model?.selected?.displayTitle == "New document title" }
        try await opened.store.send(.refresh)
        check(opened.store.model?.selected?.title == "New document title" &&
              opened.c.model?.selected?.displayTitle == "New document title", "file title KVO and Rust readback")
        opened.window?.close()
        window.makeKeyAndOrderFront(nil)
        try await browser.store.send(.activateTab(first))
        browser.refresh()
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
        let file = "Wedged-\(UUID()).bin"
        _ = try await web.evaluateJavaScript("""
          (() => {
            const link = document.createElement('a');
            link.href = URL.createObjectURL(new Blob([new Uint8Array([0,1,254,255])]));
            link.download = '\(file)';
            link.click();
          })()
          """)
        let saved = Downloads.directory.appending(component: file)
        defer { try? FileManager.default.removeItem(at: saved) }
        await wait {
          if case .saved(let url) = browser.store.downloads.entries.first?.status { return url == saved }
          return false
        }
        check((try? Data(contentsOf: saved)) == Data([0, 1, 254, 255]) && c.banner == nil, "binary download")
        let content = web.configuration.userContentController
        let ordinary = content.userScripts.map(\.source)
        check(!ordinary.contains { $0.contains("Runtime.enable") }, "no browsing instrumentation")
        let tools = InspectorSession()
        try tools.attach(web)
        await wait { !tools.document.isEmpty }
        check(tools.document.contains("Secure Module"), "Chobitsu DOM")
        tools.evaluate("6 * 7")
        await wait { tools.log.contains("42") }
        check(tools.log.contains("42"), "Chobitsu console")
        tools.detach()
        check(content.userScripts.map(\.source) == ordinary, "detach preserves page scripts")
        try await browser.store.importCustomFilterList(name: "Probe", rawRules: "/probe.mjs$script")
        try await browser.pool.reloadRules()
        web.reload()
        await wait { web.title == "Local" && !web.isLoading }
        check(web.title == "Local", "WebKit blocking")
        try await browser.store.send(.toggleSiteAllowlist(host: "127.0.0.1"))
        try await browser.pool.reloadRules()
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
        let oldToken = background.token
        background.webViewWebContentProcessDidTerminate(background.web)
        await wait { background.token != oldToken && !background.web.isLoading }
        check(background.token != oldToken && background.web.url == destination, "recover a terminated content page")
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
