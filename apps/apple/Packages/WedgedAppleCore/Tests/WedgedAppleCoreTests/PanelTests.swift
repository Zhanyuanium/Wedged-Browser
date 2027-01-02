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

@Test(arguments: [true, false], [true, false])
func liftedTravelAndHitArea(top: Bool, wide: Bool) {
    let bounds = CGRect(x: 0, y: 0, width: wide ? 844 : 390, height: wide ? 390 : 844)
    let safe = bounds.insetBy(dx: wide ? 47 : 0, dy: wide ? 12 : 40)
    func layout(_ progress: CGFloat, shrink: CGFloat = 0) -> PanelLayout {
        PanelLayout(bounds: bounds, safe: safe, wide: wide, desktop: false, width: 380, open: progress,
                    morph: 1, top: top, integrated: false, activeRow: nil, focus: false, keyboard: nil,
                    shrink: shrink, canForward: false, island: false, suggestionCount: 0, pose: 0)
    }
    let rest = layout(0)
    let mini = layout(0, shrink: 1)
    #expect(!bounds.intersects(rest.panel))
    #expect(rest.more.maxX - rest.back.minX <= 420)
    #expect(mini.bar.height < rest.bar.height && mini.hit.height >= 44)
    #expect(mini.hit.contains(mini.bar))
    #expect(top ? mini.bar.minY < rest.bar.minY : mini.bar.maxY == rest.bar.maxY)
    #expect(layout(1).list.width <= 420)
    #expect(!layout(1).panel.contains(safe))
    var lift = DrawerMotion()
    lift.begin()
    for delta in [80.0, 24, -49, 83] {
        let before = layout(lift.progress)
        lift.drag(stageDeltaY: -delta, travel: before.travel)
        let after = layout(lift.progress)
        #expect(abs(after.panel.minY - before.panel.minY + delta * rest.sign) < 1e-6)
        #expect(after.more == rest.more && after.back == rest.back)
    }
}

@Test func railAnchorsAndForwardCrop() {
    let bounds = CGRect(x: 0, y: 0, width: 1100, height: 740)
    func layout(_ turn: CGFloat, forward: Bool = false) -> PanelLayout {
        PanelLayout(bounds: bounds, safe: bounds, wide: true, desktop: true, width: 380, open: 1,
                    morph: turn, top: false, integrated: true, activeRow: nil, focus: false, keyboard: nil,
                    shrink: 0, canForward: forward, island: false, suggestionCount: 0)
    }
    var previous = layout(0)
    #expect(previous.list.minY > previous.lights.maxY)
    for index in 1...100 {
        let next = layout(CGFloat(index) / 100)
        #expect(next.lights == previous.lights && next.panel.minX == previous.panel.minX)
        #expect(next.list.minX >= previous.list.minX && next.list.maxY >= previous.list.maxY)
        previous = next
    }
    let forward = layout(1, forward: true)
    #expect(forward.rail.width == 80 && forward.rail.midX == forward.lights.midX)
    #expect(forward.back.width == 64 && forward.more.midX == forward.rail.midX)
    #expect(forward.strip.midY + forward.stripOffset == previous.strip.midY)
    #expect(forward.strip.minY >= forward.forward.maxY)
}

@Test func stickyRowBecomesTheScrollingEdge() {
    let overflow = CGPoint(x: 60, y: 120)
    func clip(_ y: CGFloat) -> RowOcclusion {
        RowOcclusion(row: CGRect(x: 0, y: y, width: 280, height: 52), origin: 48, height: 200, overflow: overflow)
    }
    #expect(clip(38).head == 52 && clip(38).start == 10)
    #expect(clip(100).head == 0 && clip(100).tail == 0)
    #expect(clip(210).tail == 52 && clip(210).end == 14)
}

@MainActor @Test func downloadsRespectDispositionNamesAndFailures() throws {
    let response = try #require(HTTPURLResponse(url: URL(string: "https://example.org")!, statusCode: 200,
        httpVersion: nil, headerFields: ["Content-Disposition": "Attachment; filename=foo.txt"]))
    #expect(Downloads.shouldDownload(response, canDisplay: true))
    #expect(Downloads.interrupted(NSError(domain: "WebKitErrorDomain", code: 102)))
    #expect(!Downloads.interrupted(URLError(.timedOut)))
    let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
    defer { try? FileManager.default.removeItem(at: root) }
    let first = try Downloads.destination(for: "../test.bin", in: root, reserved: [])
    #expect(first == root.appending(component: "test.bin"))
    try Data([0, 1]).write(to: first)
    let second = try Downloads.destination(for: "test.bin", in: root, reserved: [])
    let third = try Downloads.destination(for: "test.bin", in: root, reserved: [second])
    #expect(second.lastPathComponent == "test (2).bin")
    #expect(third.lastPathComponent == "test (3).bin")
}

