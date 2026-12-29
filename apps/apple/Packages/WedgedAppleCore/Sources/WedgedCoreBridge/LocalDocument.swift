import WebKit

/// Keep the system grant alive as long as the document's view can reload.
/// Never turn a URL received from page script into a filesystem grant.
public final class LocalDocument: Sendable {
    public let url: URL
    private let scoped: Bool

    public static func supports(_ url: URL) -> Bool {
        url.isFileURL && ["", "localhost"].contains(url.host?.lowercased() ?? "") &&
            url.user == nil && url.password == nil && url.port == nil &&
            url.path.hasPrefix("/") && !url.path.hasPrefix("//") &&
            ["html", "htm", "xhtml", "txt", "pdf", "svg"].contains(url.pathExtension.lowercased())
    }

    public init(_ url: URL) throws {
        guard Self.supports(url) else { throw URLError(.unsupportedURL) }
        self.url = url
        scoped = url.startAccessingSecurityScopedResource()
    }

    deinit {
        if scoped { url.stopAccessingSecurityScopedResource() }
    }

    public func allows(_ target: URL) -> Bool {
        target.isFileURL && target.host == url.host && target.standardizedFileURL.path == url.standardizedFileURL.path
    }

    @MainActor public func load(in web: WKWebView) throws {
        guard try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true,
            FileManager.default.isReadableFile(atPath: url.path)
        else { throw CocoaError(.fileReadNoPermission) }
        #if os(macOS) && DIRECT_DIST
            let root = url.deletingLastPathComponent()
        #else
            let root = url
        #endif
        guard web.loadFileURL(url, allowingReadAccessTo: root) != nil else { throw URLError(.cannotOpenFile) }
    }
}
