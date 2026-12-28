import Foundation
import Testing
import WedgedCoreBridge

private let fixture = Data(
    #"""
    {
      "activeSpaceId":"s", "activeTabId":"t", "syncPendingOpCount":4294967297, "deviceNodeId":"n",
      "adblock":{"enabled":true,"totalBlockedCount":8000000000,"ruleCount":10,"currentSiteAllowlisted":false},
      "extensions":[], "pwaApps":[], "localProjects":[],
      "spaces":[{"id":"s","name":"工作","iconGlyph":"","accentHex":"#123456","orderKey":"a","pinnedTabs":[],
        "treeTabs":[{"id":"t","spaceId":"s","parentTabId":null,"orderKey":"b","title":"Start",
          "url":"https://example.org","faviconUrl":null,"isPinned":false,"isActive":true,"isLoading":false,
          "canGoBack":false,"canGoForward":false,"isMuted":false,"isAudible":false,"memoryTier":2,
          "blockedCount":2147483647,"isLocalProject":false,"localOrigin":null,"lastActiveUnixMs":1800000000000,"depth":0}]
      }]
    }
    """#.utf8)

@Test func wireFormat() throws {
    let decoder = JSONDecoder()
    let model = try decoder.decode(BrowserViewModel.self, from: fixture)
    #expect(model.spaces[0].treeTabs[0].memoryTier == .disposed)
    #expect(model.syncPendingOpCount == 4_294_967_297)
    let encoded = try JSONEncoder().encode(model)
    let actual = try JSONSerialization.jsonObject(with: encoded) as? NSDictionary
    let original = try JSONSerialization.jsonObject(with: fixture) as? NSDictionary
    #expect(actual == original)
    #expect(TabMemoryTier.allCases.map(\.rawValue) == [0, 1, 2])
    #expect(OmniBarSuggestionKind.allCases.map(\.rawValue) == [0, 1, 2, 3, 4, 5, 6])
    #expect(SettingItemKind.allCases.map(\.rawValue) == [0, 1, 2, 3, 4])
    #expect(throws: DecodingError.self) { try decoder.decode(TabMemoryTier.self, from: Data("3".utf8)) }
    let history = NavigationHistorySnapshot(
        currentIndex: 0, entries: [.init(url: "https://example.org", title: "🌊")],
        scrollX: 2.3, scrollY: 12500.25)
    let roundTrip = try decoder.decode(NavigationHistorySnapshot.self, from: JSONEncoder().encode(history))
    #expect(history == roundTrip)
}

@MainActor @Test func preserveNavigation() async throws {
    let store = BrowserStore {
        #expect(!Thread.isMainThread)
        return try MemoryEngineClient(model: JSONDecoder().decode(BrowserViewModel.self, from: fixture))
    }
    try await store.send(.refresh)
    let old = store.beginNavigation(tabId: "t")
    let current = store.beginNavigation(tabId: "t")
    try await store.updateTabNavigation(current, Navigation(url: "https://example.org/next", title: "Next"))
    for url in ["", " \n", "about:blank", " ABOUT:BLANK#test ", "about:blank?loading"] {
        try await store.updateTabNavigation(current, Navigation(url: url, title: "Transient"))
    }
    try await store.updateTabNavigation(old, Navigation(url: "https://stale.example", title: "Stale"))
    try await store.send(.refresh)
    #expect(store.model?.spaces.first?.treeTabs.first?.url == "https://example.org/next")
    let checkpoint = NavigationHistorySnapshot(
        currentIndex: 0,
        entries: [
            .init(url: "https://example.org/next", title: "Next")
        ], scrollX: 0, scrollY: 6012.25)
    let transient = NavigationHistorySnapshot(
        currentIndex: 0,
        entries: [
            .init(url: "about:blank", title: "")
        ], scrollX: 0, scrollY: 0)
    let saved = try await store.saveHistory(checkpoint, for: current)
    let overwritten = try await store.saveHistory(transient, for: current)
    let restored = try await store.history(for: current)
    #expect(saved && !overwritten && restored == checkpoint)
}

@MainActor @Test func dismissedQueryCannotRepublish() async throws {
    let (started, sink) = AsyncStream<Void>.makeStream()
    let gate = DispatchSemaphore(value: 0)
    let store = BrowserStore {
        sink.yield()
        sink.finish()
        _ = gate.wait(timeout: .now() + 3)
        return MemoryEngineClient(suggestions: [
            .init(
                id: "s", kind: .history, title: "Result", subtitle: "", urlOrAction: "https://example.org",
                score: 1)
        ])
    }
    let task = Task { try await store.queryOmniBar("Res") }
    for await _ in started { break }
    store.dismissSuggestions()
    gate.signal()
    try await task.value
    #expect(store.suggestions.isEmpty)
    try await store.queryOmniBar("Result")
    #expect(store.suggestions.count == 1)
}
