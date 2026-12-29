import Foundation
import Testing
import WedgedCoreBridge
import WedgedMotion

@MainActor @Test func addressSettingsSurviveRelaunch() async throws {
    let root = URL.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let profile = ProfileConfiguration(dbPath: root.appending(path: "profile.db").path)
    let store = BrowserStore(configuration: profile)
    let initial = try await store.getSettings()
    #expect(initial.first { $0.key == "address_bar.position" }?.stringValue == "bottom")
    #expect(initial.first { $0.key == "address_bar.style" }?.stringValue == "independent")
    #expect(initial.first { $0.key == "address_bar.style" }?.choices == ["independent", "integrated"])
    #expect(initial.first { $0.key == "address_bar.position" }?.choices == ["bottom", "top"])
    try await store.send(.updateSetting(key: "address_bar.position", value: "top"))
    try await store.send(.updateSetting(key: "address_bar.style", value: "integrated"))
    for pinned in [true, true, false] {
        try await store.send(
            .openTab(url: "https://example.org", spaceId: nil, parentTabId: nil, activate: true, pinned: pinned))
    }
    let model = try #require(store.model)
    let first = try #require(model.selectedSpace?.pinnedTabs.first)
    #expect(model.swipeIDs.count == 2)
    try await store.send(.activateTab(first.id))
    #expect(store.model?.swipeIDs == [first.id] + model.swipeIDs)
    #expect(await store.closeWithTimeoutMs())
    let reopened = BrowserStore(configuration: profile)
    let values = try await reopened.getSettings()
    #expect(values.first { $0.key == "address_bar.position" }?.stringValue == "top")
    #expect(values.first { $0.key == "address_bar.style" }?.stringValue == "integrated")
    #expect(await reopened.closeWithTimeoutMs())
}

@Test func toolbarCanReverseInFlight() {
    var m = ToolbarMotion()
    m.resize(349, at: 0)
    #expect(!m.vertical)
    m.resize(350, at: 0)
    m.frame(at: 0.12)
    let before = m.progress
    #expect(before > 0 && before < 1)
    m.resize(325, at: 0.12)
    #expect(m.vertical)
    m.resize(324, at: 0.12)
    #expect(m.progress == before && !m.vertical)
    m.frame(at: 2)
    #expect(m.progress == 0)
}

@Test func stripCanTraverseMultipleSpaces() throws {
    let geometry = PageGeometry(viewportWidth: 44, gap: 0)
    var pager = try #require(Pager(scope: .spaces, ids: (0..<14).map(String.init), selected: "1"))
    pager.begin(.touch)
    pager.drag(.touch, stageDeltaX: -456, geometry: geometry, multiple: true)
    #expect(pager.current == "11")
    pager.end(.touch, stageVelocityX: 0, geometry: geometry, at: 0)
    #expect(pager.frame(at: 1)?.id == "11")
}

@Test(arguments: [true, false], [true, false])
func panelGeometry(top: Bool, integrated: Bool) {
    for wide in [true, false] {
        let bounds = CGRect(x: 0, y: 0, width: wide ? 1024 : 390, height: 844)
        let safe = bounds.insetBy(dx: 0, dy: 54)
        func layout(_ open: CGFloat = 1, _ focus: Bool = false, _ b: CGFloat = 0) -> PanelLayout {
            PanelLayout(
                bounds: bounds, safe: safe, wide: wide, desktop: wide, width: 380, open: open, morph: b,
                top: top, integrated: integrated, activeRow: nil, focus: focus, keyboard: 538, shrink: 0,
                canForward: true, island: false, suggestionCount: 6)
        }
        let edit = layout(1, true)
        #expect(edit.bar.maxY < 538 && edit.suggestions.maxY < 538)
        #expect(edit.suggestions.minY >= safe.minY && edit.bar.minY >= safe.minY)
        #expect(!edit.bar.intersects(edit.suggestions))
        let rest = layout(0)
        for step in -100...100 {
            for slot in -1...1 {
                let r = rest.slice(slot: slot, progress: CGFloat(step) / 100)
                #expect(r.isNull || rest.bar.contains(r))
            }
        }
        let panel = layout()
        if wide {
            for step in 0...100 {
                let g = layout(1, false, CGFloat(step) / 100)
                #expect(g.panel == panel.panel)
                #expect(!g.bar.intersects(g.more) && !g.bar.intersects(g.strip))
                #expect(!g.bar.intersects(g.back))
                #expect(!g.more.intersects(g.strip))
            }
        } else {
            #expect(panel.panel.height < safe.height - 50)
        }
    }
}
