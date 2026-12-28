#if os(macOS)
import Foundation
import SQLite3
import Testing
import WedgedCoreBridge
import WedgedContentBlocking
import WebKit

private func scalar(_ path: String, _ query: String) throws -> String {
    var db: OpaquePointer?
    defer { sqlite3_close(db) }
    try #require(sqlite3_open_v2(path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK)
    var statement: OpaquePointer?
    defer { sqlite3_finalize(statement) }
    try #require(sqlite3_prepare_v2(db, query, -1, &statement, nil) == SQLITE_OK)
    try #require(sqlite3_step(statement) == SQLITE_ROW)
    return String(cString: try #require(sqlite3_column_text(statement, 0)))
}

@MainActor @Test func sqliteRestartAndLocalState() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: folder) }
    let path = folder.appending(path: "profile.db").path
    let store = BrowserStore(configuration: .init(dbPath: path))
    try await store.send(.createSpace(name: "研究", iconGlyph: "circle", accentHex: "#458582"))
    try await store.send(.openTab(url: "https://example.org/", spaceId: nil, parentTabId: nil,
                                  activate: true, pinned: false))
    let id = try #require(store.model?.activeTabId)
    let token = store.beginNavigation(tabId: id)
    let url = "https://example.org/article"
    try await store.updateTabNavigation(token, Navigation(url: url, title: "Article"))
    try await store.updateTabNavigation(token, Navigation(url: "about:blank", title: ""))
    let history = NavigationHistorySnapshot(
        currentIndex: 0, entries: [.init(url: url, title: "Article")], scrollX: 1, scrollY: 97)
    #expect(try await store.saveHistory(history, for: token))
    #expect(try scalar(path, "PRAGMA journal_mode") == "wal")
    let count = "SELECT count(*) FROM sync_oplog"
    let before = try scalar(path, count)
    let state = Data([0, 255, 7, 0])
    try await store.saveTabNativeState(tabId: id, kind: .interaction, payload: state)
    try await store.saveTabNativeState(tabId: id, kind: .snapshot, payload: Data([4]))
    try await store.deleteTabNativeState(tabId: id, kind: .snapshot)
    #expect(try await store.getTabNativeState(tabId: id, kind: .snapshot) == nil)
    try await store.saveTabNativeState(tabId: id, kind: .snapshot, payload: Data([5]))
    #expect(try scalar(path, count) == before)
    #expect(try scalar(path, "SELECT count(*) FROM tab_native_state") == "2")
    let start = ContinuousClock.now
    let closed = await store.closeWithTimeoutMs(500)
    let elapsed = start.duration(to: .now)
    #expect(closed && elapsed <= .milliseconds(500))
    await #expect(throws: CancellationError.self) { try await store.send(.refresh) }
    let reopened = BrowserStore(configuration: .init(dbPath: path))
    try await reopened.send(.refresh)
    #expect(reopened.model?.deviceNodeId == store.model?.deviceNodeId)
    #expect(reopened.model?.activeSpaceId == store.model?.activeSpaceId)
    #expect(reopened.model?.activeTabId == id)
    #expect(reopened.model?.spaces.last?.treeTabs.first?.url == url)
    let restored = reopened.beginNavigation(tabId: id)
    #expect(try await reopened.history(for: restored) == history)
    #expect(try await reopened.getTabNativeState(tabId: id, kind: .interaction) == state)
    #expect(try await reopened.getTabNativeState(tabId: id, kind: .snapshot) == Data([5]))
    try await reopened.send(.closeTab(id))
    #expect(try scalar(path, "SELECT count(*) FROM tab_native_state") == "0")
    #expect(await reopened.closeWithTimeoutMs(500))
}

@MainActor @Test func localFallbackSurvivesRestartWithoutSync() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: folder) }
    let path = folder.appending(path: "profile.db").path
    let configuration = ProfileConfiguration(dbPath: path)
    let store = BrowserStore(configuration: configuration)
    let url = try #require(URL.web("http://127.0.0.1:3000/scroll"))
    try await store.send(.openTab(url: url.absoluteString, spaceId: nil, parentTabId: nil,
                                  activate: true, pinned: false))
    let id = try #require(store.model?.activeTabId)
    let token = store.beginNavigation(tabId: id)
    let history = NavigationHistorySnapshot(
        currentIndex: 0, entries: [.init(url: url.absoluteString, title: "Local")], scrollX: 0, scrollY: 456)
    let count = "SELECT count(*) FROM sync_oplog"
    let before = try scalar(path, count)
    let checkpoint = WebKitCheckpoint(url: url.absoluteString, state: Data([1]), snapshot: Data([2]))
    #expect(try await store.saveLocalCheckpoint(history, native: checkpoint, for: token))
    #expect(try await store.checkpoint(for: token, url: url.absoluteString) != nil)
    #expect(try await store.saveLocalCheckpoint(history, native: nil, for: token))
    #expect(try scalar(path, count) == before)
    #expect(await store.closeWithTimeoutMs())
    let reopened = BrowserStore(configuration: configuration)
    try await reopened.send(.refresh)
    let restored = reopened.beginNavigation(tabId: id)
    #expect(try await reopened.checkpoint(for: restored, url: url.absoluteString) == nil)
    #expect(try await reopened.history(for: restored, matching: url) == history)
    #expect(try await reopened.history(for: restored, matching: url.deletingLastPathComponent()) != history)
    #expect(await reopened.closeWithTimeoutMs())
}

