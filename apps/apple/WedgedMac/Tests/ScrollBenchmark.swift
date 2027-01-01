#if DEBUG
import AppKit
import WedgedCoreBridge

/// Run the optimized smoke target with WEDGED_DB_PATH=:memory: and --wedged-scroll-bench.
@MainActor final class ScrollBenchmark: NSObject {
  let scroll: NSScrollView
  var samples: [Double] = []
  var start = 0.0
  init(scroll: NSScrollView) { self.scroll = scroll }

  static func run(_ browser: Browser) async throws {
    precondition(ProcessInfo.processInfo.environment["WEDGED_DB_PATH"] == ":memory:")
    while browser.c.model == nil { try await Task.sleep(for: .milliseconds(20)) }
    for _ in 1..<200 {
      try await browser.store.send(.openTab(url: "about:blank", spaceId: nil, parentTabId: nil,
                                            activate: false, pinned: false))
    }
    browser.c.model = browser.store.model
    func lists(_ view: NSView) -> [NSScrollView] {
      if let scroll = view as? NSScrollView { return [scroll] }
      return view.subviews.flatMap { lists($0) }
    }
    try await Task.sleep(for: .seconds(2))
    let views = lists(browser.stage)
    print("scroll views", views.map { $0.documentVisibleRect }, "maxHz", browser.window?.screen?.maximumFramesPerSecond ?? 0)
    guard let list = views.first(where: { ($0.documentView?.bounds.height ?? 0) > 5000 }) else {
      print("No long tab list")
      NSApp.terminate(nil)
      return
    }
    let runner = ScrollBenchmark(scroll: list)
    let link = list.displayLink(target: runner, selector: #selector(tick))
    link.preferredFrameRateRange = .init(minimum: 60, maximum: 120, preferred: 120)
    link.add(to: .main, forMode: .common)
  }

  @objc func tick(_ link: CADisplayLink) {
    let now = CACurrentMediaTime()
    if start == 0 { start = now }
    let elapsed = now - start
    let clip = scroll.contentView
    clip.scroll(to: CGPoint(x: 0, y: elapsed * 900))
    scroll.reflectScrolledClipView(clip)
    if elapsed >= 1 { samples.append(now) }
    guard elapsed >= 6 else { return }
    link.invalidate()
    let intervals = zip(samples.dropFirst(), samples).map { ($0 - $1) * 1000 }.sorted()
    let mean = intervals.reduce(0, +) / Double(intervals.count)
    print("SCROLL", intervals.count, "mean ms", mean, "p95 ms", intervals[intervals.count * 95 / 100],
          "fps", 1000 / mean, "end", clip.bounds.minY)
    NSApp.terminate(nil)
  }
}
#endif
