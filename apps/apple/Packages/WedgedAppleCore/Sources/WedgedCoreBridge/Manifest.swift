import WebKit

extension BrowserStore {
    // Resolve icons against the final manifest URL, including after redirects.
    public func manifest(in web: WKWebView) async throws -> WebAppManifest {
        guard let url = web.url, url.isWebPage else { throw URLError(.badURL) }
        let script = """
            const link = document.querySelector('link[rel~="manifest" i]');
            if (link) {
              try {
                const response = await fetch(link.href, {signal: AbortSignal.timeout(5000)});
                if (response.ok) {
                  const value = await response.json();
                  if (Array.isArray(value.icons)) {
                    value.icons = value.icons.flatMap(icon => {
                      try { return [{...icon, src: new URL(icon.src, response.url).href}]; }
                      catch { return []; }
                    });
                  }
                  return JSON.stringify(value);
                }
              } catch {}
            }
            return JSON.stringify({name: document.title || location.hostname});
            """
        let json = try await web.callAsyncJavaScript(script, arguments: [:], contentWorld: .defaultClient)
        guard let json = json as? String, web.url == url else { throw CancellationError() }
        var candidate = try await parsePwaManifest(manifestJson: json, pageUrl: url.absoluteString)
        candidate.iconUrls = try await SiteIcons.links(in: web)
        guard web.url == url else { throw CancellationError() }
        return candidate
    }
}
