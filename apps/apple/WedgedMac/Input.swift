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
  private var collapsedAt: CGFloat?
  private var edgeContact: CGPoint?
  private var geometry: PageGeometry {
    if mode == .strip { return .init(viewportWidth: c.ui.layout.stripStep, gap: 0) }
    return mode == .tabs ? c.tabGeometry : c.spaceGeometry
  }
  private func reveal(_ seconds: Double = 0) {
    hide?.cancel()
    hide = nil
    if seconds == 0 {
      withAnimation(.interactiveSpring()) { c.controls = true }
    } else {
      hide = Task { [weak self] in
        do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
        withAnimation(.interactiveSpring()) { self?.c.controls = false }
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
    // Standalone windows still need their traffic lights. A minimized top
    // capsule takes precedence wherever it overlaps the reveal area.
    if touch && !c.sidebar && p.x < 210 && p.y < 36 && !c.pill(at: p) { return .corner }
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
  private var gripOffset: CGFloat = 0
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
      if c.controls && !c.buttonRect.contains(point) { c.controls = false }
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
    case .strip: return vertical == c.ui.layout.vertical ? .strip : .page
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
      if target == .divider {
        gripOffset = c.sidebar ? origin.x - c.sidebarWidth - 8 : 0
        collapsedAt = c.collapsed ? origin.x : nil
      }
      previous = touchPan?.time ?? now
      velocity = 0
    }
    guard source == .touch, let mode else { return }
    TouchProbe.shared?.log("\(path) state=changed zone=\(mode)", point)
    switch mode {
    case .corner:
      if point.y - start.y > 16 && !c.controls { reveal() }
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
    pulled = true
    if !c.resizing { c.resizing = true }
    let wasCollapsed = c.collapsed
    if c.collapsed {
      let origin = min(collapsedAt ?? start.x, point.x)
      collapsedAt = origin
      guard point.x > origin + 3 else { return }
      // Re-anchor the contact at the minimum width on reversal. Even when
      // the finger is still inside that width, each further point grows it.
      gripOffset = min(0, point.x - 8 - 216)
      c.sidebarWidth = max(216, min(460, point.x - 8))
      c.collapsed = false
    } else if point.x < 130 && point.x < last.x && point.x - gripOffset <= 224 {
      collapsedAt = point.x
      c.collapsed = true
    } else {
      let width = min(460, max(216, point.x - gripOffset - 8))
      if c.sidebarWidth != width { c.sidebarWidth = width }
    }
    if wasCollapsed != c.collapsed { browser.placeLights() }
  }

  func receive(_ e: NSEvent) -> Bool {
    if e.type == .directTouch {
      c.ui.touch = true
      // WebKit and the title bar can take the pan before the stage recognizer begins.
      // Observe the original contact without consuming the window's event stream.
      for touch in e.touches(matching: .any, in: nil) where touch.type == .direct {
        let point = touch.location(in: browser.stage)
        switch touch.phase {
        case .began:
          c.ui.suppressAddressTap = false
          edgeContact = zone(point, touch: true) == .corner ? point : nil
          if c.controls && !c.buttonRect.contains(point) { c.controls = false }
        case .moved:
          if let edgeContact, point.y - edgeContact.y >= 16, !c.controls { reveal() }
        case .ended, .cancelled:
          if edgeContact != nil && c.controls { reveal(3) }
          edgeContact = nil
        default: break
        }
      }
      return false
    }
    switch e.type {
    case .mouseMoved, .leftMouseDown, .leftMouseDragged, .leftMouseUp, .rightMouseDown, .otherMouseDown:
      if e.subtype == .touch {
        c.ui.touch = true
        return false
      }
      if e.type != .leftMouseUp { c.ui.touch = false }
    default: break
    }
    let p = browser.stage.convert(e.locationInWindow, from: nil)
    switch e.type {
    case .mouseMoved, .mouseExited:
      if !c.sidebar && e.type == .mouseMoved
        && ((p.y < 14 && p.x < 210) || (c.controls && c.buttonRect.contains(p)))
      {
        reveal()
      } else if c.controls && hide == nil {
        reveal(0.32)
      }
    case .leftMouseDown:
      if source == .touch { return false }
      c.ui.suppressAddressTap = false
      if c.controls && !c.buttonRect.contains(p) { c.controls = false }
      if c.draggable(p) || (p.y < 8 && !c.buttonRect.contains(p) && !c.focused && !c.sidebar)
      {
        browser.window?.performDrag(with: e)
        return true
      }
      if !c.focused && c.drawer.open && !c.divider.contains(p) && !c.panel.contains(p) && !c.ui.layout.strip.contains(p)
        && !c.ui.layout.back.contains(p) && !c.ui.layout.more.contains(p)
      {
        browser.dismissDrawer()
        return true
      }
      pulled = false
      source = .mouseDrag
      mode = zone(p)
      gripOffset = 0
      collapsedAt = nil
      start = p
      last = p
      previous = e.timestamp
      velocity = 0
      return mode == .divider || mode == .pane
    case .leftMouseDragged:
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
    if mode == .corner && c.controls { reveal(3) }
    if c.resizing {
      c.resizing = false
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
    edgeContact = nil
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
    c.ui.frame(at: time)
    if !moving && !browser.pool.tracking && !c.resizing { browser.clearance() }
    display.isPaused =
      !c.ui.moving && !moving && !c.drawer.flying && c.pager?.flying != true
  }
}
