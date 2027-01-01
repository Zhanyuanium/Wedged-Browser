import SwiftUI
import WedgedCoreBridge
import WedgedMotion

final class BrowserWindow: NSWindow {
  weak var browser: Browser?
  override var canBecomeKey: Bool { true }
  override var canBecomeMain: Bool { true }
  override func sendEvent(_ event: NSEvent) {
    TouchProbe.shared?.event(event, in: self)
    if browser?.input.receive(event) != true { super.sendEvent(event) }
  }
}

@MainActor final class Input: NSObject, NSGestureRecognizerDelegate {
  unowned let browser: Browser
  var c: Chrome { browser.c }
  private enum Mode { case tabs, spaces, strip, drawer, divider, pane, page, corner }
  private var hide: Task<Void, Never>?
  private var pulled = false
  private var islandPress: IslandPress?
  private var revealTime: TimeInterval?

  private struct IslandPress {
    var origin: CGPoint
    let button: NSButton?
    let event: NSEvent?
    let pullStart: CGFloat?
    var moved = false
  }

  func animateIsland() {
    revealTime = CACurrentMediaTime()
    wake()
  }

  private func canPullIsland(at point: CGPoint) -> Bool {
    // The minimized address capsule owns its hit area even at the top edge.
    Stage.corner.contains(point) && !c.focused && !c.sidebar && !c.controls
      && !c.ui.layout.permanentControls && !c.pill(at: point)
  }

  func beginIsland(_ point: CGPoint, event: NSEvent? = nil) -> Bool {
    let onIsland = c.draggable(point)
    let pulling = !onIsland && canPullIsland(at: point)
    guard pulling || onIsland else { return false }
    if pulling { revealTime = nil }
    hide?.cancel()
    hide = nil
    let button = c.islandSettled && !pulling ? browser.islandButton(at: point) : nil
    islandPress = IslandPress(origin: point, button: button, event: event,
                              pullStart: pulling ? (c.ui.reveal ?? 0) : nil)
    button?.highlight(true)
    return true
  }

  func dragIsland(_ point: CGPoint) {
    guard var press = islandPress, let window = browser.window else { return }
    var dy = point.y - press.origin.y
    if let start = press.pullStart {
      // Follow the finger to the resting position. Only travel beyond it
      // moves the window, with no second press or jump at the handoff.
      let travel = c.ui.layout.windowIsland.height + 2 * PanelLayout.unit
      if !press.moved {
        c.ui.reveal = min(1, max(0, start + dy / travel))
        browser.placeLights()
        guard c.ui.reveal == 1 else { return }
        press.origin.x = point.x
      }
      dy -= (1 - start) * travel
    }
    let dx = point.x - press.origin.x
    guard press.moved || press.pullStart != nil || hypot(dx, dy) >= 3 else { return }
    press.button?.highlight(false)
    press.moved = true
    islandPress = press
    if let down = press.event, down.subtype != .touch, press.pullStart == nil {
      // AppKit owns the rest of the mouse sequence, including snapping.
      islandPress = nil
      window.isMovable = true
      window.performDrag(with: down)
      window.isMovable = false
    } else {
      // Direct contacts are reported relative to the moving window.
      let origin = window.frame.origin
      window.setFrameOrigin(CGPoint(x: origin.x + dx, y: origin.y - dy))
    }
  }

  func endIsland(_ point: CGPoint?) {
    guard let press = islandPress else { return }
    islandPress = nil
    press.button?.highlight(false)
    if press.pullStart != nil {
      c.controls = (c.ui.reveal ?? 0) >= 0.35
      if c.controls { reveal(3) }
      return
    }
    if c.controls && (press.event == nil || press.event?.subtype == .touch) { reveal(3) }
    guard let point, !press.moved, c.islandSettled, c.draggable(point) else { return }
    if let button = press.button, browser.islandButton(at: point) === button {
      button.performClick(nil)
    } else if press.button == nil && press.event?.clickCount == 2 {
      browser.window?.performZoom(nil)
    }
  }
  private var geometry: PageGeometry {
    if mode == .strip { return .init(viewportWidth: c.ui.layout.stripStep, gap: 0) }
    return mode == .tabs ? c.tabGeometry : c.spaceGeometry
  }
  private func reveal(_ seconds: Double = 0) {
    hide?.cancel()
    hide = nil
    if seconds == 0 {
      if !c.controls { c.controls = true }
    } else {
      hide = Task { [weak self] in
        do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
        self?.c.controls = false
        self?.hide = nil
      }
    }
  }
  private var mode: Mode?
  private var source: PagingInput?
  private var last = CGPoint.zero
  private var start = CGPoint.zero
  private var previous = 0.0
  private var velocity = 0.0
  private var suppressMomentum = false
  private var link: CADisplayLink?
  private var watchdog: Task<Void, Never>?
  private var lastDisplay = 0.0
  private var displayedTab: String?
  init(_ browser: Browser) { self.browser = browser }

