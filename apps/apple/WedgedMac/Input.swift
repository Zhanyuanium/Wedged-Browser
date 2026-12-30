import SwiftUI
import WedgedCoreBridge
import WedgedMotion

final class BrowserWindow: NSWindow {
  weak var browser: Browser?
  override var canBecomeKey: Bool { true }
  override var canBecomeMain: Bool { true }
  override func sendEvent(_ event: NSEvent) {
    if browser?.input.receive(event) != true { super.sendEvent(event) }
  }
}

@MainActor final class Input: NSObject, NSGestureRecognizerDelegate {
  unowned let browser: Browser
  var c: Chrome { browser.c }
  private enum Mode { case tabs, spaces, strip, drawer, divider, pane, page, corner }
  private var hide: Task<Void, Never>?
  private var pulled = false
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

  private func zone(_ p: CGPoint) -> Mode? {
    guard !c.focused, !c.standalone else { return nil }
    if c.wide && browser.store.sidebarCollapsible && c.divider.contains(p) { return .divider }
    if !c.wide && c.pane != nil && abs(p.y - c.tools.minY) <= 10 { return .pane }
    let g = c.ui.layout
    if c.ui.showStrip && g.strip.contains(p) { return .strip }
    if c.pill(at: p) { return c.ui.open > 0.5 ? .spaces : .tabs }
    if !c.sidebar && c.ui.open > 0 && g.handle.contains(p) { return .drawer }
    if c.ui.open > 0 && c.panel.contains(p) { return .spaces }
    return nil
  }

  // Let AppKit hit-test and dispatch every touch, including taps, text
  // selection and WebKit pans. Claim only directional chrome gestures.
  private var contact = CGPoint.zero
  func installTouch() {
    let pan = NSPanGestureRecognizer(target: self, action: #selector(touchPan(_:)))
    pan.maximumNumberOfTouches = 1
    pan.allowedTouchTypes = [.direct]
    pan.delegate = self
    browser.stage.addGestureRecognizer(pan)
  }

  func gestureRecognizer(_ gestureRecognizer: NSGestureRecognizer,
                         shouldAttemptToRecognizeWith event: NSEvent) -> Bool {
    event.type == .directTouch
  }

  func gestureRecognizer(_ gestureRecognizer: NSGestureRecognizer, shouldReceive touch: NSTouch) -> Bool {
    guard touch.type == .direct else { return false }
    contact = touch.location(in: browser.stage)
    return zone(contact) != nil || corner(contact)
  }

  private func corner(_ p: CGPoint) -> Bool {
    !c.sidebar && !c.focused && p.x < 210 && p.y < 18
  }

  func gestureRecognizerShouldBegin(_ gestureRecognizer: NSGestureRecognizer) -> Bool {
    guard let pan = gestureRecognizer as? NSPanGestureRecognizer else { return false }
    let v = pan.velocity(in: browser.stage)
    let horizontal = abs(v.x) > abs(v.y)
    if corner(contact) { return true }
    switch zone(contact) {
    case .spaces, .tabs: return horizontal || (!c.sidebar && c.pill(at: contact))
    case .strip: return c.ui.layout.vertical != horizontal
    case .drawer, .pane: return !horizontal
    case .divider: return horizontal
    default: return false
    }
  }

  @objc private func touchPan(_ pan: NSPanGestureRecognizer) {
    if pan.state == .began {
      source = .touch
      mode = corner(contact) ? .corner : zone(contact)
      start = contact
      last = contact
      previous = CACurrentMediaTime()
      velocity = 0
    }
    guard source == .touch else { return }
    let point = pan.location(in: browser.stage)
    switch mode {
    case .corner:
      if max(point.y - start.y, point.x - start.x) > 16 { reveal(); reveal(3) }
    case .divider: resize(to: point)
    case .pane: c.paneHeight = min(0.95, max(0.3, 1 - point.y / c.bounds.height))
    default:
      _ = move(dx: point.x - last.x, dy: point.y - last.y, at: CACurrentMediaTime())
    }
    last = point
    if [.ended, .cancelled, .failed].contains(pan.state) { finish() }
  }

  private func resize(to point: CGPoint) {
    pulled = true
    if c.collapsed && point.x > start.x + 3 { c.collapsed = false }
    if point.x < 130 && point.x < start.x - 3 { c.collapsed = true }
    if point.x >= 188 { c.sidebarWidth = min(460, max(216, point.x - 8)) }
    browser.layout()
  }

  func receive(_ e: NSEvent) -> Bool {
    if e.type == .directTouch {
      c.ui.touch = true
      return false
    }
    let p = browser.stage.convert(e.locationInWindow, from: nil)
    switch e.type {
    case .mouseMoved, .mouseExited:
      if e.type == .mouseMoved { c.ui.touch = false }
      if !c.sidebar && e.type == .mouseMoved
        && ((p.y < 14 && p.x < 210) || (c.controls && c.buttonRect.contains(p)))
      {
        reveal()
      } else if c.controls && hide == nil {
        reveal(0.32)
      }
    case .leftMouseDown:
      if source == .touch { return false }
      c.ui.touch = e.subtype == .touch
      if c.controls && !c.buttonRect.contains(p) { c.controls = false }
      if !c.ui.touch
        && (c.draggable(p) || (p.y < 8 && !c.buttonRect.contains(p) && !c.focused && !c.sidebar))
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
      start = p
      last = p
      previous = e.timestamp
      velocity = 0
      return mode == .divider || mode == .pane
    case .leftMouseDragged:
      guard source == .mouseDrag, let mode else { return false }
      if mode == .divider {
        resize(to: p)
        return true
      }
      if mode == .pane {
        c.paneHeight = min(0.95, max(0.3, 1 - p.y / c.bounds.height))
        return true
      }
      if last == start && hypot(p.x - start.x, p.y - start.y) < 3 { return false }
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
    let vertical = mode == .strip && c.ui.layout.vertical
    let along = vertical || (mode == .strip && abs(dy) > abs(dx)) ? dy : dx
    if c.pager?.input == nil && !c.drawer.tracking {
      if mode == .drawer || (mode != .strip && abs(dy) > abs(dx)) {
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
      c.drawer.drag(stageDeltaY: dy * c.ui.layout.sign, travel: travel)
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
    mode = nil
    source = nil
  }

  func setDrawer(_ open: Bool) {
    guard !c.sidebar, c.drawer.open != open else { return }
    let travel = c.travel
    browser.pool.beginTracking()
    c.drawer.begin()
    c.drawer.end(stageVelocityY: travel * (open ? -6 : 6), travel: travel, at: CACurrentMediaTime())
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
          browser.c.pager = nil
          browser.pool.endTracking()
          if commit?.id == BrowserViewModel.newTabSlot {
            browser.handle(.newTab)
          } else if let commit {
            browser.send(commit.scope == .tabs ? .activateTab(commit.id) : .switchSpace(commit.id))
          } else {
            browser.refresh()
          }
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
    if !moving { browser.clearance() }
    display.isPaused =
      !c.ui.moving && !moving && !c.drawer.flying && c.pager?.flying != true
  }
}
