import SwiftUI
import WedgedMotion

final class BrowserWindow: NSWindow {
  weak var browser: Browser?
  override var canBecomeKey: Bool { true }
  override var canBecomeMain: Bool { true }
  override func sendEvent(_ event: NSEvent) {
    if browser?.input.receive(event) != true { super.sendEvent(event) }
  }
}

@MainActor final class Input: NSObject {
  unowned let browser: Browser
  var c: Chrome { browser.c }
  private enum Mode { case tabs, spaces, drawer, divider, pane, page }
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
    watchdog?.cancel()
    watchdog = nil
    link?.invalidate()
    link = nil
  }

  private func zone(_ p: CGPoint) -> Mode? {
    guard !c.focused, !c.standalone else { return nil }
    if c.sidebar && c.divider.contains(p) { return .divider }
    if !c.wide && c.pane != nil && abs(p.y - c.tools.minY) <= 10 { return .pane }
    if c.pill(at: p) { return .tabs }
    if let key = c.region(at: p), key.hasPrefix("row") || key == "strip" { return .spaces }
    return nil
  }

  func receive(_ e: NSEvent) -> Bool {
    let p = browser.stage.convert(e.locationInWindow, from: nil)
    switch e.type {
    case .mouseMoved, .mouseExited:
      let show = e.type == .mouseMoved && (p.y < 8 || c.controls && p.y < 52)
      if show != c.controls { withAnimation(.interactiveSpring()) { c.controls = show } }
      let hover = c.collapsed && c.wide && (p.x < 5 || c.hover && p.x < c.sidebarWidth + 10)
      if c.hover != hover { c.hover = hover }
    case .leftMouseDown:
      if c.draggable(p) || (p.y < 8 && !c.buttonRect.contains(p) && !c.focused && !c.sidebar) {
        browser.window?.performDrag(with: e)
        return true
      }
      if c.drawer.open && !c.panel.contains(p) {
        browser.dismissDrawer()
        return true
      }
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
        c.sidebarWidth = min(420, max(220, p.x))
        browser.layout()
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
      let dragged = c.pager?.input != nil || c.drawer.tracking || mode == .divider || mode == .pane
      finish()
      return dragged
    case .scrollWheel:
      if !e.momentumPhase.isEmpty { return suppressMomentum }
      if !e.hasPreciseScrollingDeltas || e.phase.isEmpty { return false }
      if e.phase.contains(.began) {
        if source != nil { finish() }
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
      let handled = move(dx: e.scrollingDeltaX, dy: e.scrollingDeltaY, at: e.timestamp)
      suppressMomentum = handled
      return handled
    default: break
    }
    return false
  }

  private func move(dx: Double, dy: Double, at time: Double) -> Bool {
    guard let source, let model = c.model, dx != 0 || dy != 0 else { return suppressMomentum }
    if c.pager?.input == nil && !c.drawer.tracking {
      if abs(dy) > abs(dx) {
        if mode == .spaces {
          mode = .page
          return false
        }
        guard mode == .tabs, c.pager == nil else { return false }
        mode = .drawer
        browser.pool.beginTracking()
        c.drawer.begin()
      } else {
        guard mode == .tabs || mode == .spaces else { return false }
        let scope: PagingScope = mode == .tabs ? .tabs : .spaces
        if let pager = c.pager, pager.scope != scope { return false }
        if c.pager == nil {
          let ids =
            scope == .tabs ? model.selectedSpace?.tabs.map(\.id) ?? [] : model.spaces.map(\.id)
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
      let sample = (mode == .drawer ? dy : dx) / dt
      velocity = min(4500, max(-4500, velocity == 0 ? sample : 0.35 * velocity + 0.65 * sample))
    }
    previous = time
    if mode == .drawer {
      let travel = c.travel
      c.drawer.drag(stageDeltaY: dy, travel: travel)
    } else {
      let geometry = mode == .tabs ? c.tabGeometry : c.spaceGeometry
      c.pager?.drag(source, stageDeltaX: dx, geometry: geometry)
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
      let geometry = c.pager?.scope == .spaces ? c.spaceGeometry : c.tabGeometry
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
    guard !c.wide, c.drawer.open != open else { return }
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
          if let commit {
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
      if !c.wide && c.drawer.progress == 0 {
        c.scroll = current.scroll
      } else if c.scroll.progress != 0 {
        c.scroll = .init()
      }
    }
    display.isPaused = !moving && !c.drawer.flying && c.pager?.flying != true
  }
}
