import CoreGraphics
import Foundation

public struct ToolbarMotion: Sendable {
    public private(set) var vertical = false
    // A reversible clock gives each half of the turn equal screen time.
    // A spring spent most of the animation on the last few pixels.
    private var phase = 0.0
    private var previous: TimeInterval?
    public init() {}
    public var progress: Double { phase * phase * (3 - 2 * phase) }
    public var flying: Bool { previous != nil }

    public mutating func resize(_ width: Double, at time: TimeInterval) {
        let target = width >= (vertical ? 325 : 350)
        guard target != vertical else { return }
        vertical = target
        previous = time
    }

    public mutating func frame(at time: TimeInterval) {
        guard let previous, time > previous else { return }
        let delta = (time - previous) / 0.6
        phase = min(1, max(0, phase + (vertical ? delta : -delta)))
        self.previous = phase == (vertical ? 1 : 0) ? nil : time
    }
}

/// All coordinates, including input regions, live in the stationary stage.
public struct PanelLayout: Equatable, Sendable {
    public let panel, list, handle, divider, bar, hit, suggestions, back, more, strip, forward: CGRect
    public let vertical, above, top, wide, merged: Bool
    public let openness, minimized, travel, extraTravel: CGFloat
    public let rail, lights: CGRect
    public let dock, turn, stripOffset, documentTop, webTop, webBottom: CGFloat
    public static let radius: CGFloat = 22 + 10
    public let sideStrip: CGRect?
    public let stripCell, stripShellWidth: CGFloat
    public var stripStep: CGFloat { vertical ? 44 : stripCell }
    public var hasStrip: Bool { sideStrip != nil || openness > 0 || top }

    /// Move adjacent items around the outside of the folded cell. The
    /// selected cell remains centered, including during a mid-turn reversal.
    public func stripPosition(_ distance: CGFloat) -> CGPoint {
        let x = min(1, max(0, (0.55 - turn) * 20))
        let y = min(1, max(0, (turn - 0.45) * 20))
        return CGPoint(x: distance * stripCell * x, y: distance * 44 * y + stripOffset)
    }
    public var sign: CGFloat { top ? -1 : 1 }

