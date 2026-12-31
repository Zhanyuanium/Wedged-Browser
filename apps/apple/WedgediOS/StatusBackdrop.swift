import CoreImage
import UIKit
import WebKit

/// WebKit's soft edge adds a material tint. Blur only the page pixels under
/// the status bar, fading back to the live viewport along its lower edge.
final class StatusBackdrop: UIImageView {
    private nonisolated static let context = CIContext(options: [.workingColorSpace: NSNull()])
    private let fade = CAGradientLayer()
    private var render: Task<Void, Never>?
    private var pending = false
    private var band = CGSize.zero

    init() {
        super.init(frame: .zero)
        fade.colors = [UIColor.black.cgColor, UIColor.clear.cgColor]
        layer.mask = fade
        isHidden = true
    }

    required init?(coder: NSCoder) { fatalError() }

    func reset() {
        render?.cancel()
        render = nil
        pending = false
        image = nil
    }

    func place(over web: WKWebView, height: CGFloat) {
        let size = CGSize(width: web.bounds.width, height: height)
        guard band != size else { return }
        reset()
        band = size
        isHidden = size.height <= 0 || size.width <= 0
        if !isHidden { update(web, afterPaint: true) }
    }

    // Coalesce scroll notifications into one in-flight strip and the latest
    // offset. No display link, full-page capture or persistent image cache.
    func update(_ web: WKWebView, afterPaint: Bool = false) {
        guard !isHidden, web.window != nil, !web.bounds.isEmpty else { return }
        if afterPaint {
            render?.cancel()
            render = nil
        }
        guard render == nil else { pending = true; return }
        pending = false
        let size = band
        let start = min(web.bounds.height - 1, max(0, -web.scrollView.contentOffset.y))
        let visible = max(0, size.height - start)
        let config = WKSnapshotConfiguration()
        // At the document start only its first scanline supplies color.
        // Never sample a reversed copy of the first line of text.
        config.rect = CGRect(x: 0, y: start, width: size.width, height: max(1, visible))
        config.snapshotWidth = NSNumber(value: Double(size.width / (visible < 4 ? 1 : 8)))
        config.afterScreenUpdates = afterPaint || visible < 4
        render = Task { [weak self, weak web] in
            guard let web else { return }
            let sample = try? await web.takeSnapshot(configuration: config)
            guard !Task.isCancelled else { return }
            let strip = await Self.blur(sample?.cgImage, size: size, edgeOnly: visible == 0)
            guard let self, !Task.isCancelled else { return }
            if let strip {
                // At rest the top address field may reserve additional space.
                // Fill that gap from the same edge, without blurring more text.
                frame = CGRect(x: 0, y: 0, width: size.width, height: max(size.height, start))
                image = UIImage(cgImage: strip)
                CATransaction.begin()
                CATransaction.setDisableActions(true)
                fade.frame = bounds
                fade.locations = [NSNumber(value: Double(max(0.68, 1 - visible / size.height))), 1]
                CATransaction.commit()
            }
            render = nil
            if pending { update(web) }
        }
    }

    @concurrent private nonisolated static func blur(_ pixels: CGImage?, size: CGSize, edgeOnly: Bool) async -> CGImage? {
        guard let pixels else { return nil }
        let scale = CGFloat(pixels.width) / size.width
        let source = CIImage(cgImage: pixels)
        let area = edgeOnly
            ? CGRect(x: 0, y: pixels.height - 1, width: pixels.width, height: 1)
            : CGRect(x: 0, y: 0, width: pixels.width, height: Int(ceil(size.height * scale)))
        let blurred = source.clampedToExtent().applyingGaussianBlur(sigma: 10 * scale)
        return context.createCGImage(blurred, from: area)
    }
}
