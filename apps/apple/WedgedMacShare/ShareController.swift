import AppKit
import UniformTypeIdentifiers

/// Finder shares the original file URL. Open it with this copy of Wedged so
/// Launch Services passes the document grant to the containing application.
final class ShareController: NSViewController {
    override func loadView() {
        view = NSView(frame: NSRect(x: 0, y: 0, width: 240, height: 60))
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        guard let context = extensionContext else { return }
        guard let item = context.inputItems.first as? NSExtensionItem,
            let provider = item.attachments?.first
        else {
            context.cancelRequest(withError: URLError(.badURL))
            return
        }
        provider.loadDataRepresentation(forTypeIdentifier: UTType.fileURL.identifier) { [weak self] data, error in
            Task { @MainActor in
                guard let context = self?.extensionContext else { return }
                guard let data, let url = URL(dataRepresentation: data, relativeTo: nil),
                    url.isFileURL, ["html", "htm", "xhtml", "pdf", "txt", "svg"].contains(url.pathExtension.lowercased())
                else {
                    context.cancelRequest(withError: error ?? URLError(.unsupportedURL))
                    return
                }
                let app = Bundle.main.bundleURL.deletingLastPathComponent()
                    .deletingLastPathComponent().deletingLastPathComponent()
                do {
                    _ = try await NSWorkspace.shared.open(
                        [url], withApplicationAt: app, configuration: .init())
                    context.completeRequest(returningItems: [])
                } catch { context.cancelRequest(withError: error) }
            }
        }
    }
}