    public init(
        bounds: CGRect, safe: CGRect, wide: Bool, desktop: Bool,
        width: CGFloat, open: CGFloat, morph: CGFloat, top: Bool, integrated: Bool,
        activeRow: CGRect?, focus: Bool, keyboard: CGFloat?, shrink: CGFloat,
        canForward: Bool, island: Bool, suggestionCount: Int, status: CGRect = .zero, pose: CGFloat? = nil, pins: Int = 0, activePin: Bool = false, expansion: CGFloat = 0, compactWidth: CGFloat = 80
    ) {
        func clamp(_ x: CGFloat) -> CGFloat { max(0, min(1, x)) }
        func mix(_ a: CGFloat, _ b: CGFloat, _ t: CGFloat) -> CGFloat { a + (b - a) * t }
        let h: CGFloat = 44
        let margin: CGFloat = 8
        let left = safe.minX - bounds.minX
        let right = bounds.maxX - safe.maxX
        // Only a reserved status strip carries tools. A camera inset alone
        // must never turn the toolbar into a second rail.
        let stripWidth = left > right ? left : right
        let duo = !desktop && status.height > 0 && abs(left - right) >= h
        let side = left > right ? bounds.minX : safe.maxX
        sideStrip = duo ? CGRect(x: side, y: safe.minY, width: stripWidth, height: safe.height) : nil
        self.top = top
        self.wide = wide
        let d = wide ? clamp(pose ?? 1) : 0
        let o = clamp(open)
        let sideOpen = d * o
        dock = d
        openness = o
        let pad: CGFloat = 10
        let gap: CGFloat = 52
        let col: CGFloat = 80
        let item: CGFloat = duo ? min(64, stripWidth - 8) : 60
        let b = duo ? 1 : clamp(morph) * sideOpen
        turn = b
        let fold = clamp(b * 2)
        let unfold = clamp(b * 2 - 1)
        vertical = b >= 0.5
        let settle = clamp((b - 0.8) * 5)
        let landing = duo ? 1 : clamp((morph - 0.8) * 5)
        let reserve = duo ? 0 : col * clamp(morph * 5) * sideOpen
        let x = safe.minX + margin
        let y = safe.minY + margin
        // One physical inset for all floating controls. The safe area
        // constrains horizontal placement, never the bottom anchor.
        let outer = margin + pad
        let room = max(1, safe.width - 2 * outer)
        let spanWidth = min(420, room)
        let controls = CGRect(x: safe.midX - spanWidth / 2, y: bounds.maxY - outer - h,
                              width: spanWidth, height: h)
        let bottom = controls.minY
        let end = controls.maxY + pad
        lights = CGRect(x: x, y: y + pad, width: col, height: h)
        let width = max(1, min(width, safe.width - 70))
        // Window controls constrain only the top field and its drawer.
        let start = desktop && top ? lights.maxX + 6 : safe.minX + outer
        let gx = max(start, controls.minX)
        let group = max(1, controls.maxX - gx)
        let flank = duo || top ? 0 : gap
        let rest = CGRect(x: gx + flank, y: top ? y + pad : bottom,
                          width: max(1, group - 2 * flank), height: h)
        let restingPanel = CGRect(x: gx - pad, y: y, width: group + 2 * pad, height: max(h, end - y))
        // Budget the New Tab button separately, including when a merged
        // pinned selection unfolds a 52pt row and its 4pt gap.
        let minimum = TabListMetrics.minimumHeight + gap + 32 + 2 * pad
        let shortfall = max(0, minimum - restingPanel.height)
        let low = min(restingPanel.height, max(minimum, bounds.height * 0.4))
        let remaining = restingPanel.height - low
        extraTravel = remaining >= h ? remaining : 0
        let inset = remaining - min(extraTravel, max(0, expansion))
        let liftedY = y + (top ? 0 : inset)
        let liftedEnd = end - (top ? inset : 0)
        let fromEdge = top ? end - bounds.minY : bounds.maxY - y
        travel = fromEdge - remaining + 24
        let dx = (o - 1) * (x - bounds.minX + width + 28) * d
        let dy = (1 - o) * travel * (top ? -1 : 1) * (1 - d)
        let px = mix(restingPanel.minX, x, d)
        let py = mix(liftedY, y, d)
        let pe = mix(liftedEnd, end, d)
        let pw = mix(restingPanel.width, width, d)
        panel = CGRect(x: px + dx, y: py + dy, width: pw, height: max(h, pe - py))
        // Compress empty space first on short screens. Keep the handle
        // centered inside the grip band and the toolbar at its resting anchor.
        let squeeze = clamp(shortfall / (20 + 6 + 2 * (gap - h))) * (1 - d)
        let grip = 32 * (1 - d) - 20 * squeeze
        let innerPad = pad - 6 * squeeze
        let rowGap = mix(gap, h, squeeze)
        // The top drawer can reach the stationary bottom toolbar on a
        // short screen or at its high detent. Keep its grip above the tools.
        let overlap = top && !duo ? max(0, rowGap - inset) * (1 - d) : 0
        // AppKit needs a target clear of the resize border. On iOS the
        // collapsed sidebar uses the directional pan's own range.
        let restingGrip = desktop ? safe.minX + 28 : max(bounds.minX + 4, safe.minX - 5)
        let gripX = mix(restingGrip, x + width, sideOpen)
        let gripHeight = min(144, safe.height * 0.55)
        divider = wide ? CGRect(x: gripX - (sideOpen > 0.5 ? 9 : 22),
                                y: safe.midY - gripHeight / 2,
                                width: sideOpen > 0.5 ? 24 : 44, height: gripHeight) : .zero
        rail = duo ? sideStrip! : CGRect(x: panel.minX, y: panel.minY, width: reserve, height: panel.height)

        // Advance both ends of the list on the same clock. Its pinned block
        // and traffic-light clearance are outside the scroll viewport.
        let lightRow: CGFloat = desktop && (integrated || !top) ? gap * d * (1 - landing) : 0
        let tools = duo ? 0 : overlap + rowGap * (top ? d * (1 - landing) : 1 - settle)
        let head = py + lightRow + (top ? pad : innerPad + grip)
        let tail = pe - tools - (top ? innerPad + grip : pad)
        let gripEnd = top && !duo ? min(panel.maxY, bottom) : panel.maxY
        let handleHeight = top ? min(grip, max(0, gripEnd - (tail + dy))) : grip
        handle = CGRect(x: panel.midX - 70, y: top ? gripEnd - handleHeight : panel.minY,
                        width: 140, height: handleHeight)
        let listX = px + pad + reserve
        let listW = max(1, pw - 2 * pad - reserve)
        let listY = head + (top && !integrated ? rowGap : 0)
        let listEnd = tail - (!top && !integrated ? rowGap : 0)
        list = CGRect(x: listX + dx, y: listY + dy, width: listW, height: max(1, listEnd - listY))
        let spare = desktop && top ? max(0, col * d - reserve) : 0
        var target = CGRect(x: listX + spare, y: top ? head : tail - h, width: max(1, listW - spare), height: h)
        if integrated {
            let metrics = TabListMetrics(height: list.height, desktop: desktop, top: top, lifted: d < 1,
                                         pins: pins, merged: true, activePin: activePin)
            target = CGRect(x: listX, y: listY + metrics.dockedY(activeRow), width: listW, height: 52)
        }
        let t = focus ? 0 : clamp(shrink) * (1 - o)
        minimized = t
        let mini = t >= 0.5
        let miniHeight: CGFloat = 24
        let bottomContentEdge = controls.maxY - (mini ? miniHeight : h)
        documentTop = top ? outer + h + margin : 0
        webTop = top && mini ? 32 : documentTop
        webBottom = top && (mini || duo) ? 0 : max(0, safe.maxY - bottomContentEdge + margin)
        merged = integrated && o > 0.5 && !focus
        let rect = CGRect(
            x: mix(rest.minX, target.minX, o), y: mix(rest.minY, target.minY, o),
            width: mix(rest.width, target.width, o), height: mix(h, target.height, o))
        let ceiling = y + (desktop && (island || sideOpen > 0) && rect.minX < lights.maxX ? gap : 0)
        let floor = max(ceiling + h, min(safe.maxY, keyboard ?? safe.maxY) - margin)
        let sh = min(252, CGFloat(suggestionCount) * 56 + 12, max(0, floor - ceiling - h - 8))
        above = rect.midY > (ceiling + floor) / 2
        if focus {
            let editWidth = min(560, room)
            let editX = d > 0 ? rect.minX : max(start, safe.midX - editWidth / 2)
            let low = ceiling + (above && suggestionCount > 0 ? sh + 8 : 0)
            let high = floor - h - (!above && suggestionCount > 0 ? sh + 8 : 0)
            bar = CGRect(x: editX, y: max(low, min(high, rect.minY)),
                         width: max(1, min(editWidth, safe.maxX - editX - margin)), height: h)
        } else {
            let miniWidth = min(rect.width, max(44, compactWidth))
            let w = mix(rect.width, miniWidth, t)
            let miniY = top ? safe.minY + 3 : controls.maxY - miniHeight
            bar = CGRect(x: rect.midX - w / 2, y: mix(rect.minY, miniY, t),
                         width: w, height: mix(rect.height, miniHeight, t))
        }
        hit = CGRect(x: rect.minX, y: top ? bar.minY : bar.maxY - rect.height,
                     width: rect.width, height: rect.height).union(bar).union(rect)
        suggestions = CGRect(x: bar.minX, y: above ? bar.minY - sh - 8 : bar.maxY + 8, width: bar.width, height: sh)

        // Back rises first. Fold toward the leading edge, move the square
        // above More, then unfold upward. Forward crops only the leading end.
        let statusEnd = status.height < safe.height / 2 ? status.maxY : 0
        let cameraEnd = safe.minY + 2 * stripWidth
        let columnY = duo ? max(statusEnd, cameraEnd) + margin : y + pad + (desktop ? gap : 0)
        let tx = mix(controls.minX, safe.minX + outer, sideOpen)
        let span = mix(controls.width, width - 2 * pad, sideOpen)
        let center = duo ? side + stripWidth / 2 : tx + col / 2 - pad
        let bw = mix(h, item, fold)
        let sx = mix(tx + gap, center - item / 2, fold)
        stripShellWidth = max(h, span - 2 * gap)
        let sw = mix(stripShellWidth, item, fold)
        let horizontalCell = min(76, max(44, stripShellWidth / 2 - 18))
        stripCell = mix(horizontalCell, item, fold)
        let rise = clamp((fold - 0.32) * 1.9)
        back = CGRect(x: mix(tx, center - item / 2, fold), y: mix(bottom, columnY, rise), width: bw, height: h)
        forward = CGRect(x: center - item / 2, y: columnY + gap, width: item, height: h)
        let liftSquare = clamp(unfold * 3)
        let follow = clamp((unfold - 0.34) * 3)
        more = CGRect(x: mix(sx + sw + 8, center - item / 2, follow), y: bottom,
                      width: mix(h, item, follow), height: h)
        let stripEnd = bottom + h - gap * liftSquare
        let available = max(h, bottom - 8 - columnY - gap)
        let crop = canForward ? min(gap, max(0, (available - h) / 2)) * unfold : 0
        let stripHeight = mix(h, available, unfold) - crop
        strip = CGRect(x: sx, y: stripEnd - stripHeight, width: sw, height: stripHeight)
        stripOffset = -crop / 2
    }