@MainActor @Test func appleExtensionAndProject() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: folder) }
    let store = BrowserStore(configuration: .init(dbPath: folder.appending(path: "profile.db").path))
    let project = try await store.registerLocalProjectWithIdentity(
        folderIdentity: "opaque", displayName: "Project", entryRelativePath: "test #1.html")
    #expect(project.entryUrl == "wedged-project://\(project.id)/test%20%231.html")
    #expect(store.model?.localProjects == [project])
    #if DIRECT_DIST
        let manifest = """
            {"manifest_version":2,"name":"Demo","version":"1","incognito":"split",
             "permissions":["debugger","chrome://*/*","tabs"],"background":{"persistent":true,"scripts":["bg.js"]}}
            """
        try Data(manifest.utf8).write(to: folder.appending(path: "manifest.json"))
        try Data().write(to: folder.appending(path: "bg.js"))
        let zip = Process()
        zip.currentDirectoryURL = folder
        zip.executableURL = URL(filePath: "/usr/bin/zip")
        zip.arguments = ["-q", "probe.zip", "manifest.json", "bg.js"]
        try zip.run()
        zip.waitUntilExit()
        try #require(zip.terminationStatus == 0)
        // CRX3 signed_header_data with a synthetic 16-byte crx_id, matching bridge.rs.
        var package = Data("Cr24".utf8) + Data([3,0,0,0,22,0,0,0,0x82,0xf1,4,18,10,16])
        package += Data(repeating: 15, count: 16)
        package += try Data(contentsOf: folder.appending(path: "probe.zip"))
        let source = folder.appending(path: "probe.crx")
        try package.write(to: source)
        let ext = try await store.installExtensionPackageForTarget(
            sourcePath: source.path, extensionsRootDir: folder.appending(path: "Extensions").path)
        #expect(ext.targetProfile == "AppleWKExt")
        #expect(store.model?.extensions == [ext])
        let dir = URL(filePath: ext.unpackedDir)
        let data = try Data(contentsOf: dir.appending(path: "manifest.json"))
        let sanitized = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
        #expect(sanitized["incognito"] as? String == "spanning")
        #expect(sanitized["permissions"] as? [String] == ["tabs"])
        #expect((sanitized["background"] as? [String: Any])?["persistent"] as? Bool == false)
        #expect(!FileManager.default.fileExists(atPath: dir.appending(path: "_wedged_wv2_shim_bg.js").path))
        try await store.send(.setExtensionEnabled(id: ext.extensionId, enabled: false))
        #expect(store.model?.extensions.first?.enabled == false)
        try await store.send(.removeExtension(ext.extensionId))
        #expect(store.model?.extensions.isEmpty == true)
    #endif

    #expect(await store.closeWithTimeoutMs())
}

@MainActor @Test func safariRulesAndPwa() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: folder) }
    let store = BrowserStore(configuration: .init(dbPath: folder.appending(path: "profile.db").path))
    try await store.importCustomFilterList(name: "probe", rawRules: "||ads.example.org^\n@@||ok.example.org^")
    try await store.send(.toggleSiteAllowlist(host: "example.org"))
    let export = try await store.exportSafariContentBlockerBatches(maxRulesPerBatch: 10)
    #expect(export.enabled && export.batches.count > 1)
    #expect(export.allowlist == ["example.org"])
    for json in export.batches {
        let rules = try #require(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [[String: Any]])
        #expect(rules.count <= 10)
        #expect((rules.last?["action"] as? [String: Any])?["type"] as? String == "ignore-previous-rules")
    }
    let blocker = ContentBlocker(profileID: "test", store: WKContentRuleListStore(url: folder))
    try await blocker.sync(from: store)
    #expect(blocker.allowlist.contains("example.org"))
    let standard = try await store.exportSafariContentBlockerBatches()
    #expect(blocker.revision == standard.revision)
    try await store.send(.setAdblockEnabled(false))
    #expect(try await store.exportSafariContentBlockerBatches().batches.isEmpty)
    let manifest = try await store.parsePwaManifest(
        manifestJson: #"{"name":"Probe","start_url":"./app/"}"#, pageUrl: "https://example.org/")
    let app = try await store.preparePwaInstallForPlatform(candidate: manifest, iconsRootDir: folder.path, platform: .macos)
    #expect(app.startUrl == "https://example.org/app/")
    #expect(app.aumid == "app.doubao.wedged.pwa." + app.id)
    #expect(try Data(contentsOf: URL(filePath: app.iconPath)).prefix(4) == Data("icns".utf8))
    #expect(store.model?.pwaApps == [app])
    #expect(await store.closeWithTimeoutMs())
}
@MainActor @Test func closeDeadlineIncludesBlockedDatabaseWrite() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: folder) }
    let path = folder.appending(path: "busy.sqlite").path
    let store = BrowserStore(configuration: .init(dbPath: path))
    try await store.send(.refresh)
    var blocker: OpaquePointer?
    defer { sqlite3_close(blocker) }
    try #require(sqlite3_open(path, &blocker) == SQLITE_OK)
    try #require(sqlite3_exec(blocker, "BEGIN IMMEDIATE", nil, nil, nil) == SQLITE_OK)
    let pending = Task {
        try await store.send(.createSpace(name: "Pending", iconGlyph: "circle", accentHex: "#458582"))
    }
    try await Task.sleep(for: .milliseconds(80))
    let start = ContinuousClock.now
    let drained = await store.closeWithTimeoutMs(30)
    let elapsed = start.duration(to: .now)
    #expect(!drained && elapsed < .milliseconds(500))
    try #require(sqlite3_exec(blocker, "ROLLBACK", nil, nil, nil) == SQLITE_OK)
    #expect(await store.closeWithTimeoutMs(500))
    await #expect(throws: CancellationError.self) { try await pending.value }
    #expect(store.model?.spaces.count == 1)
}

#endif
