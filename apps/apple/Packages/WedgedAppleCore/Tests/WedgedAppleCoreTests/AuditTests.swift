import Foundation
import Testing
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@Test func addressAndLoopbackIsolation() throws {
    let root = try #require(URL.web("http://127.0.0.1:43210/capability/"))
    let project = ProjectOrigin(root: root, id: "project")
    let dev = try #require(URL.web("http://127.0.0.1:3000/index.html"))
    #expect(project.logicalURL(dev) == dev)
    #expect(project.logicalURL(root.appending(path: "a b"))?.absoluteString == "wedged-project://project/a%20b")
    #expect(project.logicalURL(root.deletingLastPathComponent()) == nil)
    #expect(URL.address("  example.org ")?.scheme == "https")
    #expect(URL.address("two words", search: "https://example.org/?q={query}")?.query == "q=two%20words")
    for unsafe in [
        "file:///tmp/test", "javascript:alert(1)", "https://a:b@example.org",
        "http://X.LOCAL.WEDGED.INVALID./", "https://user@example.org",
    ] {
        #expect(URL.web(unsafe) == nil)
        #expect(URL.address(unsafe) == nil)
    }
    #expect(Profile.ephemeral(UUID()).database == nil)
}

@MainActor @Test func semanticCommandsAndPortableHistory() async throws {
    let store = BrowserStore(configuration: .init(dbPath: ":memory:"))
    let settings = try await store.getSettings()
    #expect(settings.contains { $0.key == "ux.searchEngine" })
    try await store.send(.updateSetting(key: "ux.sidebarCollapsible", value: "false"))
    try await store.getSettings()
    #expect(!store.sidebarCollapsible)
    let url = try #require(URL.web("http://127.0.0.1:3000/post"))
    try await store.send(
        .openTab(url: url.absoluteString, spaceId: nil, parentTabId: nil, activate: true, pinned: false))
    let tab = try #require(store.model?.selected)
    let token = store.beginNavigation(tabId: tab.id)
    try await store.updateTabNavigation(token, Navigation(url: url.absoluteString, title: "Post", isAudible: true))
    #expect(store.model?.selected?.isAudible == true)
    let history = NavigationHistorySnapshot(
        currentIndex: 1,
        entries: [
            .init(url: "https://example.org", title: "Previous"), .init(url: url.absoluteString, title: "Post"),
            .init(url: "https://example.org/next", title: "Next"),
        ], scrollX: 1, scrollY: 789)
    #expect(try await store.saveHistory(history, for: token))
    let restored = try await store.history(for: token)
    let stack = PageHistory()
    #expect(!stack.restore(restored, matching: url.deletingLastPathComponent()))
    #expect(stack.restore(restored, matching: url))
    let web = WKWebView()
    #expect(stack.canMove(-1, in: web) && stack.canMove(1, in: web))
    try await store.send(.createSpace(name: "Work", iconGlyph: "circle", accentHex: "#458582"))
    let items = try await store.getTabContextMenu(tabId: tab.id)
    #expect(items.first { $0.actionId == "tab.suspend" }?.isEnabled == false)
    let move = try #require(items.first { $0.actionId == "tab.move" }?.children.first)
    guard case .command(let command) = TabAction(move, tab: tab) else {
        Issue.record("No move command")
        return
    }
    try await store.send(command)
    #expect(store.model?.tabs.first?.spaceId != tab.spaceId)
    try await store.send(.deleteSpace(tab.spaceId))
    #expect(store.model?.spaces.count == 1)
    let json = try await store.getSyncStatusJson()
    let status = try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any]
    #expect(status?["deviceNodeId"] as? String == store.model?.deviceNodeId)
    #expect(await store.closeWithTimeoutMs())
}

@MainActor @Test func inspectorOnlyWhileAttached() throws {
    let web = WKWebView()
    let content = web.configuration.userContentController
    let signals = PageSignals()
    signals.install(content)
    let base = content.userScripts.map(\.source)
    #expect(!base.contains { $0.contains("chobitsu") || $0.contains("Runtime.enable") })
    let session = InspectorSession()
    for _ in 0..<2 {
        try session.attach(web)
        #expect(content.userScripts.count == base.count + 1)
        let script = try #require(content.userScripts.last)
        #expect(script.isForMainFrameOnly)
        #expect(script.source.components(separatedBy: "Wedged.resourceTiming").count == 2)
        #expect(!script.source.contains("Wedged.waterfall"))
        #expect(script.source.contains("observer.disconnect()"))
        session.detach()
        #expect(content.userScripts.map(\.source) == base)
    }
    signals.detach(content)
}