    /// UIKit mirrors the camera inset onto both sides of a landscape
    /// phone. Preserve actual asymmetric insets and non-phone safe areas.
    public static func phoneSafeArea(_ safe: CGRect, in bounds: CGRect, cameraOnLeft: Bool) -> CGRect {
        let left = safe.minX - bounds.minX
        let right = bounds.maxX - safe.maxX
        guard bounds.width > bounds.height, left > 0, abs(left - right) < 1 else { return safe }
        return CGRect(x: cameraOnLeft ? safe.minX : bounds.minX, y: safe.minY,
                      width: bounds.width - (cameraOnLeft ? left : right), height: safe.height)
    }

    public func slice(slot: Int, progress: CGFloat) -> CGRect {
        let offset = (CGFloat(slot) - progress) * (bar.width + 8)
        return bar.intersection(bar.offsetBy(dx: offset, dy: 0))
    }
}

/// Vertical metrics local to one space, shared by rendering and hit testing.
public struct TabListMetrics: Equatable, Sendable {
    public static let newTabHeight: CGFloat = 40
    static let minimumHeight: CGFloat = 48 + 3 * 48 + newTabHeight + 56
    public let pinHeight, rowHeight, origin, viewport: CGFloat
    private let top, activePin: Bool

    public init(height: CGFloat, desktop: Bool, top: Bool, lifted: Bool,
                pins: Int, merged: Bool, activePin: Bool) {
        self.top = top
        self.activePin = merged && activePin
        let desiredPins = CGFloat((pins + 3) / 4) * 48
        let address: CGFloat = merged ? 56 : 0
        let available = height - min(48, desiredPins) - Self.newTabHeight - address
        let standard: CGFloat = desktop ? 36 : 44
        rowHeight = lifted ? min(standard, max(36, floor(available / 3) - 4)) : standard
        let reserve = lifted ? 3 * (rowHeight + 4) + Self.newTabHeight + address : (self.activePin ? 108 : 60)
        pinHeight = min(desiredPins, max(0, height - reserve))
        let fixed = pinHeight + (self.activePin ? 56 : 0)
        viewport = max(1, height - fixed)
        origin = top ? fixed : 0
    }

