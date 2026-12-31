import CoreGraphics
import Foundation

public struct ToolbarMotion: Sendable {
    public private(set) var vertical = false
    private var spring = Spring()
    private var previous: TimeInterval?
    public init() {}
    public var progress: Double { min(1, max(0, spring.value)) }
    public var flying: Bool { previous != nil }

    public mutating func resize(_ width: Double, at time: TimeInterval) {
        let target = width >= (vertical ? 325 : 350)
        guard target != vertical else { return }
        vertical = target
        previous = time
    }

    public mutating func frame(at time: TimeInterval) {
        guard let previous, time > previous else { return }
        let goal = vertical ? 1.0 : 0.0
        spring.advance(by: time - previous, toward: goal, frequency: 15)
        self.previous = time
        if abs(progress - goal) < 0.0005 && abs(spring.velocity) < 0.005 {
            spring = Spring(value: goal)
            self.previous = nil
        }
    }
}

/// All coordinates, including input regions, live in the stationary stage.
public struct PanelLayout: Equatable, Sendable {
    public let panel, list, handle, divider, bar, hit, suggestions, back, more, strip, forward: CGRect
    public let vertical, above, top, wide, merged: Bool
    public let openness, minimized, travel, extraTravel: CGFloat
    public let rail, lights: CGRect
    public let dock, turn, stripOffset, webTop, webBottom: CGFloat
    public static let radius: CGFloat = 22 + 10
    public let sideStrip: CGRect?
    public var stripStep: CGFloat { vertical ? 44 : min(76, max(44, strip.width / 2 - 18)) }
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
        // Symmetric landscape cutouts are not a reserved toolbar strip.
        let duo = !desktop && max(left, right) >= h && abs(left - right) >= h
        let side = left > right ? bounds.minX : safe.maxX
        sideStrip = duo ? CGRect(x: side, y: safe.minY, width: max(left, right), height: safe.height) : nil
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
        let item: CGFloat = duo ? min(64, max(left, right) - 8) : 60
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
        let compact = !desktop && bounds.height > bounds.width
        let end = safe.maxY - mix(compact ? 4 - pad : margin, margin, d)
        lights = CGRect(x: x, y: y + pad, width: col, height: h)
        let width = max(1, min(width, safe.width - 70))
        let room = max(1, safe.width - 2 * (margin + pad))
        let start = desktop && top ? lights.maxX + 6 : x + pad
        let group = max(1, min(420, safe.maxX - margin - pad - start))
        let gx = max(start, min(safe.midX - group / 2, safe.maxX - margin - pad - group))
        let bottom = end - pad - h
        let flank = duo || top ? 0 : gap
        let rest = CGRect(x: gx + flank, y: top ? y + pad : bottom,
                          width: max(1, group - 2 * flank), height: h)
        let restingPanel = CGRect(x: gx - pad, y: y, width: group + 2 * pad, height: max(h, end - y))
        // Room for one pin row, three ordinary rows, address, toolbar, grip and padding.
        let minimum: CGFloat = 48 + 3 * 48 + 2 * gap + 32 + 2 * pad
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
        let grip = 32 * (1 - d)
        handle = CGRect(x: panel.midX - 70, y: top ? panel.maxY - grip : panel.minY,
                        width: 140, height: grip)
        // AppKit needs a target clear of the resize border. On iOS only
        // draw a hint beside the page; the directional pan has its own range.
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
        let tools = duo ? 0 : gap * (top ? d * (1 - landing) : 1 - settle)
        let head = py + pad + lightRow + (top ? 0 : grip)
        let tail = pe - pad - tools - (top ? grip : 0)
        let listX = px + pad + reserve
        let listW = max(1, pw - 2 * pad - reserve)
        let listY = head + (top && !integrated ? gap : 0)
        let listEnd = tail - (!top && !integrated ? gap : 0)
        list = CGRect(x: listX + dx, y: listY + dy, width: listW, height: max(1, listEnd - listY))
        let spare = desktop && top ? max(0, col * d - reserve) : 0
        var target = CGRect(x: listX + spare, y: top ? head : tail - h, width: max(1, listW - spare), height: h)
        let fixed = Self.pinHeight(count: pins, height: list.height, active: integrated && activePin, lifted: d < 1)
        if integrated {
            let lo = top ? fixed : 0
            let hi = max(lo, list.height - 52 - (top ? 0 : fixed))
            let row = activePin ? (top ? fixed : list.height - fixed - 52)
                : max(lo, min(hi, activeRow?.minY ?? (top ? lo : hi)))
            target = CGRect(x: listX, y: listY + row, width: listW, height: 52)
        }
        let t = focus ? 0 : clamp(shrink) * (1 - o)
        minimized = t
        let mini = t >= 0.5
        let clearance: CGFloat = mini ? 32 : (!top && compact ? 56 : 70)
        webTop = top ? clearance : 0
        webBottom = top && (mini || duo) ? 0 : clearance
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
            let miniY = top ? safe.minY + 3 : safe.maxY - 27
            bar = CGRect(x: rect.midX - w / 2, y: mix(rect.minY, miniY, t),
                         width: w, height: mix(rect.height, 24, t))
        }
        hit = CGRect(x: rect.minX, y: top ? bar.minY : bar.maxY - rect.height,
                     width: rect.width, height: rect.height).union(bar).union(rect)
        suggestions = CGRect(x: bar.minX, y: above ? bar.minY - sh - 8 : bar.maxY + 8, width: bar.width, height: sh)

        // Back rises first. Fold toward the leading edge, move the square
        // above More, then unfold upward. Forward crops only the leading end.
        let statusEnd = status.height < safe.height / 2 ? status.maxY : 0
        let cameraEnd = safe.minY + 2 * max(left, right)
        let columnY = duo ? max(statusEnd, cameraEnd) + margin : y + pad + (desktop ? gap : 0)
        let tx = mix(gx, x + pad, sideOpen)
        let span = mix(group, width - 2 * pad, sideOpen)
        let center = duo ? side + max(left, right) / 2 : tx + col / 2 - pad
        let bw = mix(h, item, fold)
        let sx = mix(tx + gap, center - item / 2, fold)
        let sw = mix(max(h, span - 2 * gap), item, fold)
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

    public static func pinHeight(count: Int, height: CGFloat, active: Bool, lifted: Bool = false) -> CGFloat {
        guard count > 0 else { return 0 }
        let reserve: CGFloat = lifted ? 144 + (active ? 56 : 0) : (active ? 108 : 60)
        return min(CGFloat((count + 3) / 4) * 48, max(0, height - reserve))
    }

    public func slice(slot: Int, progress: CGFloat) -> CGRect {
        let offset = (CGFloat(slot) - progress) * (bar.width + 8)
        return bar.intersection(bar.offsetBy(dx: offset, dy: 0))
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
