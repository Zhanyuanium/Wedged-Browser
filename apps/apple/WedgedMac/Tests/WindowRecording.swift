#if DEBUG
  import AppKit
  import ScreenCaptureKit

  // Optional evidence from our own test window only. No display capture or audio.
  final class WindowRecording: NSObject, SCRecordingOutputDelegate {
    private var stream: SCStream?
    @MainActor func start(window: NSWindow) async {
      guard CommandLine.arguments.contains("--wedged-record") else { return }
      do {
        let content = try await SCShareableContent.currentProcess
        guard let own = content.windows.first(where: { $0.windowID == window.windowNumber }) else {
          print("Recording unavailable for test window")
          return
        }
        let config = SCStreamConfiguration()
        config.width = 1100
        config.height = 740
        config.minimumFrameInterval = CMTime(value: 1, timescale: 120)
        config.showsCursor = false
        config.capturesAudio = false
        let stream = SCStream(
          filter: SCContentFilter(desktopIndependentWindow: own), configuration: config,
          delegate: nil)
        let output = SCRecordingOutputConfiguration()
        output.outputURL = FileManager.default.temporaryDirectory.appending(
          path: "Wedged-\(UUID()).mp4")
        try stream.addRecordingOutput(SCRecordingOutput(configuration: output, delegate: self))
        try await stream.startCapture()
        self.stream = stream
        print("Recording", output.outputURL.path)
      } catch { print("Recording unavailable", error) }
    }
    @MainActor func stop() async { try? await stream?.stopCapture() }
    func recordingOutput(_ recordingOutput: SCRecordingOutput, didFailWithError error: Error) {
      print("Recording failed", error)
    }
  }
#endif
