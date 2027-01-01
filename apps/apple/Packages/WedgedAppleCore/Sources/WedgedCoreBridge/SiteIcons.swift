import ImageIO
import Observation
import WebKit
import WedgedFFI

/// The three stateless icon methods are safe to run independently of the
/// profile command queue. A slow origin must never stall tab selection.
public struct FaviconWorker: Sendable {
    let engine: WedgedEngine
    let directory: String

    private struct Result: Decodable { let path: String? }

    func image(page: String, candidates: [String]? = nil, bytes: Data? = nil) async -> CGImage? {
        await Task.detached(priority: .utility) { () -> CGImage? in
            do {
                let result: Data
                if let bytes {
                    result = try engine.cacheFaviconBytes(pageUrl: page, imageBytes: bytes,
                                                          sourceUrl: nil, cacheRootDir: directory)
                } else if let candidates {
                    result = try engine.resolveSiteFavicon(pageUrl: page,
                        candidateUrlsJson: JSONEncoder().encode(candidates), cacheRootDir: directory)
                } else {
                    result = try engine.getCachedFavicon(pageUrl: page, cacheRootDir: directory)
                }
                guard let path = try JSONDecoder().decode(Result.self, from: result).path,
                      let source = CGImageSourceCreateWithURL(URL(filePath: path) as CFURL, nil)
                else { return nil }
                return CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCacheImmediately: true] as CFDictionary)
            } catch { return nil }
        }.value
    }
}

@MainActor @Observable public final class SiteArtwork {
    public fileprivate(set) var image: CGImage?
    fileprivate var revision = 0
}

@MainActor public final class SiteIcons {
    var worker: FaviconWorker?
    private let cache = NSCache<NSString, SiteArtwork>()

    init() { cache.countLimit = 128 }

    public func artwork(for url: URL) -> SiteArtwork? {
        guard let worker, url.isWebPage, let host = url.host else { return nil }
        let key = "\(url.scheme ?? "")://\(host):\(url.port ?? 0)" as NSString
        if let existing = cache.object(forKey: key) { return existing }
        let art = SiteArtwork()
        cache.setObject(art, forKey: key)
        Task {
            let image = await worker.image(page: url.absoluteString)
            if art.revision == 0 { art.image = image }
        }
        return art
    }

    static func links(in web: WKWebView) async throws -> [String] {
        let script = """
            const icons = [...document.querySelectorAll('link[href]')].filter(link =>
              /^(apple-touch-icon(-precomposed)?|icon)$/i.test(link.rel) || link.relList.contains('icon'));
            const score = link => (link.rel.startsWith('apple-touch') ? 10000 : 0) + (parseInt(link.sizes.value) || 0);
            return [...new Set(icons.sort((a,b) => score(b)-score(a)).map(link => link.href))].slice(0,16);
            """
        return try await web.callAsyncJavaScript(script, arguments: [:], contentWorld: .defaultClient) as? [String] ?? []
    }

    public func resolve(in web: WKWebView, changed: Bool = false) async {
        guard let worker, let url = web.url, let art = artwork(for: url) else { return }
        art.revision += 1
        let revision = art.revision
        let links = (try? await Self.links(in: web)) ?? []
        let manifest = """
            const link = document.querySelector('link[rel~="manifest" i]');
            if (!link) return [];
            const response = await fetch(link.href, {signal: AbortSignal.timeout(4000)});
            const icons = (await response.json()).icons || [];
            return icons.sort((a,b) => (parseInt(b.sizes)||0)-(parseInt(a.sizes)||0))
              .slice(0,16).map(icon => new URL(icon.src, response.url).href);
            """
        let extra = try? await web.callAsyncJavaScript(manifest, arguments: [:], contentWorld: .defaultClient) as? [String]
        let candidates = links + (extra ?? [])
        guard web.url == url, art.revision == revision else { return }
        var image = await worker.image(page: url.absoluteString, candidates: candidates)
        // Rust checks the origin cache first. Refresh changed links and
        // recover cookie-gated same-origin icons in WebKit's isolated world.
        if changed || image == nil {
            let script = """
                for (const src of urls) {
                  const target = new URL(src);
                  if (target.origin !== location.origin && target.protocol !== 'data:') continue;
                  try {
                    const response = await fetch(src, {signal: AbortSignal.timeout(3000)});
                    if (!response.ok) continue;
                    const blob = await response.blob();
                    if (blob.size > 2097152 || blob.type === 'image/svg+xml') continue;
                    return await new Promise(resolve => {
                      const reader = new FileReader();
                      reader.onload = () => resolve(reader.result.split(',')[1]);
                      reader.onerror = () => resolve(null);
                      reader.readAsDataURL(blob);
                    });
                  } catch {}
                }
                return null;
                """
            if web.url == url, art.revision == revision,
               let encoded = try? await web.callAsyncJavaScript(script, arguments: ["urls": candidates],
                                                                contentWorld: .defaultClient) as? String,
               let bytes = Data(base64Encoded: encoded), web.url == url, art.revision == revision,
               let replacement = await worker.image(page: url.absoluteString, bytes: bytes) {
                image = replacement
            }
        }
        if web.url == url, art.revision == revision, let image { art.image = image }
    }
}
