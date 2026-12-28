import CoreGraphics
import Foundation
import Testing
import WedgedMotion

private let geometry = PageGeometry(viewportWidth: 388, gap: 12)

@Test(arguments: [PagingScope.tabs, .spaces])
func repeatedFlicks(scope: PagingScope) throws {
    for sign in [-1.0, 1.0] {
        let ids = (0...6).map(String.init)
        var pager = try #require(Pager(scope: scope, ids: ids, selected: "3"))
        for step in 0..<3 {
            let time = 0.125 * Double(step)
            let before = pager.progress
            pager.begin(.touch)
            #expect(pager.progress == before)
            let rebind = pager.drag(.touch, stageDeltaX: -100.5 * sign, geometry: geometry)
            #expect(rebind == (step != 0))
            #expect(pager.current == String(3 + step * Int(sign)))
            let expected = before - (rebind ? sign : 0) + 100.5 / 400 * sign
            #expect(abs(pager.progress - expected) < 1e-12)
            for slot in -1...1 {
                let x = geometry.offset(slot: slot, progress: pager.progress)
                #expect(abs(x - (Double(slot) - expected) * 400) < 1e-10)
            }
            pager.end(.touch, stageVelocityX: -2000 * sign, geometry: geometry, at: time)
            #expect(pager.flightTarget == Int(sign))
            for frame in 1...15 {
                let event = pager.frame(at: time + Double(frame) / 120)
                #expect(event == nil)
            }
        }
        let commit = pager.frame(at: 2)
        #expect(commit?.id == (sign > 0 ? "6" : "0"))
        #expect(commit?.scope == scope)
        let duplicate = pager.frame(at: 3)
        #expect(duplicate == nil)
    }
}

@Test func catchAndReverse() throws {
    var pager = try #require(Pager(scope: .tabs, ids: ["a", "b"], selected: "a"))
    pager.begin(.precisionTrackpad)
    pager.drag(.precisionTrackpad, stageDeltaX: -160, geometry: geometry)
    pager.end(.precisionTrackpad, stageVelocityX: -1200, geometry: geometry, at: 0)
    _ = pager.frame(at: 0.1)
    let displayed = pager.progress
    #expect(abs(displayed - (1 + (-0.6 + (3 - 24 * 0.6) * 0.1) * exp(-2.4))) < 1e-12)
    pager.begin(.precisionTrackpad)
    pager.drag(.precisionTrackpad, stageDeltaX: 0, geometry: geometry)
    pager.drag(.touch, stageDeltaX: 30, geometry: geometry)
    #expect(pager.progress == displayed)
    pager.drag(.precisionTrackpad, stageDeltaX: 0.25, geometry: geometry)
    #expect(pager.progress == displayed - 0.25 / 400)
    #expect(pager.current == "a")
    pager.end(.precisionTrackpad, stageVelocityX: 1800, geometry: geometry, at: 0.1)
    #expect(pager.flightTarget == 0)
    _ = pager.frame(at: 0.2)
    let returning = pager.progress
    pager.begin(.mouseDrag)
    pager.drag(.mouseDrag, stageDeltaX: 1, geometry: geometry)
    #expect(pager.progress == returning - 1 / 400)
    pager.end(.mouseDrag, stageVelocityX: 5000, geometry: geometry, at: 0.2)
    #expect(pager.flightTarget == 0)
    let result = pager.frame(at: 2)
    #expect(result == nil)
    #expect(!pager.flying)
}

@Test func scrollHysteresisAndCadence() {
    var scroll = ScrollFollower(travel: 100)
    scroll.frame(at: 0)
    for sample in [-60.0, 0, 50, 50, 130, 140, 100, 89, 92, 88] {
        scroll.observe(scrollY: sample, maxScrollY: 100)
    }
    #expect(scroll.target == 1)
    var single = scroll
    single.frame(at: 0.1)
    for i in 1...12 { scroll.frame(at: Double(i) / 120) }
    #expect(abs(scroll.progress - single.progress) < 1e-12)
    #expect(abs(scroll.progress - (1 - 4.2 * exp(-3.2))) < 1e-12)
    scroll.observe(scrollY: 87.5, maxScrollY: 100)
    #expect(abs(scroll.target - 0.995) < 1e-12)
    scroll.observe(scrollY: 1, maxScrollY: 100)
    #expect(abs(scroll.target - 0.13) < 1e-12)
    scroll.observe(scrollY: -100, maxScrollY: 100)
    #expect(scroll.target == 0)
    for i in 13...100 {
        let before = scroll.progress
        scroll.frame(at: Double(i) / 120)
        #expect(scroll.progress <= before && scroll.progress >= scroll.target)
    }
}

@Test func physicalPillAndDrawer() {
    let viewport = CGRect(x: 0, y: 0, width: 400, height: 800)
    let safe = CGRect(x: 0, y: 40, width: 400, height: 720)
    let pill = CapsulePose(frame: CGRect(x: 10, y: 690, width: 380, height: 60), radius: 30, elevation: 8)
    let row = CapsulePose(frame: CGRect(x: 40, y: 200, width: 320, height: 40), radius: 10, elevation: 0)
    #expect(!pill.acceptsStart(CGPoint(x: 23, y: 720), in: safe, viewport: viewport))
    #expect(!pill.acceptsStart(CGPoint(x: 25, y: 691), in: safe, viewport: viewport))
    #expect(pill.acceptsStart(CGPoint(x: 200, y: 720), in: safe, viewport: viewport))
    var drawer = DrawerMotion()
    drawer.begin()
    drawer.drag(stageDeltaY: -155.25, travel: 500)
    let pose = pill.interpolated(to: row, progress: drawer.progress)
    #expect(abs(pose.frame.midY - 564.75) < 1e-10)
    drawer.end(stageVelocityY: -1000, travel: 500, at: 0)
    #expect(drawer.open)
    drawer.frame(at: 0.1)
    let caught = drawer.progress
    drawer.begin()
    #expect(drawer.progress == caught)
    drawer.end(stageVelocityY: 2000, travel: 500, at: 0.1)
    drawer.frame(at: 1)
    #expect(drawer.progress == 0)
}
