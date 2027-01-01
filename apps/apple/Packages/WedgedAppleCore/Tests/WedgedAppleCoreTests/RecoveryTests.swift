import Testing
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor @Test func navigationPolicyDoesNotWaitForGestureSettlement() async throws {
    let store = BrowserStore { MemoryEngineClient() }
    let owner = NSObject()
    store.motion.setTracking(true, owner: owner)
    var expired = false
    let release = Task {
        do { try await Task.sleep(for: .seconds(1)) } catch { return }
        expired = true
        store.motion.setTracking(false, owner: owner)
    }
    defer {
        release.cancel()
        store.motion.setTracking(false, owner: owner)
    }
    let result = try await store.cosmeticFilters(pageURL: "https://example.org")
    #expect(result.hideSelectors.isEmpty)
    #expect(!expired)
}

@MainActor @Test func retryOnlyTransientTransportFailures() throws {
    let closed = NSError(domain: NSOSStatusErrorDomain, code: -9816)
    let tls = NSError(domain: NSURLErrorDomain, code: NSURLErrorSecureConnectionFailed,
                      userInfo: [NSUnderlyingErrorKey: closed])
    #expect(NavigationRecovery.transient(tls))
    #expect(!NavigationRecovery.transient(URLError(.serverCertificateUntrusted) as NSError))
    #expect(!NavigationRecovery.transient(URLError(.secureConnectionFailed) as NSError))
    let web = WKWebView()
    let recovery = NavigationRecovery(web)
    var failure: NSError?
    recovery.present = { failure = $0 }
    var request = URLRequest(url: try #require(URL(string: "https://example.org")))
    recovery.allow(request)
    recovery.fail(URLError(.serverCertificateUntrusted))
    #expect(failure?.code == NSURLErrorServerCertificateUntrusted)
    #expect(recovery.canRetry)
    request.httpMethod = "POST"
    recovery.allow(request)
    recovery.fail(tls)
    #expect(failure?.code == NSURLErrorSecureConnectionFailed)
    #expect(!recovery.canRetry)
    #expect(!web.isLoading)
}

@MainActor @Test func wideMenuTargetsSidebarEvenWhenLifted() async throws {
    let store = BrowserStore(configuration: .init(dbPath: ":memory:"))
    for (tag, name) in [("zh-Hans", "个人"), ("en", "Personal")] {
        try await store.localize(tag)
        #expect(chromeText("space.personal") == name)
        #expect(!store.settings.contains { $0.key == "ux.androidSkin" })
        #expect(store.settings.contains { $0.choiceLabels?.isEmpty == false })
        for (wide, sidebar, id) in [(true, false, "more.openSidebar"), (true, true, "more.closeSidebar"),
                                    (false, false, "more.closeTabList")] {
            let menus = try await store.menus(.init(model: store.model, wide: wide, sidebar: sidebar,
                                                    lifted: !sidebar, collapsible: true, isPrivate: false))
            #expect(menus.moreMenu.first?.children == menus.pageMenu)
            #expect(menus.moreMenu.contains { $0.id == id && $0.label == chromeText(id) })
        }
    }
    _ = await store.closeWithTimeoutMs()
}

@Test(arguments: [true, false], [true, false])
func liftedDetents(top: Bool, wide: Bool) {
    for height: CGFloat in [390, 844, 1024] {
        let bounds = CGRect(x: 0, y: 0, width: wide ? 844 : 390, height: height)
        let safe = bounds.insetBy(dx: 0, dy: 10)
        func layout(_ expansion: CGFloat) -> PanelLayout {
            PanelLayout(bounds: bounds, safe: safe, wide: wide, desktop: false, width: 360, open: 1,
                        morph: 0, top: top, integrated: false, activeRow: nil, focus: false, keyboard: nil,
                        shrink: 0, canForward: false, island: false, suggestionCount: 0, pose: 0,
                        pins: 4, expansion: expansion)
        }
        let low = layout(0)
        let available = bounds.maxY - safe.minY - 16
        #expect(low.list.height >= 48 + 3 * 48 + 40)
        #expect(abs(low.panel.height - min(available, max(392, height * 0.4))) < 0.001)
        guard low.extraTravel > 0 else { continue }
        var motion = DrawerMotion()
        motion.setOpen(true, at: 0)
        motion.frame(at: 1)
        motion.begin()
        motion.drag(stageDeltaY: -low.extraTravel * 0.7, travel: low.travel, extraTravel: low.extraTravel)
        motion.end(stageVelocityY: 0, travel: low.travel, at: 1)
        motion.frame(at: 2)
        let high = layout(motion.expansion * low.travel)
        #expect(high.panel.height >= safe.height - 16)
        #expect(high.travel == low.travel)
        motion.begin()
        motion.drag(stageDeltaY: low.extraTravel, travel: low.travel, extraTravel: low.extraTravel)
        motion.end(stageVelocityY: 0, travel: low.travel, at: 2)
        motion.frame(at: 3)
        #expect(motion.open && motion.expansion == 0 && motion.progress == 1)
    }
}

@MainActor @Test func compactAddressTracksTextAndPreservesHitArea() {
    let state = PanelState()
    state.bounds = CGRect(x: 0, y: 0, width: 390, height: 844)
    state.safe = state.bounds
    state.text = "a.co"
    let full = state.layout.bar
    state.shrink = 0.5
    let middle = state.layout.bar
    state.shrink = 1
    let mini = state.layout
    #expect(mini.bar.width < 70)
    #expect(mini.bar.midX == full.midX)
    #expect(middle.width == (full.width + mini.bar.width) / 2)
    #expect(mini.hit.contains(full))
    state.text = "somewhere.example.org"
    #expect(state.layout.bar.width > mini.bar.width)
    state.text = String(repeating: "w", count: 80)
    #expect(state.layout.bar.width == full.width)
}
