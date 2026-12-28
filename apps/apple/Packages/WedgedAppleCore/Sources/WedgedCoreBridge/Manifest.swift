import WebKit

extension BrowserStore {
    public func manifest(in web: WKWebView) async throws -> WebAppManifest {
        guard let url = web.url, url.isWebPage else { throw URLError(.badURL) }
        let script = """
            const link = document.querySelector('link[rel~="manifest"]');
            if (!link) return JSON.stringify({name: document.title});
            const response = await fetch(link.href, {signal: AbortSignal.timeout(5000)});
            if (!response.ok) throw Error("Cannot load web app manifest");
            return await response.text();
            """
        let json = try await web.callAsyncJavaScript(script, arguments: [:], contentWorld: .defaultClient)
        guard let json = json as? String, web.url == url else { throw CancellationError() }
        return try await parsePwaManifest(manifestJson: json, pageUrl: url.absoluteString)
    }
}