@MainActor @Test func overlappingGesturesHoldWorker() async throws {
    let store = BrowserStore { MemoryEngineClient() }
    let a = NSObject()
    let b = NSObject()
    store.motion.setTracking(true, owner: a)
    store.motion.setTracking(true, owner: b)
    let request = Task { try await store.send(.refresh) }
    store.motion.setTracking(false, owner: a)
    try await Task.sleep(for: .milliseconds(25))
    #expect(store.model == nil)
    store.motion.setTracking(false, owner: b)
    try await request.value
    #expect(store.model != nil)
}

@MainActor @Test func checkpointDeadlineDoesNotJoinStalledWebKit() async {
    let budget = ShutdownBudget()
    let start = ContinuousClock.now
    await budget.checkpoint { try? await Task.sleep(for: .seconds(3)) }
    #expect(start.duration(to: .now) < .milliseconds(300))
    #expect(budget.remainingForRust <= 320 && budget.remainingForRust > 0)
}

@Test func scaledPillUsesOneTransform() {
    let frame = CGRect(x: 24, y: 100, width: 300, height: 54)
    let capsule = CapsulePose(frame: frame, radius: 27, elevation: 0).scaled(by: 0.85)
    let viewport = CGRect(x: 0, y: 0, width: 348, height: 800)
    #expect(capsule.frame.width == 255)
    #expect(capsule.acceptsStart(CGPoint(x: 50, y: 127), in: viewport, viewport: viewport))
    #expect(!capsule.acceptsStart(CGPoint(x: 45, y: 127), in: viewport, viewport: viewport))
}

@Test func localDocumentsRequireExplicitLocalAddresses() throws {
    let file = try #require(URL.address("file:///tmp/test page.html"))
    #expect(file.path == "/tmp/test page.html")
    #expect(!file.isWebPage)
    let document = try LocalDocument(file)
    #expect(document.allows(file))
    #expect(!document.allows(file.deletingLastPathComponent().appending(path: "other.html")))
    for invalid in ["file://server/path.html", "file:///tmp/secret", "file:///tmp/file.zip", "file:relative.html"] {
        #expect(URL.address(invalid) == nil)
    }
}

@MainActor @Test func inspectorReadsLiveWebKitDocument() async throws {
    let web = WKWebView()
    web.loadHTMLString("""
        <!DOCTYPE html><title>Document test</title><main><article id="entry">First</article></main>
        """, baseURL: URL(string: "https://example.org/"))
    for _ in 0..<200 where web.isLoading { try await Task.sleep(for: .milliseconds(25)) }
    let session = InspectorSession()
    try session.attach(web)
    defer { session.detach() }
    for _ in 0..<200 where !session.document.contains("First") { try await Task.sleep(for: .milliseconds(25)) }
    #expect(session.document.contains("<article"))
    #expect(session.document.contains("First"))
    session.evaluate("document.getElementById('entry').textContent")
    for _ in 0..<200 where !session.log.contains("First") { try await Task.sleep(for: .milliseconds(25)) }
    #expect(session.log.contains("First"))
}

@MainActor @Test func localFileUsesWebKitFileNavigation() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    let path = folder.appending(path: "local document.html")
    try """
        <!doctype html><title>Local Document</title><link rel="stylesheet" href="style.css">
        <main>Local content</main>
        """.write(to: path, atomically: true, encoding: .utf8)
    try "main{color:rgb(123,45,67)}".write(
        to: folder.appending(path: "style.css"), atomically: true, encoding: .utf8)
    let web = WKWebView()
    let document = try LocalDocument(path)
    try document.load(in: web)
    for _ in 0..<200 where web.isLoading || web.title != "Local Document" {
        try await Task.sleep(for: .milliseconds(25))
    }
    #expect(web.url?.isFileURL == true)
    #expect(web.title == "Local Document")
    #if DIRECT_DIST
        let color = try await web.evaluateJavaScript("getComputedStyle(document.querySelector('main')).color")
        #expect(color as? String == "rgb(123, 45, 67)")
    #endif
}
