import AppKit

/// Only the opt-in process opens a file or formats samples. No titles, URLs or key events.
@MainActor final class TouchProbe {
  static let shared = getenv("WEDGED_TOUCH_PROBE").map { String(cString: $0) } == "1" ? TouchProbe() : nil
  private let file: FileHandle

  private init?() {
    let fd = open("/tmp/wedged-touch.log", O_WRONLY | O_CREAT | O_APPEND | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0o600)
    guard fd >= 0 else { return nil }
    file = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    var info = stat()
    guard fstat(fd, &info) == 0, info.st_uid == getuid(), info.st_mode & S_IFMT == S_IFREG else { return nil }
    log("start pid=\(getpid())")
  }

  func event(_ event: NSEvent, in window: BrowserWindow) {
    guard let stage = window.browser?.stage else { return }
    switch event.type {
    case .directTouch, .gesture:
      log("sendEvent \(event.type) type=\(event.type.rawValue) window=\(event.windowNumber)",
          stage.convert(event.locationInWindow, from: nil))
    case .leftMouseDown, .leftMouseDragged, .leftMouseUp, .mouseMoved, .rightMouseDown:
      if event.subtype == .touch {
        log("sendEvent \(event.type) subtype=touch", stage.convert(event.locationInWindow, from: nil))
      }
    default: break
    }
  }

  func log(_ message: String, _ point: CGPoint? = nil, fileID: String = #fileID, line: Int = #line) {
    let position = point.map { String(format: " x=%.1f y=%.1f", $0.x, $0.y) } ?? ""
    let stamp = String(format: "%.4f", CACurrentMediaTime())
    let source = fileID.split(separator: "/").last ?? ""
    try? file.write(contentsOf: Data("\(stamp) \(source):\(line) \(message)\(position)\n".utf8))
  }
}
