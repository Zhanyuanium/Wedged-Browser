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
    public let openness, minimized, travel: CGFloat
    public let sideStrip: CGRect?
    public var stripStep: CGFloat { vertical ? 44 : min(76, max(44, strip.width / 2 - 18)) }
    public var sign: CGFloat { top ? -1 : 1 }

    public init(
        bounds: CGRect, safe: CGRect, wide: Bool, desktop: Bool,
        width: CGFloat, open: CGFloat, morph: CGFloat, top: Bool, integrated: Bool,
        activeRow: CGRect?, focus: Bool, keyboard: CGFloat?, shrink: CGFloat,
        canForward: Bool, island: Bool, suggestionCount: Int, status: CGRect = .zero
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
        openness = open
        let b = duo ? 1 : wide ? morph : 0
        let fold = clamp(b * 2)
        let unfold = clamp(b * 2 - 1)
        vertical = b >= 0.5
        let col: CGFloat = desktop ? 84 : 60
        let reserve = duo ? 0 : col * clamp(b * 8)
        let lights: CGFloat = desktop && (wide || island) ? 52 : 0
        let y0 = safe.minY + margin
        let bottom = safe.maxY - margin - h
        let narrowGap = max(64, safe.height * 0.15)
        let x = safe.minX + margin
        let w = wide ? min(width, safe.width - 70) : safe.width - 2 * margin
        let y = y0 + (!wide && !top ? narrowGap : 0)
        let end = safe.maxY - margin - (!wide && top ? narrowGap : 0)
        let dx = wide ? (open - 1) * (w + 20) : 0
        let dy = wide ? 0 : (1 - open) * (top ? bounds.minY - end - 24 : bounds.maxY - y + 24)
        panel = CGRect(x: x + dx, y: y + dy, width: w, height: max(h, end - y))
        handle =
            wide
            ? .zero
            : CGRect(
                x: panel.midX - 50, y: top ? panel.maxY - 28 : panel.minY,
                width: 100, height: 28)
        divider = wide ? CGRect(x: safe.minX + w * open, y: safe.minY, width: 16, height: safe.height) : .zero
        let padding: CGFloat = 10
        let row = duo || (!wide && top) ? 0 : 52 * (1 - clamp((unfold - 0.65) / 0.35))
        let listX = x + padding + reserve
        let listW = max(1, w - reserve - 2 * padding)
        let head = y + padding + (!wide && !top ? 24 : 0)
        let tail = end - padding - row - (!wide && top ? 24 : 0)
        let listY = head + (top && !integrated ? 52 : lights * (1 - clamp(b * 8)))
        let listEnd = tail - (!top && !integrated ? 52 : 0)
        list = CGRect(x: listX + dx, y: listY + dy, width: listW, height: max(1, listEnd - listY))
        let spare = desktop && (wide || island) && top && !integrated ? col - reserve : 0
        var dock = CGRect(x: listX + spare, y: top ? head : tail - h, width: max(1, listW - spare), height: h)
        if integrated {
            let ry = activeRow?.minY ?? (top ? 0 : list.height - 52)
            dock = CGRect(x: listX, y: listY + max(0, min(list.height - 52, ry)), width: listW, height: 52)
        }
        let restingWidth = min(safe.width - 28, 460)
        let groupX = safe.midX - restingWidth / 2
        let flank: CGFloat = duo || top ? 0 : 52
        let minX = desktop && top && island ? max(groupX, safe.minX + 100) : groupX
        let rest = CGRect(
            x: minX + flank, y: top ? y0 : bottom,
            width: max(1, groupX + restingWidth - flank - minX - flank), height: h)
        travel = max(240, abs(dock.midY - rest.midY))
        let t = focus || wide ? 0 : shrink * (1 - open)
        minimized = t
        merged = integrated && open > 0.5 && !focus
        let rect = CGRect(
            x: mix(rest.minX, dock.minX, open), y: mix(rest.minY, dock.minY, open),
            width: mix(rest.width, dock.width, open), height: mix(h, dock.height, open))
        hit = rect
        let ceiling = y0 + (desktop && (island || open > 0) && rect.minX < 96 ? lights : 0)
        let floor = max(ceiling + h, min(safe.maxY, keyboard ?? safe.maxY) - margin)
        let sh = min(252, CGFloat(suggestionCount) * 56 + 12, max(0, floor - ceiling - h - 8))
        above = rect.midY > (ceiling + floor) / 2
        if focus {
            let editX = wide ? rect.minX : max(safe.minX + 12, desktop && island && top ? 100 : 0)
            let low = ceiling + (above && suggestionCount > 0 ? sh + 8 : 0)
            let high = floor - h - (!above && suggestionCount > 0 ? sh + 8 : 0)
            bar = CGRect(
                x: editX, y: max(low, min(high, rect.minY)),
                width: max(1, min(600, safe.maxX - editX - 12)), height: h)
        } else {
            let miniWidth = max(1, rect.width - min(58, rect.width * 0.24) * t)
            bar = CGRect(
                x: rect.midX - miniWidth / 2, y: rect.minY + (top ? 0 : 20 * t),
                width: miniWidth, height: rect.height - 20 * t)
        }
        suggestions = CGRect(x: bar.minX, y: above ? bar.minY - sh - 8 : bar.maxY + 8, width: bar.width, height: sh)

        // Collapse horizontally to one square. Keep its bottom edge attached to
        // More while unfolding vertically. The address row moves last.
        let tx = x + padding
        let ty = safe.maxY - margin - padding - h
        let columnX = duo ? side + (max(left, right) - h) / 2 : x + (col - h) / 2
        // A scene can report the entire strip as its status frame. In that
        // case reserve two strip widths for the camera, clock and indicators.
        let statusEnd = status.height < safe.height / 2 ? status.maxY : 0
        let cameraEnd = safe.minY + 2 * max(left, right)
        let columnY = duo ? max(statusEnd, cameraEnd) + margin : y0 + padding + lights
        let lastY = duo ? bottom : ty
        let follow = clamp(unfold * 3)
        let firstX = mix(tx, columnX, clamp(fold * 2))
        let firstY = mix(ty, columnY, clamp((fold - 0.25) * 1.8))
        let sx = mix(tx + 52, columnX, fold)
        let sw = mix(max(h, w - 2 * padding - 104), h, fold)
        let sy = columnY + 52 + (canForward ? 52 : 0)
        let stripBottom = mix(ty + h, lastY - 8, follow)
        let stripHeight = mix(h, max(h, lastY - 8 - sy), unfold)
        let toolOpen = duo ? 1 : open
        let restY = bottom
        back = CGRect(x: mix(groupX, firstX, toolOpen), y: mix(restY, firstY, toolOpen), width: h, height: h)
        more = CGRect(
            x: mix(groupX + restingWidth - h, mix(sx + sw + 8, columnX, clamp((unfold - 0.33) * 3)), toolOpen),
            y: mix(restY, lastY, toolOpen), width: h, height: h)
        strip = CGRect(
            x: sx + (wide && !duo ? dx : 0), y: stripBottom - stripHeight, width: sw, height: stripHeight)
        forward = CGRect(x: columnX, y: columnY + 52, width: h, height: h)
    }

    public func slice(slot: Int, progress: CGFloat) -> CGRect {
        let offset = (CGFloat(slot) - progress) * (bar.width + 8)
        return bar.intersection(bar.offsetBy(dx: offset, dy: 0))
    }
}
