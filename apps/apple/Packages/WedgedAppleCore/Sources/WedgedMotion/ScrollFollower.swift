import Foundation

/// One per active viewport. Feed absolute native offsets from a single source.
/// Apply progress as a chrome transform without changing the viewport bounds.
public struct ScrollFollower: Sendable {
    private let travel: Double
    private let deadZone: Double
    private var extreme: Double?
    private var direction = 0.0
    private var spring = Spring()
    private var lastFrame: TimeInterval?
    public private(set) var target = 0.0
    public var progress: Double { spring.value }

    public init(travel: Double = 64, reversalThreshold: Double = 12) {
        precondition(travel > 0 && reversalThreshold >= 0)
        self.travel = travel
        deadZone = reversalThreshold
    }

    public mutating func observe(scrollY: Double, maxScrollY: Double) {
        guard scrollY.isFinite && maxScrollY.isFinite else { return }
        let limit = max(0, maxScrollY)
        let y = min(limit, max(0, scrollY))
        // A short page or a return to the top must not leave the last
        // dead-zone's worth of shrink applied indefinitely.
        if y == 0 {
            extreme = 0
            direction = 0
            target = 0
            spring.velocity = min(0, spring.velocity)
            return
        }
        guard let extreme else {
            self.extreme = y
            return
        }
        let delta = y - min(limit, extreme)
        self.extreme = min(limit, extreme)
        guard delta != 0 else { return }
        let sign = delta > 0 ? 1.0 : -1.0
        var distance = abs(delta)
        if direction == -sign {
            guard distance > deadZone else { return }
            distance -= deadZone
        }
        direction = sign
        self.extreme = y
        target = min(1, max(0, target + sign * distance / travel))
        if (target - progress) * spring.velocity <= 0 { spring.velocity = 0 }
    }

    public mutating func frame(at time: TimeInterval) {
        guard let previous = lastFrame else {
            lastFrame = time
            return
        }
        guard time > previous else { return }
        lastFrame = time
        let before = target - progress
        spring.advance(by: time - previous, toward: target, frequency: 32)
        if before * (target - progress) <= 0 || abs(target - progress) < 1e-7 {
            spring = Spring(value: target)
        }
    }
}
