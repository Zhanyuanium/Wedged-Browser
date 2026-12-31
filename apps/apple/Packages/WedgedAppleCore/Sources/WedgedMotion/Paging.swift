import Foundation

/// Exact solution of x'' + 2ωx' + ω²(x - target) = 0 for a constant target.
struct Spring: Sendable {
    var value = 0.0
    var velocity = 0.0

    mutating func advance(by dt: Double, toward target: Double, frequency: Double) {
        guard dt > 0 else { return }
        let displacement = value - target
        let slope = velocity + frequency * displacement
        let decay = exp(-frequency * dt)
        value = target + (displacement + slope * dt) * decay
        velocity = (velocity - frequency * slope * dt) * decay
    }
}

public struct PageGeometry: Sendable {
    public let stride: Double

    public init(viewportWidth: Double, gap: Double) {
        precondition(viewportWidth > 0 && gap >= 0)
        stride = viewportWidth + gap
    }

    public static func spaces(width: CGFloat) -> Self {
        Self(viewportWidth: max(1, width), gap: 12)
    }

    /// Use the viewport stride for pages and the slot stride for capsule input.
    public func offset(slot: Int, progress: Double) -> Double {
        (Double(slot) - progress) * stride
    }
}

/// Keep the nearest three pages mounted, rebinding only a fully clipped
/// page. Absolute position remains continuous across a changed pager index.
public struct SpacePageWindow: Sendable {
    public let center: Int
    public let indices: Range<Int>
    public let fade: CGFloat
    private let position: CGFloat
    private let geometry: PageGeometry

    public init(position: CGFloat, count: Int, width: CGFloat) {
        self.position = position
        geometry = .spaces(width: width)
        center = max(0, min(count - 1, Int(position.rounded())))
        indices = max(0, center - 1)..<min(count, center + 2)
        fade = min(24, abs(position - CGFloat(center)) * width)
    }

    public func offset(_ index: Int) -> CGFloat {
        geometry.offset(slot: index, progress: position)
    }
}

public enum PagingInput: Sendable { case touch, mouseDrag, precisionTrackpad }
public enum PagingScope: Sendable { case tabs, spaces }

public struct CommitEvent: Sendable, Equatable {
    public let scope: PagingScope
    public let id: String
}

/// One instance per tab strip or Space strip. Keep the ID order fixed for a
/// gesture sequence. Hosts send only direct manipulation, never OS momentum.
public struct Pager: Sendable {
    public let scope: PagingScope
    private let ids: [String]
    private var index: Int
    private var committedIndex: Int
    private var spring = Spring()
    private var lastFrame: TimeInterval?
    private var reversed = false
    private var pendingCatch: Int = 0
    public private(set) var input: PagingInput?
    public private(set) var flightTarget = 0
    public var position: Double { Double(index) + progress }
    public var progress: Double { spring.value }
    public var velocity: Double { spring.velocity }
    public var flying: Bool { lastFrame != nil }
    public var slots: [String?] { [previous, current, next] }
    public var current: String { ids[index] }
    public var previous: String? { index > 0 ? ids[index - 1] : nil }
    public var next: String? { index + 1 < ids.count ? ids[index + 1] : nil }

    public init?(scope: PagingScope, ids: [String], selected: String) {
        guard let initial = ids.firstIndex(of: selected) else { return nil }
        self.scope = scope
        self.ids = ids
        index = initial
        committedIndex = initial
    }

    /// Freeze the displayed sample until the first directional delta. A down
    /// event alone cannot distinguish a repeat from an in-flight reversal.
    public mutating func begin(_ source: PagingInput) {
        guard input == nil else { return }
        input = source
        reversed = false
        pendingCatch = flightTarget
        lastFrame = nil
        flightTarget = 0
        spring.velocity = 0
    }

    /// Incremental stationary-stage X, in points. Leftward travel reveals Next.
    @discardableResult
    public mutating func drag(_ source: PagingInput, stageDeltaX: Double, geometry: PageGeometry, multiple: Bool = false) -> Bool {
        guard input == source, stageDeltaX.isFinite, stageDeltaX != 0 else { return false }
        let delta = -stageDeltaX / geometry.stride
        let rebind = Double(pendingCatch) * delta > 0
        if pendingCatch != 0 && !rebind && !multiple { reversed = true }
        if rebind {
            index += pendingCatch
            spring.value -= Double(pendingCatch)
        }
        pendingCatch = 0
        spring.value += delta
        let before = index
        if multiple {
            while progress >= 1 && next != nil { index += 1; spring.value -= 1 }
            while progress <= -1 && previous != nil { index -= 1; spring.value += 1 }
        }
        spring.value = max(previous == nil ? -0.12 : -1, min(next == nil ? 0 : 1, progress))
        return rebind || before != index
    }

    /// Release, cancellation and lost capture all enter the same solver.
    public mutating func end(
        _ source: PagingInput, stageVelocityX: Double, geometry: PageGeometry, at time: TimeInterval
    ) {
        guard input == source else { return }
        input = nil
        pendingCatch = 0
        spring.velocity = stageVelocityX.isFinite ? -stageVelocityX / geometry.stride : 0
        let projected = progress + velocity * 0.18
        if reversed && abs(progress) < 0.5 {
            flightTarget = 0
        } else if projected >= 0.5 && next != nil {
            flightTarget = 1
        } else if projected <= -0.5 && previous != nil {
            flightTarget = -1
        } else {
            flightTarget = 0
        }
        // A fast fling must not overshoot the last visible slot.
        spring.velocity = min(24 * (1 - progress), max(-24 * (1 + progress), spring.velocity))
        lastFrame = time
    }

    /// Supply monotonic display timestamps in seconds. Only final settlement
    /// can produce an engine command, including after multiple local rebinds.
    public mutating func frame(at time: TimeInterval) -> CommitEvent? {
        guard let lastFrame, time > lastFrame else { return nil }
        self.lastFrame = time
        let target = Double(flightTarget)
        spring.advance(by: time - lastFrame, toward: target, frequency: 24)
        guard abs(progress - target) < 0.0001, abs(velocity) < 0.002 else { return nil }
        index += flightTarget
        flightTarget = 0
        self.lastFrame = nil
        spring = Spring()
        guard committedIndex != index else { return nil }
        committedIndex = index
        return CommitEvent(scope: scope, id: current)
    }
}
