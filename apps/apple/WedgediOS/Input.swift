import SwiftUI
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

enum Grab { case capsule, tabs, drawer, spaces }

/// Capture the flight at contact, before UIKit crosses the pan slop threshold.
/// A tap or failed recognition must release that capture as well.
final class StagePan: UIPanGestureRecognizer {
    weak var browser: BrowserController?
    override func reset() {
        browser?.release(self)
        super.reset()
    }
}

extension BrowserController: UIGestureRecognizerDelegate {
    var tabGeometry: PageGeometry { .init(viewportWidth: max(1, view.bounds.width), gap: 12) }
    var spaceGeometry: PageGeometry { .init(viewportWidth: max(1, panelFrame.width), gap: 12) }

    func installInput() {
        let pan = StagePan(target: self, action: #selector(drag(_:)))
        pan.browser = self
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        pan.allowedScrollTypesMask = .continuous
        view.addGestureRecognizer(pan)
    }

    private func start(at point: CGPoint, input: PagingInput) -> Bool {
        guard grab == nil, !editingAddress, workspace == nil, inspectorPane == nil, safe.contains(point),
            point.x >= 24, point.x <= view.bounds.width - 24
        else { return false }
        source = input
        if !wide && !bar.isHidden {
            let frames =
                [barFrame.offsetBy(dx: bar.transform.tx, dy: 0)]
                + neighbors.compactMap {
                    $0.view.isHidden ? nil : barFrame.offsetBy(dx: $0.view.center.x - barFrame.midX, dy: 0)
                }
            let caught = frames.contains { pill(at: $0).acceptsStart(point, in: safe, viewport: view.bounds) }
            if pool.tracking && caught {
                grab = .tabs
                tabPager?.begin(input)
                return true
            }
            if !busy, pill(at: chrome.pose?.frame ?? barFrame).acceptsStart(point, in: safe, viewport: view.bounds)
            {
                grab = drawer.progress > 0 ? .drawer : .capsule
                if grab == .drawer { drawer.begin() }
                return true
            }
        }
        if exposed, !pool.tracking, panelFrame.contains(point),
            point.y < rowFrame.minY || point.y > rowFrame.maxY
        {
            grab = .spaces
            if spacePager?.flying == true { spacePager?.begin(input) }
            return true
        }
        return false
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        start(at: touch.location(in: view), input: touch.type == .indirectPointer ? .mouseDrag : .touch)
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        guard let pan = gestureRecognizer as? StagePan else { return true }
        if grab == nil && !start(at: pan.location(in: view), input: .precisionTrackpad) { return false }
        let velocity = pan.velocity(in: view)
        let horizontal = abs(velocity.x) > abs(velocity.y)
        switch grab {
        case .capsule:
            grab = horizontal ? .tabs : .drawer
            if horizontal {
                guard tabPager != nil else { return false }
                pool.tracking = true
                tabPager?.begin(source)
                bindNeighbors()
            } else {
                chrome.follower = .init()
                drawer.begin()
            }
        case .spaces:
            guard horizontal, spacePager != nil else { return false }
            spacePager?.begin(source)
        case .tabs, .drawer: break
        case nil: return false
        }
        return true
    }

    @objc func drag(_ pan: StagePan) {
        let delta = pan.translation(in: view)
        pan.setTranslation(.zero, in: view)
        switch grab {
        case .tabs:
            if tabPager?.drag(source, stageDeltaX: delta.x, geometry: tabGeometry) == true { bindNeighbors() }
            positionPages()
        case .spaces:
            if spacePager?.drag(source, stageDeltaX: delta.x, geometry: spaceGeometry) == true { bindSpaces() }
            positionSpaces()
        case .drawer:
            drawer.drag(stageDeltaY: delta.y, travel: travel)
            positionChrome()
        default: break
        }
        if [.ended, .cancelled, .failed].contains(pan.state) { release(pan) }
    }

    func release(_ pan: StagePan) {
        guard let grab else { return }
        self.grab = nil
        let v = pan.velocity(in: view)
        let now = CACurrentMediaTime()
        switch grab {
        case .tabs: tabPager?.end(source, stageVelocityX: v.x, geometry: tabGeometry, at: now)
        case .spaces: spacePager?.end(source, stageVelocityX: v.x, geometry: spaceGeometry, at: now)
        case .drawer: drawer.end(stageVelocityY: v.y, travel: travel, at: now)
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
                    bar.transform = .identity
                    for neighbor in neighbors { neighbor.view.isHidden = true }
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
            if !exposed && !pool.tracking && chrome.follower.progress != active.follower.progress {
                chrome.follower = active.follower
                positionFocusTarget()
            }
        }
        link.isPaused = !following && !drawer.flying && tabPager?.flying != true && spacePager?.flying != true
    }

    func settled(_ event: CommitEvent) {
        if event.scope == .tabs {
            refreshChrome()
            command(.activateTab(event.id))
        } else {
            command(.switchSpace(event.id))
        }
    }

    func bindNeighbors() {
        guard let pager = tabPager, let tabs = store.model?.selectedSpace?.tabs else { return }
        func title(_ id: String?) -> String {
            guard let tab = tabs.first(where: { $0.id == id }) else { return "" }
            return URL(string: tab.url)?.host ?? tab.title
        }
        chrome.text = title(pager.current)
        for (index, id) in [pager.previous, pager.next].enumerated() {
            neighbors[index].rootView = NeighborCapsule(text: title(id), progress: chrome.follower.progress)
            neighbors[index].view.center = CGPoint(
                x: barFrame.midX + tabGeometry.offset(slot: index == 0 ? -1 : 1, progress: pager.progress),
                y: barFrame.midY)
            neighbors[index].view.isHidden = id == nil
        }
    }

    func positionPages() {
        guard pool.tracking, let pager = tabPager else { return }
        let geometry = tabGeometry
        pool.translate(pager, geometry: geometry)
        bar.transform = CGAffineTransform(translationX: geometry.offset(slot: 0, progress: pager.progress), y: 0)
        for (index, neighbor) in neighbors.enumerated() {
            let x = geometry.offset(slot: index == 0 ? -1 : 1, progress: pager.progress)
            neighbor.view.bounds = CGRect(origin: .zero, size: barFrame.size)
            neighbor.view.center = CGPoint(x: barFrame.midX + x, y: barFrame.midY)
            let scale = 1 - 0.15 * chrome.follower.progress
            neighbor.view.transform = CGAffineTransform(scaleX: scale, y: scale)
        }
    }

    func bindSpaces() {
        guard let pager = spacePager, let model = store.model else { return }
        for (index, id) in [pager.previous, pager.current, pager.next].enumerated() {
            let item = model.spaces.first { $0.id == id }
            guard let space = item ?? model.selectedSpace else { continue }
            let content = SpacePanel(
                space: space, spaces: model.spaces, selected: model.activeTabId, narrow: !wide, control: chrome)
            if index == spaceViews.count {
                let controller = UIHostingController(rootView: content)
                spaceViews.append(controller)
                mount(controller, in: panels)
            } else {
                spaceViews[index].rootView = content
            }
            spaceViews[index].view.isHidden = item == nil
        }
        positionSpaces()
    }

    func spaceTransform(_ index: Int) -> CGAffineTransform {
        let delta = spaceGeometry.offset(slot: index - 1, progress: spacePager?.progress ?? 0)
        return CGAffineTransform(translationX: delta, y: wide ? 0 : (1 - drawer.progress) * 48)
    }

    func positionSpaces() {
        for (index, controller) in spaceViews.enumerated() { controller.view.transform = spaceTransform(index) }
    }

    func togglePanel() {
        if wide {
            guard store.sidebarCollapsible else { return }
            sidebar.toggle()
            positionChrome()
            return
        }
        chrome.follower = .init()
        drawer.begin()
        drawer.end(
            stageVelocityY: drawer.open ? 6 * travel : -6 * travel, travel: travel, at: CACurrentMediaTime())
        wake()
    }

    func dismissChrome() {
        if editingAddress { handle(.dismiss) } else if exposed && !wide { togglePanel() }
    }
}
