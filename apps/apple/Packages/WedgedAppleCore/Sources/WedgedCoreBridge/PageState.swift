import WebKit

/// WebKit has no public setter for individual back-forward list entries. Keep
/// the portable stack when a native state cannot be restored, without replaying
/// network requests for pages the user hasn't selected.
@MainActor public final class PageHistory {
    private var entries: [NavigationHistoryEntry] = []
    private var index = 0
    private var offset: CGPoint?
    public init() {}
    public var portable: Bool { !entries.isEmpty }

    @discardableResult
    public func restore(_ saved: NavigationHistorySnapshot?, matching url: URL) -> Bool {
        guard let saved, saved.isRestorable, saved.entries.allSatisfy({ URL.web($0.url) != nil }),
            URL.web(saved.entries[Int(saved.currentIndex)].url) == url
        else { return false }
        entries = saved.entries
        index = Int(saved.currentIndex)
        offset = CGPoint(x: saved.scrollX, y: saved.scrollY)
        return true
    }

    public func didCommit(_ web: WKWebView) {
        guard portable, let url = web.url, url.isWebPage, URL.web(entries[index].url) != url else { return }
        offset = nil
        entries.removeSubrange((index + 1)...)
        entries.append(.init(url: url.absoluteString, title: web.title ?? ""))
        index += 1
    }

    public func didFinish(_ web: WKWebView) {
        guard let offset, portable, URL.web(entries[index].url) == web.url else { return }
        self.offset = nil
        web.evaluateJavaScript(
            "window.scrollTo(\(offset.x), \(offset.y))", in: nil, in: .defaultClient, completionHandler: nil)
    }

    public func backEntries(in web: WKWebView) -> [NavigationHistoryEntry] {
        if portable { return entries.prefix(index).reversed() }
        return web.backForwardList.backList.reversed().map {
            .init(url: $0.url.absoluteString, title: $0.title ?? $0.url.host ?? $0.url.absoluteString)
        }
    }

    public func canMove(_ delta: Int, in web: WKWebView) -> Bool {
        portable ? entries.indices.contains(index + delta) : (delta < 0 ? web.canGoBack : web.canGoForward)
    }

    public func move(_ delta: Int, in web: WKWebView) {
        guard canMove(delta, in: web) else { return }
        if !portable {
            if let item = web.backForwardList.item(at: delta) { web.go(to: item) }
        } else if let url = URL.web(entries[index + delta].url) {
            index += delta
            web.load(URLRequest(url: url))
        }
    }

    public func snapshot(in web: WKWebView, offset: CGPoint, skipWelcome: Bool = false)
        -> NavigationHistorySnapshot?
    {
        guard let url = web.url, url.isWebPage, !web.isLoading else { return nil }
        let list = web.backForwardList
        guard let item = list.currentItem, item.url == url else { return nil }
        if portable {
            guard URL.web(entries[index].url) == url else { return nil }
            entries[index] = .init(url: url.absoluteString, title: web.title ?? "")
            return .init(currentIndex: Int32(index), entries: entries, scrollX: offset.x, scrollY: offset.y)
        }
        var back = list.backList
        if skipWelcome && back.first?.url.absoluteString == "about:blank" { back.removeFirst() }
        let items = back + [item] + list.forwardList
        guard items.allSatisfy({ $0.url.isWebPage }) else { return nil }
        return .init(
            currentIndex: Int32(back.count),
            entries: items.map { .init(url: $0.url.absoluteString, title: $0.title ?? "") },
            scrollX: offset.x, scrollY: offset.y)
    }
}

/// Media events also fire after navigation has finished. The isolated world
/// tracks muted elements and removes each frame's contribution on pagehide.
@MainActor public final class PageSignals: NSObject, WKScriptMessageHandler {
    private var audibleFrames = Set<String>()
    public var isAudible: Bool { !audibleFrames.isEmpty }
    public var iconsChanged: (() -> Void)?
    public var changed: (() -> Void)?
    public var scrolled: ((CGPoint, Double) -> Void)?
    private static let world = WKContentWorld.world(name: "WedgedSignals")

    public func reset() { audibleFrames.removeAll() }

    public func install(_ content: WKUserContentController) {
        content.add(self, contentWorld: Self.world, name: "wedgedMedia")
        content.add(self, contentWorld: Self.world, name: "wedgedIcons")
        let icons = """
            (() => {
              let timer;
              const selector = 'link[rel*="icon" i],link[rel~="manifest" i]';
              const observer = new MutationObserver(records => {
                if (!records.some(r => r.target.matches?.(selector) ||
                    [...r.addedNodes,...r.removedNodes].some(n => n.matches?.(selector)))) return;
                clearTimeout(timer);
                timer = setTimeout(() => webkit.messageHandlers.wedgedIcons.postMessage(null), 150);
              });
              observer.observe(document, {childList:true, subtree:true, attributes:true,
                                          attributeFilter:['rel','href','sizes']});
            })();
            """
        content.addUserScript(
            .init(source: icons, injectionTime: .atDocumentEnd, forMainFrameOnly: true, in: Self.world))
        let media = """
            (() => {
              const key = Math.random().toString(36);
              const playing = new Set();
              let reported = false;
              function update() {
                const audible = [...playing].some(m => !m.paused && !m.ended && !m.muted && m.volume > 0 && m.isConnected);
                if (reported === audible) return;
                reported = audible;
                webkit.messageHandlers.wedgedMedia.postMessage([key, audible]);
              }
              for (const event of ['playing','volumechange','pause','ended','emptied']) {
                addEventListener(event, e => {
                  const m = e.target;
                  if (!(m instanceof HTMLMediaElement)) return;
                  if (m.paused || m.ended) playing.delete(m); else playing.add(m);
                  update();
                }, true);
              }
              addEventListener('pagehide', () => { playing.clear(); update(); });
            })();
            """
        content.addUserScript(
            .init(source: media, injectionTime: .atDocumentStart, forMainFrameOnly: false, in: Self.world))
        #if os(macOS)
            content.add(self, contentWorld: Self.world, name: "wedgedScroll")
            let scroll = """
                (() => {
                  function report() {
                    const d = document.scrollingElement;
                    if (d) webkit.messageHandlers.wedgedScroll.postMessage([scrollX,scrollY,d.scrollHeight-d.clientHeight]);
                  }
                  addEventListener('scroll',report,{passive:true});
                  addEventListener('resize',report);
                  report();
                })();
                """
            content.addUserScript(
                .init(source: scroll, injectionTime: .atDocumentEnd, forMainFrameOnly: true, in: Self.world))
        #endif
    }

    public func detach(_ content: WKUserContentController) {
        content.removeAllScriptMessageHandlers(from: Self.world)
        iconsChanged = nil
        changed = nil
        scrolled = nil
    }

    public func userContentController(
        _ userContentController: WKUserContentController, didReceive message: WKScriptMessage
    ) {
        if message.name == "wedgedIcons", message.frameInfo.isMainFrame {
            iconsChanged?()
        } else if message.name == "wedgedScroll", message.frameInfo.isMainFrame,
            let values = message.body as? [Double], values.count == 3
        {
            scrolled?(.init(x: values[0], y: values[1]), values[2])
        } else if message.name == "wedgedMedia", let values = message.body as? [Any], values.count == 2,
            let key = values[0] as? String, let active = values[1] as? Bool
        {
            let before = isAudible
            if active { audibleFrames.insert(key) } else { audibleFrames.remove(key) }
            if before != isAudible { changed?() }
        }
    }
}