    public func row(index: Int?, count: Int, scrollY: CGFloat) -> CGRect? {
        if activePin { return CGRect(x: 0, y: top ? origin - 56 : viewport + 4, width: 1, height: 52) }
        guard let index else { return nil }
        let step = rowHeight + 4
        let content = CGFloat(count - 1) * step + 56 + Self.newTabHeight
        let gravity = top ? 0 : max(0, viewport - content)
        let y = origin + gravity + CGFloat(index) * step - max(0, scrollY)
        return CGRect(x: 0, y: y, width: 1, height: 52)
    }

    public func dockedY(_ row: CGRect?) -> CGFloat {
        if activePin { return top ? origin - 56 : viewport + 4 }
        let bottom = max(origin, origin + viewport - 52)
        return max(origin, min(bottom, row?.minY ?? (top ? origin : bottom)))
    }
}

/// When a merged row sticks, the remaining list ends at its inner edge.
public struct RowOcclusion: Equatable, Sendable {
    public let head, tail, start, end: CGFloat

    public init(row: CGRect?, origin: CGFloat, height: CGFloat, overflow: CGPoint) {
        let up = row.map { origin - $0.minY } ?? 0
        let down = row.map { $0.maxY - origin - height } ?? 0
        head = up > 0 ? 52 : 0
        tail = down > 0 && up <= 0 ? 52 : 0
        start = head > 0 ? up : overflow.x
        end = tail > 0 ? down : overflow.y
    }
}
