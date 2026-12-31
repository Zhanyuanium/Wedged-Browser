import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

enum Grab { case capsule, tabs, drawer, spaces, strip, divider, reveal }

/// Capture the flight at contact, before UIKit crosses the pan slop threshold.
/// A tap or failed recognition must release that capture as well.
final class StagePan: UIPanGestureRecognizer {
    weak var browser: BrowserController?
    var contact: CGPoint?
    override func reset() {
        browser?.release(self)
        contact = nil
        super.reset()
    }
}

extension BrowserController: UIGestureRecognizerDelegate {
    var tabGeometry: PageGeometry { .init(viewportWidth: max(1, chrome.layout.hit.width), gap: 8) }
    var stripGeometry: PageGeometry { .init(viewportWidth: chrome.layout.stripStep, gap: 0) }
    var spaceGeometry: PageGeometry { .spaces(width: chrome.layout.list.width) }

    func installInput() {
        let pan = StagePan(target: self, action: #selector(drag(_:)))
        pan.browser = self
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        pan.allowedScrollTypesMask = .continuous
        view.addGestureRecognizer(pan)
        let wheel = UIPanGestureRecognizer(target: self, action: #selector(wheelStep(_:)))
        wheel.allowedTouchTypes = []
        wheel.allowedScrollTypesMask = .discrete
        wheel.delegate = self
        view.addGestureRecognizer(wheel)
        view.addGestureRecognizer(UIHoverGestureRecognizer(target: self, action: #selector(pointer)))
        let divider = UITapGestureRecognizer(target: self, action: #selector(tapDivider))
        divider.delegate = self
        view.addGestureRecognizer(divider)
        let swipe = UISwipeGestureRecognizer(target: self, action: #selector(dismissAddress))
        swipe.direction = .down
        swipe.delegate = self
        view.addGestureRecognizer(swipe)
    }

    @objc private func dismissAddress() {
        if editingAddress { handle(.dismiss) }
    }

    @objc private func pointer() { chrome.touch = false }
    @objc private func tapDivider() { togglePanel() }
    @objc private func wheelStep(_ wheel: UIPanGestureRecognizer) {
        guard wheel.state == .began, let model = store.model,
            let current = model.spaces.firstIndex(where: { $0.id == model.activeSpaceId })
        else { return }
        let v = wheel.velocity(in: view)
        let next = current + ((abs(v.x) > abs(v.y) ? v.x : v.y) > 0 ? -1 : 1)
        if model.spaces.indices.contains(next) { switchSpace(model.spaces[next].id) }
    }

    private func start(at point: CGPoint, input: PagingInput) -> Bool {
        guard grab == nil, !editingAddress, workspace == nil, inspectorPane == nil else { return false }
        source = input
        let g = chrome.layout
        if docked && g.divider.contains(point) && store.sidebarCollapsible {
            grab = .divider
            return true
        }
        // The handle reaches the physical edge even when WebKit starts at
        // x=0. Outside its vertical span leave the page's back edge alone.
        let inHandle = point.y >= g.divider.minY && point.y < g.divider.maxY
        if wide, !exposed, store.sidebarCollapsible, !chrome.hits(point),
           point.x >= (inHandle ? view.bounds.minX : safe.minX + 24),
           point.x <= max(96, safe.minX + 48), point.y >= safe.minY, point.y < safe.maxY {
            grab = .reveal
            return true
        }
        if chrome.showStrip && g.strip.contains(point) {
            grab = .strip
            if spacePager?.flying == true { spacePager?.begin(input) }
            return true
        }
        let inputArea = safe.union(g.hit)
        guard inputArea.contains(point), point.x >= 24, point.x <= view.bounds.width - 24 else { return false }
        if !docked && drawer.progress > 0 && g.handle.contains(point) {
            grab = .drawer
            drawer.begin()
            return true
        }
        if CapsulePose(frame: g.hit, radius: 22, elevation: 0).acceptsStart(point, in: inputArea, viewport: view.bounds)
        {
            if pool.tracking {
                grab = .tabs
                tabPager?.begin(input)
            } else {
                grab = .capsule
            }
            return true
        }
        if exposed, !pool.tracking, g.panel.contains(point) {
            grab = .spaces
            if spacePager?.flying == true { spacePager?.begin(input) }
            return true
        }
        return false
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        chrome.touch = touch.type != .indirectPointer
        if gestureRecognizer is UITapGestureRecognizer {
            return workspace == nil && docked && store.sidebarCollapsible && !editingAddress
                && chrome.layout.divider.contains(touch.location(in: view))
        }
        if gestureRecognizer is UISwipeGestureRecognizer { return editingAddress }
        guard let pan = gestureRecognizer as? StagePan else { return false }
        pan.contact = touch.location(in: view)
        return start(at: touch.location(in: view), input: touch.type == .indirectPointer ? .mouseDrag : .touch)
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                           shouldBeRequiredToFailBy other: UIGestureRecognizer) -> Bool {
        // WebKit installs history gestures separately from the scroll pan.
        // Let both wait for the reveal's initial direction decision.
        guard gestureRecognizer is StagePan, grab == .reveal, let web = active?.web,
              let target = other.view, target.isDescendant(of: web) else { return false }
        return other is UIPanGestureRecognizer || other is UISwipeGestureRecognizer
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        guard let pan = gestureRecognizer as? StagePan else {
            if let wheel = gestureRecognizer as? UIPanGestureRecognizer {
                return chrome.showStrip && chrome.layout.strip.contains(wheel.location(in: view))
            }
            return true
        }
        if grab == nil && !start(at: pan.location(in: view), input: .precisionTrackpad) { return false }
        let velocity = pan.velocity(in: view)
        let horizontal = abs(velocity.x) > abs(velocity.y)
        switch grab {
        case .capsule:
            if horizontal {
                if chrome.open > 0.5 {
                    grab = .spaces
                    spacePager?.begin(source)
                } else {
                    guard tabPager != nil else { return false }
                    grab = .tabs
                    pool.tracking = true
                    tabPager?.begin(source)
                }
            } else {
                guard !docked else { return false }
                grab = .drawer
                active?.follower = .init()
                chrome.shrink = 0
                drawer.begin()
            }
        case .strip:
            guard spacePager != nil else { return false }
            spacePager?.begin(source)
        case .spaces:
            guard horizontal, spacePager != nil else { return false }
            spacePager?.begin(source)
        case .divider: guard horizontal else { return false }
        case .reveal: guard velocity.x > 1.5 * abs(velocity.y) else { return false }
        case .tabs, .drawer: break
        case nil: return false
        }
        return true
    }

    @objc func drag(_ pan: StagePan) {
        let point = pan.location(in: view)
        var delta = pan.translation(in: view)
        if let contact = pan.contact {
            delta = CGPoint(x: point.x - contact.x, y: point.y - contact.y)
            pan.contact = point
        }
        pan.setTranslation(.zero, in: view)
        switch grab {
        case .tabs:
            tabPager?.drag(source, stageDeltaX: delta.x, geometry: tabGeometry)
            positionPages()
        case .spaces:
            spacePager?.drag(source, stageDeltaX: delta.x, geometry: spaceGeometry)
            positionSpaces()
        case .strip:
            spacePager?.drag(source, stageDeltaX: stripDelta(delta), geometry: stripGeometry, multiple: true)
            positionSpaces()
        case .divider, .reveal:
            let width = point.x - safe.minX - 8
            if !sidebar && delta.x > 0 {
                sidebar = true
                drawer = .init()
            } else if grab == .divider && sidebar && width < 130 && delta.x < 0 {
                sidebar = false
            }
            if width >= 180 { chrome.width = min(460, max(216, width)) }
            chrome.toolbar.resize(chrome.width, at: CACurrentMediaTime())
            positionChrome()
            wake()
        case .drawer:
            drawer.drag(stageDeltaY: delta.y * chrome.layout.sign, travel: travel, extraTravel: chrome.layout.extraTravel)
            positionChrome()
        default: break
        }
        if [.ended, .cancelled, .failed].contains(pan.state) { release(pan) }
    }

    private func stripDelta(_ point: CGPoint) -> CGFloat {
        chrome.layout.vertical || (source == .precisionTrackpad && abs(point.y) > abs(point.x)) ? point.y : point.x
    }

    func release(_ pan: StagePan) {
        guard let grab else { return }
        self.grab = nil
        let v = pan.velocity(in: view)
        let now = CACurrentMediaTime()
        switch grab {
        case .tabs: tabPager?.end(source, stageVelocityX: v.x, geometry: tabGeometry, at: now)
        case .spaces: spacePager?.end(source, stageVelocityX: v.x, geometry: spaceGeometry, at: now)
        case .divider, .reveal: break
        case .strip: spacePager?.end(source, stageVelocityX: stripDelta(v), geometry: stripGeometry, at: now)
        case .drawer: drawer.end(stageVelocityY: v.y * chrome.layout.sign, travel: travel, at: now)
        case .capsule: break
        }
        wake()
    }

    func wake() {
        if !isBackground { link.isPaused = false }
    }

    func frame(_ link: CADisplayLink) {
        let time = link.timestamp
        if tabPager?.flying == true {
            let commit = tabPager?.frame(at: time)
            positionPages()
            if tabPager?.flying == false {
                Task { [weak self] in
                    guard let self, pool.tracking, tabPager?.input == nil, tabPager?.flying == false else {
                        return
                    }
                    if let commit, let model = store.model { pool.select(commit.id, in: model) }
                    pool.finishTracking()
                    chrome.tabs = nil
                    if let commit { settled(commit) } else { refreshChrome() }
                }
            }
        }
        if spacePager?.flying == true {
            let commit = spacePager?.frame(at: time)
            if let commit {
                bindSpaces()
                settled(commit)
            }
            positionSpaces()
        }
        if drawer.flying {
            drawer.frame(at: time)
            positionChrome()
        }
        var following = false
        if let active {
            active.follower.frame(at: time)
            following = active.follower.progress != active.follower.target
            if !docked && !editingAddress && !exposed && !pool.tracking && chrome.shrink != active.follower.progress {
                chrome.shrink = active.follower.progress
            }
        }
        chrome.frame(at: time)
        if !following { clearance() }
        link.isPaused =
            !following && !chrome.moving && !drawer.flying && tabPager?.flying != true
            && spacePager?.flying != true
    }

    func settled(_ event: CommitEvent) {
        if event.id == BrowserViewModel.newTabSlot {
            newTab()
            return
        }
        if event.scope == .tabs {
            refreshChrome()
            command(.activateTab(event.id))
        } else {
            command(.switchSpace(event.id))
        }
    }

    func positionPages() {
        guard pool.tracking, let pager = tabPager else { return }
        pool.translate(pager, geometry: .init(viewportWidth: max(1, pool.bounds.width), gap: 12))
        chrome.tabs = pager
    }

    func bindSpaces() {
        chrome.model = store.model
        positionSpaces()
    }

    func positionSpaces() { chrome.spaces = spacePager }

    func togglePanel() {
        if wide {
            guard store.sidebarCollapsible else { return }
            sidebar.toggle()
            drawer = .init()
            positionChrome()
            return
        }
        toggleLift()
    }

    private func toggleLift() {
        active?.follower = .init()
        chrome.shrink = 0
        drawer.setOpen(!drawer.open, at: CACurrentMediaTime())
        wake()
    }

    func dismissChrome() {
        if editingAddress { handle(.dismiss) } else if !docked && drawer.open { toggleLift() }
    }
}
