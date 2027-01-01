import CoreGraphics
import Foundation

/// Stage-space geometry shared by the gesture recognizer and the chrome overlay.
public struct CapsulePose: Sendable {
    public let frame: CGRect
    public let radius: CGFloat
    public let elevation: CGFloat

    public init(frame: CGRect, radius: CGFloat, elevation: CGFloat) {
        self.frame = frame
        self.radius = min(max(radius, 0), min(frame.width, frame.height) / 2)
        self.elevation = elevation
    }

    /// Apply only at initial contact. A captured drag stays mounted through flight.
    public func acceptsStart(_ point: CGPoint, in safeArea: CGRect, viewport: CGRect) -> Bool {
        guard frame.contains(point), safeArea.contains(point),
            point.x >= viewport.minX + 24, point.x <= viewport.maxX - 24
        else { return false }
        let dx = max(abs(point.x - frame.midX) - frame.width / 2 + radius, 0)
        let dy = max(abs(point.y - frame.midY) - frame.height / 2 + radius, 0)
        return dx * dx + dy * dy <= radius * radius
    }

    public func scaled(by factor: CGFloat) -> Self {
        Self(frame: frame.insetBy(dx: frame.width * (1 - factor) / 2, dy: frame.height * (1 - factor) / 2),
             radius: radius * factor, elevation: elevation)
    }

    public func interpolated(to row: Self, progress: Double) -> Self {
        let t = min(1, max(0, progress))
        func blend(_ a: CGFloat, _ b: CGFloat) -> CGFloat { a + (b - a) * t }
        return Self(
            frame: CGRect(
                x: blend(frame.minX, row.frame.minX), y: blend(frame.minY, row.frame.minY),
                width: blend(frame.width, row.frame.width), height: blend(frame.height, row.frame.height)),
            radius: blend(radius, row.radius), elevation: blend(elevation, row.elevation)
        )
    }
}

/// The gesture and panel use the same signed displacement in stage coordinates.
public struct DrawerMotion: Sendable {
    private var spring = Spring()
    private var lastFrame: TimeInterval?
    private var target = 0.0
    private var limit = 1.0
    public var open: Bool { target > 0 }
    public var expansion: Double { max(0, spring.value - 1) }
    public private(set) var tracking = false
    public var progress: Double { min(1, max(0, spring.value)) }
    public var flying: Bool { lastFrame != nil }

    public init() {}

    public mutating func begin() {
        lastFrame = nil
        spring = Spring(value: min(limit, max(0, spring.value)))
        tracking = true
    }

    public mutating func drag(stageDeltaY: Double, travel: Double, extraTravel: Double = 0) {
        guard tracking, travel > 0, stageDeltaY.isFinite else { return }
        limit = 1 + extraTravel / travel
        spring.value = min(limit, max(0, spring.value - stageDeltaY / travel))
    }

    public mutating func end(stageVelocityY: Double, travel: Double, at time: TimeInterval) {
        guard tracking else { return }
        tracking = false
        spring.velocity = travel > 0 && stageVelocityY.isFinite ? -stageVelocityY / travel : 0
        let projected = spring.value + spring.velocity * 0.18
        if projected < 0.5 { target = 0 }
        else if spring.value > 1 && projected > (1 + limit) / 2 { target = limit }
        else { target = 1 }
        spring.velocity = min(24 * (limit - spring.value), max(-24 * spring.value, spring.velocity))
        lastFrame = time
    }

    public mutating func setOpen(_ open: Bool, at time: TimeInterval) {
        tracking = false
        target = open ? 1 : 0
        spring.velocity = 0
        lastFrame = time
    }

    public mutating func frame(at time: TimeInterval) {
        guard let previous = lastFrame, time > previous else { return }
        lastFrame = time
        spring.advance(by: time - previous, toward: target, frequency: 24)
        if abs(spring.value - target) < 0.0001 && abs(spring.velocity) < 0.002 {
            spring = Spring(value: target)
            lastFrame = nil
        }
    }
}

/// Move an already lifted panel into the sidebar in one flight. When it
/// starts closed, slide it in horizontally instead of flying across the page.
public struct DockMotion: Sendable {
    private var spring = Spring()
    private var previous: TimeInterval?
    private var initialized = false
    private var lift: CGFloat = 0
    public private(set) var docked = false
    public var flying: Bool { previous != nil }
    public private(set) var tracking = false

    // The divider and the panel's trailing edge share the same stage-space
    // displacement. Below minimum width, slide the whole panel off screen.
    public mutating func drag(delta: CGFloat, width: inout CGFloat, closedX: CGFloat, inset: CGFloat) {
        if !tracking {
            tracking = true
            previous = nil
            lift = 0
        }
        let minimum: CGFloat = 216
        let distance = max(0, progress * (inset + width - closedX) + delta)
        width = min(460, max(minimum, distance + closedX - inset))
        spring = Spring(value: min(1, distance / (inset + width - closedX)))
    }

    public mutating func release(at time: TimeInterval) -> Bool {
        tracking = false
        docked = progress >= 0.5
        previous = time
        return docked
    }
    public var progress: CGFloat { min(1, max(0, spring.value)) }
    public var open: CGFloat { progress + (1 - progress) * lift }
    public var pose: CGFloat { open > 0 ? progress / open : 0 }

    public init() {}

    public mutating func update(docked: Bool, lifted: CGFloat, snap: Bool, at time: TimeInterval) {
        guard !tracking else { return }
        if !initialized || snap {
            initialized = true
            spring = Spring(value: docked ? 1 : 0)
            previous = nil
        } else if self.docked != docked {
            previous = time
        }
        if !docked { lift = lifted }
        self.docked = docked
    }

    public mutating func frame(at time: TimeInterval) {
        guard let previous, time > previous else { return }
        let goal = docked ? 1.0 : 0.0
        spring.advance(by: time - previous, toward: goal, frequency: 24)
        self.previous = time
        if abs(goal - progress) < 0.0001 && abs(spring.velocity) < 0.002 {
            spring = Spring(value: goal)
            self.previous = nil
        }
    }
}
