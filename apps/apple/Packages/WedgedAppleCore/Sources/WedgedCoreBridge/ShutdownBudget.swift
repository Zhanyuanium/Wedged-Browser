import Foundation

/// One absolute clock for all windows, including time waiting on the profile queue.
public struct ShutdownBudget: Sendable {
    public let deadline: DispatchTime
    private let checkpointEnd: DispatchTime
    public init() {
        let now = DispatchTime.now()
        deadline = now + .milliseconds(500)
        checkpointEnd = now + .milliseconds(120)
    }

    public var remainingForRust: UInt64 {
        let now = DispatchTime.now().uptimeNanoseconds
        let end = deadline.uptimeNanoseconds - 60_000_000
        return end > now ? min(320, (end - now) / 1_000_000) : 0
    }

    /// A WebKit completion may never arrive. A structured task group would
    /// still join that child after cancellation, defeating the deadline.
    @MainActor public func checkpoint(_ work: @escaping @MainActor () async -> Void) async {
        guard DispatchTime.now() < checkpointEnd else { return }
        let (stream, sink) = AsyncStream<Void>.makeStream()
        let task = Task {
            guard !Task.isCancelled else { return }
            await work()
            sink.finish()
        }
        DispatchQueue.global().asyncAfter(deadline: checkpointEnd) {
            task.cancel()
            sink.finish()
        }
        for await _ in stream {}
    }
}