@Test(arguments: [true, false], [true, false])
func liftedRowsExcludeNewTab(top: Bool, merged: Bool) {
    for (width, height, bottom, desktop) in [(844, 390, 21, false), (812, 375, 21, false),
                                            (390, 844, 34, false), (350, 360, 0, true), (1100, 740, 0, true)] {
        let bounds = CGRect(x: 0, y: 0, width: width, height: height)
        let safe = CGRect(x: 0, y: 0, width: width, height: height - bottom)
        let panel = PanelLayout(bounds: bounds, safe: safe, wide: width >= 740, desktop: desktop,
                                width: 284, open: 1, morph: 0, top: top, integrated: merged,
                                activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: false,
                                island: false, suggestionCount: 0, pose: 0, pins: 4, activePin: true)
        let metrics = TabListMetrics(height: panel.list.height, desktop: desktop, top: top, lifted: true,
                                     pins: 4, merged: merged, activePin: true)
        #expect(metrics.pinHeight == 48)
        #expect(metrics.viewport >= 3 * (metrics.rowHeight + 8) + 40)
        #expect(panel.panel.contains(panel.handle))
        #expect(!panel.bar.intersects(panel.more))
        #expect(!panel.list.intersects(panel.strip))
        #expect(!panel.handle.intersects(panel.strip))
        if height < 400 { #expect(panel.extraTravel == 0) }
    }
}

@Test func continuousSpaceWindows() throws {
    let width: CGFloat = 300
    let geometry = PageGeometry.spaces(width: width)
    var pager = try #require(Pager(scope: .spaces, ids: ["a", "b", "c", "d"], selected: "b"))
    pager.begin(.touch)
    for distance in [80.0, 158, 190] {
        pager.drag(.touch, stageDeltaX: -distance, geometry: geometry, multiple: true)
        let window = SpacePageWindow(position: pager.position, count: 4, width: width)
        #expect(window.indices.count == 3)
        #expect(window.indices.contains(2))
        #expect(abs(window.offset(2) - window.offset(1) - geometry.stride) < 0.001)
    }
    let offset = SpacePageWindow(position: pager.position, count: 4, width: width).offset(2)
    #expect(abs(offset - (geometry.stride - 428)) < 0.001)
    pager.end(.touch, stageVelocityX: 0, geometry: geometry, at: 0)
    #expect(pager.frame(at: 1)?.id == "c")
    #expect(SpacePageWindow(position: pager.position, count: 4, width: width).offset(2) == 0)
}

@MainActor @Test func projectedSpaceSelectionMatchesEngine() async throws {
    let store = BrowserStore(configuration: ProfileConfiguration(dbPath: ":memory:"))
    try await store.send(.refresh)
    let first = try #require(store.model?.activeSpaceId)
    for pinned in [false, true] {
        try await store.send(.openTab(url: "about:blank", spaceId: first, parentTabId: nil,
                                      activate: true, pinned: pinned))
    }
    let active = try #require(store.model?.selected)
    #expect(active.isPinned)
    // Put the outgoing pin in a different millisecond from the preceding tab.
    try await Task.sleep(for: .milliseconds(5))
    try await store.send(.createSpace(name: "Other", iconGlyph: "circle", accentHex: "#458582"))
    let other = try #require(store.model?.activeSpaceId)
    let projected = store.model?.spaces.first { $0.id == first }?.pageSelection
    #expect(other != first)
    #expect(projected?.id == active.id)
    try await store.send(.switchSpace(first))
    #expect(store.model?.activeTabId == projected?.id)
    #expect(await store.closeWithTimeoutMs())
}

@Test func floatingToolbarHasOneAnchor() {
    for (width, height, left, bottom, desktop) in [(390, 844, 0, 34, false), (844, 390, 47, 21, false),
                                                  (390, 740, 0, 0, true), (1100, 740, 0, 0, true)] {
        let bounds = CGRect(x: 0, y: 0, width: width, height: height)
        let safe = CGRect(x: left, y: 0, width: width - left, height: height - bottom)
        func layout(top: Bool) -> PanelLayout {
            PanelLayout(bounds: bounds, safe: safe, wide: width >= 740, desktop: desktop, width: 284, open: 0,
                        morph: 0, top: top, integrated: false, activeRow: nil, focus: false, keyboard: nil,
                        shrink: 0, canForward: false, island: false, suggestionCount: 0, pose: 0)
        }
        let lower = layout(top: false)
        let upper = layout(top: true)
        #expect(upper.back == lower.back && upper.more == lower.more)
        #expect(upper.strip == lower.strip)
        #expect(upper.webBottom == lower.webBottom)
        #expect(upper.strip.maxY == lower.bar.maxY)
        #expect(bounds.maxY - upper.more.maxY == 16)
        #expect(safe.maxY - lower.webBottom == lower.back.minY - 8)
        #expect(upper.back.union(upper.more).midX == safe.midX)
        if width == 390 {
            #expect(upper.back.minX == 16 && upper.more.maxX == bounds.maxX - 16)
        }
    }
}

@Test func phoneBarsRespectPhysicalEdges() {
    let portrait = CGRect(x: 0, y: 0, width: 390, height: 844)
    let landscape = CGRect(x: 0, y: 0, width: 844, height: 390)
    func layout(_ bounds: CGRect, safe: CGRect, open: Bool) -> PanelLayout {
        PanelLayout(bounds: bounds, safe: safe, wide: bounds.width >= 740, desktop: false,
                    width: 358, open: open ? 1 : 0, morph: 1, top: false, integrated: false,
                    activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: false,
                    island: false, suggestionCount: 0)
    }
    let bar = layout(portrait, safe: CGRect(x: 0, y: 47, width: 390, height: 763), open: false)
    let margin = portrait.maxY - bar.bar.maxY
    #expect(margin == bar.back.minX)
    #expect(margin == portrait.maxX - bar.more.maxX)
    #expect(margin == 16)
    #expect(bar.bar.minY - (portrait.maxY - 34 - bar.webBottom) == 8)
    let symmetric = CGRect(x: 47, y: 0, width: 750, height: 369)
    for left in [true, false] {
        let safe = PanelLayout.phoneSafeArea(symmetric, in: landscape, cameraOnLeft: left)
        let panel = layout(landscape, safe: safe, open: true)
        #expect(panel.panel.minX == (left ? 55 : 8))
        #expect(safe.maxX == (left ? 844 : 797))
        #expect(panel.sideStrip == nil)
        #expect(PanelLayout.phoneSafeArea(safe, in: landscape, cameraOnLeft: !left) == safe)
    }
}

@Test(arguments: [true, false])
func stripTurnsAroundOneCell(desktop: Bool) {
    let bounds = CGRect(x: 0, y: 0, width: 1100, height: 740)
    var previous: CGPoint?
    for frame in 0...200 {
        let panel = PanelLayout(
            bounds: bounds, safe: bounds, wide: true, desktop: desktop, width: 360,
            open: 1, morph: CGFloat(frame) / 200, top: true, integrated: true,
            activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: true,
            island: false, suggestionCount: 0)
        let center = panel.stripPosition(0)
        #expect(center == CGPoint(x: 0, y: panel.stripOffset))
        let neighbor = panel.stripPosition(1)
        #expect(neighbor.x >= panel.stripCell - 0.001 || neighbor.y - center.y >= 43.999)
        if let previous {
            #expect(abs(neighbor.x - previous.x) < 7)
            #expect(abs(neighbor.y - previous.y) < 5)
        }
        previous = neighbor
        #expect(panel.stripShellWidth == 240)
        #expect(panel.hasStrip)
    }
}

@Test func slowScrollKeepsDocumentOriginAndToolbarIdentity() {
    let bounds = CGRect(x: 0, y: 0, width: 390, height: 844)
    let safe = CGRect(x: 0, y: 47, width: 390, height: 763)
    var follower = ScrollFollower()
    var time = 0.0
    var previousWidth = CGFloat.infinity
    for direction in [1, -1] {
        for pixel in 0...300 {
            let y = CGFloat(direction > 0 ? pixel : 300 - pixel) / 3
            follower.observe(scrollY: y, maxScrollY: 2000)
            follower.frame(at: time)
            time += 1.0 / 120
            let panel = PanelLayout(
                bounds: bounds, safe: safe, wide: false, desktop: false, width: 284,
                open: 0, morph: 0, top: true, integrated: false, activeRow: nil,
                focus: false, keyboard: nil, shrink: follower.progress, canForward: false,
                island: false, suggestionCount: 0)
            #expect(panel.documentTop == 68)
            #expect(panel.hasStrip)
            #expect((previousWidth - panel.bar.width) * CGFloat(direction) >= 0)
            previousWidth = panel.bar.width
        }
    }
}

@Test(arguments: [true, false])
func continuousSidebarReversal(desktop: Bool) {
    let bounds = CGRect(x: 0, y: 0, width: 844, height: 390)
    let safe = bounds.insetBy(dx: desktop ? 0 : 47, dy: 0)
    let closed = PanelLayout.closedGrip(bounds: bounds, safe: safe, desktop: desktop)
    var dock = DockMotion()
    var width: CGFloat = 284
    dock.update(docked: false, lifted: 0, snap: true, at: 0)
    var position = closed
    for dx: CGFloat in [7, 16, 155, 120, -85, 14, -185, -42] {
        dock.drag(delta: dx, width: &width, closedX: closed, inset: safe.minX + 8)
        position += dx
        let layout = PanelLayout(bounds: bounds, safe: safe, wide: true, desktop: desktop, width: width,
            open: dock.open, morph: 0, top: false, integrated: false, activeRow: nil, focus: false, keyboard: nil,
            shrink: 0, canForward: false, island: false, suggestionCount: 0, pose: dock.pose)
        #expect(abs(layout.divider.midX - position) < 0.001)
        if dock.open > 0 { #expect(abs(layout.panel.maxX - position) < 0.001) }
    }
    let settled = dock.release(at: 1)
    #expect(!settled)
    dock.frame(at: 2)
    #expect(dock.open == 0 && !dock.tracking && !dock.flying)
}

@Test(arguments: [true, false])
func narrowTopControls(merged: Bool) {
    for width: CGFloat in [350, 420, 725] {
        let bounds = CGRect(x: 0, y: 0, width: width, height: 740)
        for step in 0...100 {
            let layout = PanelLayout(bounds: bounds, safe: bounds, wide: false, desktop: true,
                width: 280, open: CGFloat(step) / 100, morph: 0, top: true, integrated: merged,
                activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: false,
                island: false, suggestionCount: 0)
            #expect(layout.windowIsland.contains(layout.lights))
            #expect(layout.lights.midX == 58)
            #expect(!layout.windowIsland.intersects(layout.bar))
            if step == 100 && merged { #expect(layout.windowIsland.maxX == layout.list.maxX) }
        }
    }
}

@Test func verticalRailExpandsDragAreaAndBoundsListDuringResize() {
    let bounds = CGRect(x: 0, y: 0, width: 1100, height: 740)
    let rest = PanelLayout(bounds: bounds, safe: bounds, wide: true, desktop: true,
        width: 380, open: 1, morph: 1, top: false, integrated: false,
        activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: false,
        island: false, suggestionCount: 0, reveal: 0)
    let expanded = PanelLayout(bounds: bounds, safe: bounds, wide: true, desktop: true,
        width: 380, open: 1, morph: 1, top: false, integrated: false,
        activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: false,
        island: true, suggestionCount: 0, reveal: 1)
    #expect(expanded.windowIsland.height == rest.windowIsland.height + 14)
    #expect(expanded.back.minY == rest.back.minY + 14)
    #expect(expanded.islandHandle.midY > rest.islandHandle.midY)
    #expect(expanded.windowIsland.contains(expanded.islandHandle))
    #expect(expanded.lights == rest.lights)

    for desktop in [true, false] {
        for width in stride(from: 216.0, through: 460.0, by: 4.0) {
            for morph in [0.0, 0.25, 0.5, 0.75, 1.0] {
                let g = PanelLayout(bounds: bounds, safe: bounds, wide: true, desktop: desktop,
                    width: width, open: 1, morph: morph, top: false, integrated: true,
                    activeRow: nil, focus: false, keyboard: nil, shrink: 0, canForward: true,
                    island: false, suggestionCount: 0)
                #expect(g.list.minX >= g.panel.minX + 8)
                #expect(g.list.maxX == g.panel.maxX - 8)
                #expect(g.list.width <= g.panel.width - 16)
            }
        }
    }
}