  func wake() {
    if link == nil {
      let display = browser.stage.displayLink(target: self, selector: #selector(frame))
      display.preferredFrameRateRange = .init(minimum: 60, maximum: 120, preferred: 120)
      display.add(to: .main, forMode: .common)
      link = display
    }
    link?.isPaused = false
    // A window display link can stop delivering callbacks during display
    // changes or occlusion. Never leave a captured profile fenced indefinitely.
    if watchdog == nil {
      lastDisplay = CACurrentMediaTime()
      watchdog = Task { [weak self] in
        var delay = 35
        while !Task.isCancelled {
          do { try await Task.sleep(for: .milliseconds(delay)) } catch { return }
          guard let self, let link, !link.isPaused else {
            self?.watchdog = nil
            return
          }
          let now = CACurrentMediaTime()
          if now - lastDisplay >= 0.035 {
            advance(link, at: now)
            delay = 8
          } else {
            delay = 35
          }
        }
      }
    }
  }
  func close() {
    browser.pool.endTracking()
    hide?.cancel()
    watchdog?.cancel()
    watchdog = nil
    link?.invalidate()
    link = nil
  }

  private func zone(_ p: CGPoint, touch: Bool = false) -> Mode? {
    guard !c.focused else { return nil }
    if touch && canPullIsland(at: p) { return .corner }
    guard !c.standalone else { return nil }
    if c.wide && browser.store.sidebarCollapsible {
      let grip = c.divider
      let padding = touch ? max(0, (44 - grip.width) / 2) : 0
      if grip.insetBy(dx: -padding, dy: 0).contains(p) { return .divider }
    }
    if !c.wide && c.pane != nil && abs(p.y - c.tools.minY) <= 10 { return .pane }
    let g = c.ui.layout
    if c.ui.showStrip && g.strip.contains(p) { return .strip }
    if c.pill(at: p) { return c.ui.open > 0.5 ? .spaces : .tabs }
    if !c.sidebar && c.ui.open > 0 && g.handle.contains(p) { return .drawer }
    if c.ui.open > 0 && c.panel.contains(p) { return .spaces }
    return nil
  }

  // SwiftUI and AppKit can both see the same finger. The first changed sample
  // owns the drag until release, including when native scrolling wins (.page).
  enum TouchPath { case panel, stage }
  static let touchSlop: CGFloat = 6
  private var touchPath: TouchPath?
  private var touchVertical = false
  private final class TouchPan: NSPanGestureRecognizer {
    var contact: CGPoint?
    var time: TimeInterval?
    override func reset() {
      TouchProbe.shared?.log("pan reset state=\(state.rawValue)")
      contact = nil
      time = nil
      super.reset()
    }
  }
  private weak var touchPan: TouchPan?

  func installTouch() {
    let pan = TouchPan(target: self, action: #selector(handlePan(_:)))
    pan.buttonMask = 0
    pan.minimumNumberOfTouches = 1
    pan.maximumNumberOfTouches = 1
    pan.allowedTouchTypes = [.direct]
    pan.delegate = self
    browser.stage.addGestureRecognizer(pan)
    touchPan = pan
    TouchProbe.shared?.log("installed direct pan window=\(browser.stage.window?.windowNumber ?? 0)")
  }

  func gestureRecognizer(_ gestureRecognizer: NSGestureRecognizer,
                         shouldAttemptToRecognizeWith event: NSEvent) -> Bool {
    // buttonMask and allowedTouchTypes filter input, not the stream's first event.
    TouchProbe.shared?.log("shouldAttempt type=\(event.type.rawValue) allow")
    return true
  }

  func gestureRecognizer(_ gestureRecognizer: NSGestureRecognizer, shouldReceive touch: NSTouch) -> Bool {
    guard let pan = gestureRecognizer as? TouchPan, touch.type == .direct else {
      TouchProbe.shared?.log("shouldReceiveTouch reject type=\(touch.type.rawValue)")
      return false
    }
    c.ui.touch = true
    let point = touch.location(in: browser.stage)
    if pan.contact == nil {
      c.ui.suppressAddressTap = false
      pan.contact = point
      pan.time = CACurrentMediaTime()
      if c.controls && !c.draggable(point) { c.controls = false }
    }
    TouchProbe.shared?.log("shouldReceiveTouch direct phase=\(touch.phase.rawValue) zone=\(zone(point, touch: true) ?? .page)", point)
    return true
  }

  func gestureRecognizerShouldBegin(_ gestureRecognizer: NSGestureRecognizer) -> Bool {
    guard let pan = gestureRecognizer as? TouchPan else { return false }
    if pan.contact == nil {
      let p = pan.location(in: browser.stage)
      let d = pan.translation(in: browser.stage)
      pan.contact = CGPoint(x: p.x - d.x, y: p.y - d.y)
      pan.time = CACurrentMediaTime()
    }
    guard let point = pan.contact else { return false }
    let target = zone(point, touch: true) ?? .page
    TouchProbe.shared?.log("shouldBegin zone=\(target) allow=\(target != .page)", point)
    return target != .page
  }

  func gestureRecognizer(_ gestureRecognizer: NSGestureRecognizer,
                         shouldRecognizeSimultaneouslyWith other: NSGestureRecognizer) -> Bool {
    // Keep the scroll view alive while direction is undecided. A horizontal
    // list drag and a vertical native scroll can then distinguish themselves.
    let allow = !(other is NSClickGestureRecognizer || other is NSPressGestureRecognizer)
      && (other is NSPanGestureRecognizer || other.view is NSScrollView
          || other.view?.enclosingScrollView != nil || other.view is ChromeHost)
    TouchProbe.shared?.log("simultaneous other=\(type(of: other)) allow=\(allow)")
    return allow
  }

  @objc private func handlePan(_ pan: TouchPan) {
    let point = pan.location(in: browser.stage)
    TouchProbe.shared?.log("pan state=\(pan.state.rawValue)", point)
    switch pan.state {
    case .began, .changed:
      if let origin = pan.contact { changeTouch(.stage, from: origin, to: point) }
    case .ended: endTouch(.stage, at: point)
    case .cancelled, .failed: endTouch(.stage)
    default: break
    }
  }

  private func direction(from origin: CGPoint, to point: CGPoint) -> Mode? {
    let dx = abs(point.x - origin.x), dy = abs(point.y - origin.y)
    guard max(dx, dy) >= Self.touchSlop else { return nil }
    // Give diagonal starts a little more travel before committing either axis.
    if max(dx, dy) < 14 && max(dx, dy) < min(dx, dy) * 1.2 { return nil }
    let vertical = dy > dx
    let target = zone(origin, touch: true) ?? .page
    switch target {
    case .spaces, .tabs:
      if !vertical { return target }
      return !c.sidebar && c.pill(at: origin) ? .drawer : .page
    case .strip:
      if c.ui.layout.vertical && !vertical { return .spaces }
      return vertical == c.ui.layout.vertical ? .strip : .page
    case .divider: return vertical ? .page : .divider
    case .drawer, .pane: return vertical ? target : .page
    case .corner: return point.y > origin.y ? .corner : .page
    case .page: return .page
    }
  }

  func changeTouch(_ path: TouchPath, from origin: CGPoint, to point: CGPoint) {
    guard !browser.closed, touchPath == nil || touchPath == path else { return }
    let now = CACurrentMediaTime()
    if !c.ui.suppressAddressTap && abs(point.x - origin.x) >= Self.touchSlop && c.pill(at: origin) {
      c.ui.suppressAddressTap = true
    }
    if touchPath == nil {
      c.ui.touch = true
      guard let target = direction(from: origin, to: point) else { return }
      if source != nil { finish() }
      touchPath = path
      TouchProbe.shared?.log("\(path) state=lock zone=\(target)", origin)
      guard target != .page else { return }
      source = .touch
      mode = target
      start = origin
      last = origin
      touchVertical = target == .strip && c.ui.layout.vertical
      previous = touchPan?.time ?? now
      velocity = 0
    }
    guard source == .touch, let mode else { return }
    TouchProbe.shared?.log("\(path) state=changed zone=\(mode)", point)
    switch mode {
    case .corner:
      if islandPress == nil { _ = beginIsland(start) }
      dragIsland(point)
    case .divider: resize(to: point)
    case .pane: c.paneHeight = min(0.95, max(0.3, 1 - point.y / c.bounds.height))
    default:
      _ = move(dx: point.x - last.x, dy: point.y - last.y, at: now)
    }
    last = point
  }

  func endTouch(_ path: TouchPath, at point: CGPoint? = nil) {
    guard touchPath == path else { return }
    TouchProbe.shared?.log("\(path) state=\(point == nil ? "cancelled" : "ended")", point)
    if let point, point != last { changeTouch(path, from: start, to: point) }
    if point == nil { velocity = 0 }
    finish()
  }

  private func resize(to point: CGPoint) {
    let delta = point.x - last.x
    guard delta != 0 else { return }
    pulled = true
    c.ui.dragSidebar(by: delta)
    browser.placeLights()
    wake()
  }

  func hover(at point: CGPoint?) {
    guard islandPress == nil else { return }
    if let point, !c.focused, c.bounds.contains(point) {
      let g = c.ui.layout
      let corner = Stage.corner.contains(point)
      if g.permanentControls {
        if corner && g.minimized > 0 { browser.handle(.restore) }
        return
      }
      // Keep the route from the edge to the settled buttons live even
      // while the capsule is still above the pointer.
      var target = g.windowIsland
      if !c.sidebar { target.origin.y = 2 * PanelLayout.unit }
      let near = target.insetBy(dx: -PanelLayout.unit, dy: -PanelLayout.unit).contains(point)
      if corner || (near && (c.sidebar || c.controls)) {
        reveal()
        return
      }
    }
    if c.controls && hide == nil { reveal(0.32) }
  }

  func receive(_ e: NSEvent) -> Bool {
    if e.type == .directTouch {
      c.ui.touch = true
      // Capture before WebKit or the title bar takes ownership. One stream
      // covers the corner pull, continued movement, and button release.
      for touch in e.touches(matching: .any, in: nil) where touch.type == .direct {
        let point = touch.location(in: browser.stage)
        switch touch.phase {
        case .began:
          c.ui.suppressAddressTap = false
          if beginIsland(point) { return true }
          if c.controls { c.controls = false }
        case .moved:
          if islandPress != nil { dragIsland(point); return true }
        case .ended, .cancelled:
          if islandPress != nil {
            endIsland(touch.phase == .ended ? point : nil)
            return true
          }
        default: break
        }
      }
      return false
    }
    let p = browser.stage.convert(e.locationInWindow, from: nil)
    switch e.type {
    case .mouseMoved, .leftMouseDown, .leftMouseDragged, .leftMouseUp, .rightMouseDown, .otherMouseDown:
      if e.subtype == .touch {
        c.ui.touch = true
        // Some devices deliver only the compatibility mouse stream.
        // Never run a second drag alongside a captured direct contact.
        switch e.type {
        case .leftMouseDown where islandPress == nil:
          if beginIsland(p, event: e) { return true }
          if c.controls { c.controls = false }
        case .leftMouseDragged where islandPress?.event != nil:
          dragIsland(p)
          return true
        case .leftMouseUp where islandPress?.event != nil:
          endIsland(p)
          return true
        default: break
        }
        return islandPress != nil
      }
      if e.type != .leftMouseUp { c.ui.touch = false }
    default: break
    }
    switch e.type {
    case .mouseMoved:
      hover(at: p)
    case .rightMouseDown, .otherMouseDown:
      if c.controls && !c.draggable(p) { c.controls = false }
    case .leftMouseDown:
      if source == .touch { return false }
      c.ui.suppressAddressTap = false
      if beginIsland(p, event: e) { return true }
      if c.controls { c.controls = false }
      if !c.focused && c.drawer.open && !c.divider.contains(p) && !c.panel.contains(p) && !c.ui.layout.strip.contains(p)
        && !c.ui.layout.back.contains(p) && !c.ui.layout.more.contains(p)
      {
        browser.dismissDrawer()
        return true
      }
      pulled = false
      source = .mouseDrag
      mode = zone(p)
      start = p
      last = p
      previous = e.timestamp
      velocity = 0
      return mode == .divider || mode == .pane
    case .leftMouseDragged:
      if islandPress != nil { dragIsland(p); return true }
      guard source == .mouseDrag, let mode else { return false }
      if mode == .divider {
        resize(to: p)
        last = p
        return true
      }
      if mode == .pane {
        c.paneHeight = min(0.95, max(0.3, 1 - p.y / c.bounds.height))
        return true
      }
      if last == start && hypot(p.x - start.x, p.y - start.y) < 3 { return false }
      if abs(p.x - start.x) >= 3 { c.ui.suppressAddressTap = true }
      let consumed = move(dx: p.x - last.x, dy: p.y - last.y, at: e.timestamp)
      last = p
      return consumed
    case .leftMouseUp:
      if islandPress != nil { endIsland(p); return true }
      guard source == .mouseDrag else { return false }
      if mode == .divider && !pulled { browser.toggleSidebar() }
      let dragged = c.pager?.input != nil || c.drawer.tracking || mode == .divider || mode == .pane
      finish()
      return dragged
    case .scrollWheel:
      if touchPath != nil { return false }
      if !e.momentumPhase.isEmpty { return suppressMomentum }
      c.ui.touch = false
      if !e.hasPreciseScrollingDeltas {
        guard zone(p) == .strip, let model = c.model,
          let index = model.spaces.firstIndex(where: { $0.id == model.activeSpaceId })
        else { return false }
        let raw = abs(e.deltaX) > abs(e.deltaY) ? e.deltaX : e.deltaY
        let next = index - (raw > 0 ? 1 : raw < 0 ? -1 : 0)
        if model.spaces.indices.contains(next) && next != index {
          browser.switchSpace(model.spaces[next].id)
        }
        return true
      }
      if e.phase.isEmpty { return false }
      if e.phase.contains(.began) {
        if source != nil { finish() }
        last = p
        source = .precisionTrackpad
        mode = zone(p) ?? .page
        previous = e.timestamp
        velocity = 0
        suppressMomentum = false
      }
      guard source == .precisionTrackpad else { return false }
      if e.phase.contains(.ended) || e.phase.contains(.cancelled) {
        finish()
        return suppressMomentum
      }
      if mode == .page {
        return false
      }
      if mode == .divider { return false }
      let handled = move(dx: e.scrollingDeltaX, dy: e.scrollingDeltaY, at: e.timestamp)
      suppressMomentum = handled
      return handled
    default: break
    }
    return false
  }

  private func move(dx: Double, dy: Double, at time: Double) -> Bool {
    guard let source, let model = c.model, dx != 0 || dy != 0 else { return suppressMomentum }
    if mode == .strip && c.ui.layout.vertical && abs(dx) > abs(dy) && c.pager?.input == nil {
      mode = .spaces
    }
    let vertical = source == .touch ? touchVertical : mode == .strip && (c.ui.layout.vertical || abs(dy) > abs(dx))
    let along = vertical ? dy : dx
    if c.pager?.input == nil && !c.drawer.tracking {
      if mode == .drawer || (source != .touch && mode != .strip && abs(dy) > abs(dx)) {
        guard !c.sidebar, mode == .drawer || c.pill(at: last), c.pager == nil else {
          mode = .page
          return false
        }
        mode = .drawer
        browser.handle(.restore)
        browser.pool.beginTracking()
        c.drawer.begin()
      } else {
        guard mode == .tabs || mode == .spaces || mode == .strip else { return false }
        let scope: PagingScope = mode == .tabs ? .tabs : .spaces
        if let pager = c.pager, pager.scope != scope { return false }
        if c.pager == nil {
          let ids =
            scope == .tabs ? model.swipeIDs : model.spaces.map(\.id)
          let selected = scope == .tabs ? model.activeTabId ?? "" : model.activeSpaceId
          displayedTab = nil
          c.pager = Pager(scope: scope, ids: ids, selected: selected)
        }
        guard c.pager != nil else { return false }
        browser.pool.beginTracking()
        c.pager?.begin(source)
      }
    }
    let dt = time - previous
    if dt > 0 {
      let sample = (mode == .drawer ? dy * c.ui.layout.sign : along) / dt
      velocity = min(4500, max(-4500, velocity == 0 ? sample : 0.35 * velocity + 0.65 * sample))
    }
    previous = time
    if mode == .drawer {
      let travel = c.travel
      c.drawer.drag(stageDeltaY: dy * c.ui.layout.sign, travel: travel, extraTravel: c.ui.layout.extraTravel)
    } else {
      c.pager?.drag(source, stageDeltaX: along, geometry: geometry, multiple: mode == .strip)
      pan()
    }
    return true
  }
  private func pan() {
    if let pager = c.pager, pager.scope == .tabs {
      browser.pool.pan(pager)
      guard displayedTab != pager.current else { return }
      displayedTab = pager.current
      if let tab = c.model?.selectedSpace?.tabs.first(where: { $0.id == pager.current }) {
        let text = URL.web(tab.url)?.host ?? tab.title
        if c.text != text { c.text = text }
      }
    }
  }

  func finish() {
    endIsland(nil)
    let now = CACurrentMediaTime()
    if now - previous > 0.1 { velocity = 0 }
    if let source, c.pager?.input == source {
      c.pager?.end(source, stageVelocityX: velocity, geometry: geometry, at: now)
      wake()
    }
    if c.drawer.tracking {
      let travel = c.travel
      c.drawer.end(stageVelocityY: velocity, travel: travel, at: now)
      wake()
    }
    if c.resizing {
      c.collapsed = !c.ui.releaseSidebar()
      wake()
      browser.layout()
    }
    touchPath = nil
    mode = nil
    source = nil
  }

  func interrupt() {
    finish()
    c.pager = nil
    c.drawer = .init()
    browser.pool.endTracking()
    browser.refresh()
  }

  func setDrawer(_ open: Bool) {
    guard !c.sidebar, c.drawer.open != open else { return }
    browser.pool.beginTracking()
    c.drawer.setOpen(open, at: CACurrentMediaTime())
    wake()
  }

  @objc private func frame(_ display: CADisplayLink) {
    lastDisplay = CACurrentMediaTime()
    advance(display, at: lastDisplay)
  }

  private func advance(_ display: CADisplayLink, at time: Double) {
    if c.drawer.flying {
      c.drawer.frame(at: time)
      if !c.drawer.flying && browser.pool.tracking && c.pager == nil {
        Task { [weak browser] in
          guard let browser, !browser.c.drawer.tracking, !browser.c.drawer.flying,
            browser.c.pager == nil
          else { return }
          browser.pool.endTracking()
          browser.refresh()
        }
      }
    }
    if c.pager?.flying == true {
      let commit = c.pager?.frame(at: time)
      pan()
      if c.pager?.flying == false {
        Task { [weak browser] in
          guard let browser, !browser.closed, browser.c.pager?.input == nil,
            browser.c.pager?.flying == false
          else { return }
          browser.pool.endTracking()
          if let commit, commit.id != BrowserViewModel.newTabSlot {
            // Keep the settled slot on screen until Rust publishes the selection.
            do {
              try await browser.store.send(commit.scope == .tabs ? .activateTab(commit.id) : .switchSpace(commit.id))
              try await browser.ensureActiveTab()
            } catch { browser.report(error) }
            guard !browser.closed, browser.c.pager?.input == nil, browser.c.pager?.flying == false else { return }
          }
          browser.c.pager = nil
          browser.refresh()
          if commit?.id == BrowserViewModel.newTabSlot { browser.handle(.newTab) }
        }
      }
    }
    var moving = false
    if let current = browser.pool.current {
      current.scroll.frame(at: time)
      moving = current.scroll.progress != current.scroll.target
      if !c.sidebar && !c.focused && c.drawer.progress == 0 {
        c.scroll = current.scroll
      } else if c.scroll.progress != 0 {
        c.scroll = .init()
      }
    }
    if let previous = revealTime {
      let step = max(0, time - previous) / 0.18
      let amount = min(1, max(0, (c.ui.reveal ?? 0) + (c.controls ? step : -step)))
      c.ui.reveal = amount
      revealTime = amount == (c.controls ? 1 : 0) ? nil : time
    }
    c.ui.frame(at: time)
    browser.placeLights()
    if !moving && !browser.pool.tracking && !c.resizing { browser.clearance() }
    display.isPaused =
      revealTime == nil && !c.ui.moving && !moving && !c.drawer.flying && c.pager?.flying != true
  }
}
