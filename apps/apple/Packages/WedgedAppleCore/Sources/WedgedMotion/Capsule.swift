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

/// Pull the pill into the active drawer row. Measure travel between their centers.
public struct DrawerMotion: Sendable {
    private var spring = Spring()
    private var lastFrame: TimeInterval?
    public private(set) var open = false
    public private(set) var tracking = false
    public var progress: Double { min(1, max(0, spring.value)) }
    public var flying: Bool { lastFrame != nil }

    public init() {}

    public mutating func begin() {
        lastFrame = nil
        spring = Spring(value: progress)
        tracking = true
    }

    public mutating func drag(stageDeltaY: Double, travel: Double) {
        guard tracking, travel > 0, stageDeltaY.isFinite else { return }
        spring.value = min(1, max(0, progress - stageDeltaY / travel))
    }

    public mutating func end(stageVelocityY: Double, travel: Double, at time: TimeInterval) {
        guard tracking else { return }
        tracking = false
        spring.velocity = travel > 0 && stageVelocityY.isFinite ? -stageVelocityY / travel : 0
        open = progress + spring.velocity * 0.18 >= 0.5
        lastFrame = time
    }

    public mutating func frame(at time: TimeInterval) {
        guard let previous = lastFrame, time > previous else { return }
        lastFrame = time
        let target = open ? 1.0 : 0.0
        spring.advance(by: time - previous, toward: target, frequency: 24)
        if abs(progress - target) < 0.0001 && abs(spring.velocity) < 0.002 {
            spring = Spring(value: target)
            lastFrame = nil
        }
    }
}
