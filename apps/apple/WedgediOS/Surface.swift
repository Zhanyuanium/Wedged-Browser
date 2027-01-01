import UIKit
import WebKit
import SwiftUI
import WedgedDesignSystem
import WedgedContentBlocking
import WedgedCoreBridge
import WedgedMotion

/// Pin aspect-fill content to the top left, even when the capture predates rotation.
final class Preview: UIView {
    private let picture = UIImageView()
    var image: UIImage? {
        get { picture.image }
        set {
            picture.image = newValue
            setNeedsLayout()
        }
    }

    init() {
        super.init(frame: .zero)
        clipsToBounds = true
        isUserInteractionEnabled = false
        backgroundColor = .secondarySystemBackground
        addSubview(picture)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let size = image?.size, size.width > 0, size.height > 0 else { return }
        let scale = max(bounds.width / size.width, bounds.height / size.height)
        picture.frame = CGRect(origin: .zero, size: CGSize(width: size.width * scale, height: size.height * scale))
    }
}

@MainActor
final class Surface: UIView, WKNavigationDelegate, WKUIDelegate, UIScrollViewDelegate {
    let key: SurfaceKey
    let web: WKWebView
    lazy var recovery = NavigationRecovery(web)
    private var failure: UIView?
    private func showFailure(_ error: NSError?) {
        failure?.removeFromSuperview()
        failure = nil
        guard let error else { return }
        cover.isHidden = true
        let content = LoadFailure(error, recovery: recovery) { [weak self] in self?.showFailure(nil) }
        let card = UIHostingConfiguration { content }.margins(.all, 0).makeContentView()
        card.translatesAutoresizingMaskIntoConstraints = false
        addSubview(card)
        NSLayoutConstraint.activate([
            card.centerXAnchor.constraint(equalTo: centerXAnchor),
            card.centerYAnchor.constraint(equalTo: centerYAnchor),
            card.widthAnchor.constraint(lessThanOrEqualTo: widthAnchor, constant: -32)
        ])
        failure = card
    }

    var document: LocalDocument?
    let notifications = PageNotifications()
    let history = PageHistory()
    let signals = PageSignals()
    private var restoringNative: URL?
    weak var pool: SurfacePool?
    var token: NavigationToken
    var follower = ScrollFollower(reversalThreshold: 12)
    var preview: UIImage?
    var suspended = false
    var dirty = true
    var revision = 0
    var restoring: CGPoint?
    private var restoreTask: Task<Void, Never>?
    var capture: Task<Void, Never>?
    private var deferredPublication = false
    private var navigation: WKNavigation?
    private var committed = false
    private(set) var startedWithWelcome = false
    private var pendingPolicy = 0
    private var observers: [NSKeyValueObservation] = []
    private let cover = Preview()
    private(set) var lastURL: URL?
    var eligibleForPersistence: Bool { key.profile == .primary }

    init(key: SurfaceKey, pool: SurfacePool, frame: CGRect) {
        self.key = key
        self.pool = pool
        token = pool.store.beginNavigation(tabId: key.tab)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = pool.dataStore
        configuration.allowsInlineMediaPlayback = true
        configuration.userContentController = WKUserContentController()
        configuration.webExtensionController = pool.extensions.controller
        signals.install(configuration.userContentController)
        notifications.install(configuration.userContentController)
        web = WKWebView(frame: CGRect(origin: .zero, size: frame.size), configuration: configuration)
        super.init(frame: frame)
        clipsToBounds = true
        backgroundColor = .systemBackground
        web.isInspectable = true
        web.allowsBackForwardNavigationGestures = true
        web.scrollView.topEdgeEffect.style = .soft
        web.scrollView.topEdgeEffect.isHidden = true
        web.scrollView.contentInsetAdjustmentBehavior = .never
        web.scrollView.delegate = self
        web.navigationDelegate = self
        recovery.present = { [weak self] in self?.showFailure($0) }
        web.uiDelegate = self
        configureNotifications()
        signals.iconsChanged = { [weak web, weak store = pool.store] in
            guard let web, let store else { return }
            Task { await store.icons.resolve(in: web, changed: true) }
        }
        signals.changed = { [weak self] in self?.publish() }
        addSubview(web)
        cover.isHidden = true
        addSubview(cover)
        observers = [
            web.observe(\.url, options: [.new]) { [weak self] _, _ in
                Task { @MainActor in self?.publish() }
            },
            web.observe(\.title, options: [.new]) { [weak self] _, _ in
                Task { @MainActor in self?.publish() }
            },
        ]
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        let scroll = web.scrollView
        guard !scroll.isDragging, !scroll.isDecelerating, pool?.keyboardAnimating != true,
            web.frame != bounds, !bounds.isEmpty
        else { return }
        web.frame = bounds
        cover.frame = bounds
        changed()
    }

    func hydrate(_ tab: TabNodeSnapshot, from checkpoint: Checkpoint?) {
        guard let pool else { return }
        guard let url = URL(string: tab.url), url.isWebPage, pool.host?.allows(url) == true else {
            startedWithWelcome = true
            web.loadHTMLString(Self.welcome, baseURL: nil)
            return
        }
        lastURL = url
        if let checkpoint, checkpoint.url == url {
            restoring = checkpoint.offset
            restore(url, state: checkpoint.state, image: checkpoint.image)
        } else if eligibleForPersistence {
            restoreTask = Task { [weak self, token, store = pool.store] in
                let saved = try? await store.checkpoint(for: token, url: tab.url)
                guard let self, self.token == token, self.pool?.store === store, !Task.isCancelled,
                    !web.isLoading, web.url == nil else { return }
                if let saved, let image = UIImage(data: saved.snapshot) {
                    restore(url, state: saved.state, image: image)
                } else {
                    restoreHistory(url)
                }
            }
        } else {
            restoreHistory(url)
        }
    }

    private func restore(_ url: URL, state: Data, image: UIImage) {
        preview = image
        cover.image = image
        cover.frame = bounds
        cover.isHidden = false
        restoringNative = url
        web.interactionState = state
        startedWithWelcome = web.backForwardList.backList.first?.url.absoluteString == "about:blank"
        // WebKit restores asynchronously. Loading immediately would replace its history.
        restoreTask = Task { [weak self, token] in
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            guard let self, self.token == token, !cover.isHidden, !web.isLoading else { return }
            if let item = web.backForwardList.currentItem, item.url == url, web.go(to: item) != nil { return }
            restoreHistory(url)
        }
    }

    private func restoreHistory(_ url: URL) {
        restoringNative = nil
        restoreTask = Task { [weak self, weak pool, token] in
            guard let pool else { return }
            let saved = try? await pool.store.history(for: token, matching: url)
            guard let self, !Task.isCancelled, self.pool === pool, self.token == token, !web.isLoading else { return }
            if history.restore(saved, matching: url) { restoring = nil }
            recovery.load(url)
        }
    }

    func localizeWelcome() {
        guard startedWithWelcome, web.url?.absoluteString == "about:blank" else { return }
        web.callAsyncJavaScript("document.querySelector('main p')?.replaceChildren(label)",
                                arguments: ["label": chromeText("address.placeholder")],
                                in: nil, in: .defaultClient, completionHandler: nil)
    }

    private static var welcome: String { """
        <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>:root{color-scheme:light dark}body{margin:0;display:grid;place-items:center;height:90vh;
        font:16px -apple-system,sans-serif;text-align:center;background:radial-gradient(ellipse at 0 10%,#76c5ff44,transparent 65%),
        radial-gradient(ellipse at 90% 90%,#b293ff44,transparent 60%)}
        h1{font-size:44px;letter-spacing:-2px;margin:0}p{opacity:.65}</style>
        <main><h1>Wedged</h1><p>\(chromeText("address.placeholder"))</p></main>
        """
    }

    func teardown() {
        restoreTask?.cancel()
        capture?.cancel()
        observers.removeAll()
        recovery.pause()
        web.navigationDelegate = nil
        web.uiDelegate = nil
        web.scrollView.delegate = nil
        web.stopLoading()
        let controller = web.configuration.userContentController
        pool?.blocker.detach(controller)
        signals.detach(controller)
        controller.removeAllScriptMessageHandlers()
        controller.removeAllUserScripts()
        notifications.invalidate(closing: true)
        pool = nil
        removeFromSuperview()
    }

    func changed() {
        revision &+= 1
        dirty = true
        capture?.cancel()
        guard pool?.active == key, pool?.host?.isBackground == false, !web.isLoading else { return }
        capture = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(220)) } catch { return }
            guard let self else { return }
            await self.pool?.checkpoint(self)
        }
    }

    private var applyingClearance = false

    func setClearance(_ insets: UIEdgeInsets, documentTop: CGFloat, showTop: Bool) {
        let scroll = web.scrollView
        if scroll.topEdgeEffect.isHidden == showTop { scroll.topEdgeEffect.isHidden = !showTop }
        // Keep the document origin fixed across chrome transitions. WebKit
        // can move sticky elements independently once scrolling has stopped.
        var document = insets
        document.top = documentTop
        guard !applyingClearance, !scroll.isDragging, !scroll.isDecelerating,
              follower.progress == follower.target,
              web.obscuredContentInsets != insets || scroll.contentInset != document else { return }
        applyingClearance = true
        defer { applyingClearance = false }
        let atLeft = abs(scroll.contentOffset.x + scroll.adjustedContentInset.left) < 1
        let atTop = abs(scroll.contentOffset.y + scroll.adjustedContentInset.top) < 1
        if web.obscuredContentInsets != insets { web.obscuredContentInsets = insets }
        if scroll.contentInset != document { scroll.contentInset = document }
        if atLeft { scroll.contentOffset.x = -document.left }
        if atTop { scroll.contentOffset.y = -document.top }
    }

    func scrollViewWillBeginDragging(_ scrollView: UIScrollView) { sample(scrollView) }

    func scrollViewDidScroll(_ scrollView: UIScrollView) {
        guard
            scrollView.panGestureRecognizer.state == .changed || scrollView.isDragging || scrollView.isDecelerating
        else { return }
        sample(scrollView)
    }

    private func sample(_ scroll: UIScrollView) {
        guard !applyingClearance, pool?.active == key else { return }
        let inset = scroll.adjustedContentInset
        let limit = scroll.contentSize.height - scroll.bounds.height + inset.top + inset.bottom
        if pool?.host?.link.isPaused == true { follower.frame(at: CACurrentMediaTime()) }
        follower.observe(scrollY: scroll.contentOffset.y + inset.top, maxScrollY: limit)
        pool?.host?.wake()
        dirty = true
        revision &+= 1
    }

    func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
        finishScroll()
    }
    func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
        if !decelerate { finishScroll() }
    }

    private func finishScroll() {
        setNeedsLayout()
        pool?.host?.wake()
        changed()
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async
        -> WKNavigationActionPolicy
    {
        guard let pool, let url = action.request.url else { return .cancel }
        if url.isFileURL {
            guard action.targetFrame?.isMainFrame == true, document?.allows(url) == true else { return .cancel }
            pendingPolicy &+= 1
            recovery.allow(action.request)
            return .allow
        }
        if action.shouldPerformDownload && (pool.host?.allows(url) == true || url.scheme == "blob" || url.scheme == "data") {
            return .download
        }
        guard let frame = action.targetFrame else {
            if url.isWebPage { pool.host?.newTab(url, parent: key.tab) }
            return .cancel
        }
        guard frame.isMainFrame else { return .allow }
        guard url.isWebPage else {
            guard url.scheme == "about" else { return .cancel }
            pendingPolicy &+= 1
            recovery.allow(action.request)
            return .allow
        }
        guard pool.host?.allows(url) == true else { return .cancel }
        pendingPolicy &+= 1
        let request = pendingPolicy
        let filters = try? await pool.store.cosmeticFilters(pageURL: url.absoluteString)
        guard request == pendingPolicy, self.pool === pool else { return .cancel }
        do {
            try pool.blocker.attach(webView.configuration.userContentController, host: url.host ?? "", filters: filters) {
                [weak webView] in webView?.reload()
            }
        } catch { pool.host?.report(error) }
        recovery.allow(action.request)
        return .allow
    }

    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse) async
        -> WKNavigationResponsePolicy
    {
        Downloads.shouldDownload(response.response, canDisplay: response.canShowMIMEType) ? .download : .allow
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        recovery.finish()
        pool?.store.downloads.receive(download)
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        recovery.finish()
        pool?.store.downloads.receive(download)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        self.navigation = navigation
        notifications.invalidate()
        committed = false
        guard let pool else { return }
        token = pool.store.beginNavigation(tabId: key.tab)
        revision &+= 1
        capture?.cancel()
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        guard navigation === self.navigation else { return }
        committed = true
        if let url = web.url, url.isFileURL {
            lastURL = url
            pool?.host?.refreshChrome()
        }
        follower = .init()
        signals.reset()
        recovery.commit()
        web.underPageBackgroundColor = nil
        history.didCommit(web)
        publish()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard navigation === self.navigation else { return }
        self.navigation = nil
        restoringNative = nil
        recovery.finish()
        history.didFinish(web)
        Task { [weak web, weak store = pool?.store] in
            if let web, let store { await store.icons.resolve(in: web) }
        }
        updateCanvasColor()
        if let restoring, web.url == lastURL { web.scrollView.setContentOffset(restoring, animated: false) }
        clearCover()
        publish()
        changed()
    }

    // WebKit derives its overscroll color from solid CSS backgrounds only.
    // On a gradient canvas with no solid fallback, use the page's own color
    // for the exposed inset. The scroll effect itself is entirely UIKit's.
    private func updateCanvasColor() {
        let source = #"""
            (() => {
                for (const element of [document.documentElement, document.body]) {
                    if (!element) continue;
                    const style = getComputedStyle(element);
                    if (style.backgroundColor !== 'rgba(0, 0, 0, 0)') break;
                    const image = style.backgroundImage;
                    if (image === 'none') continue;
                    if (!/^(repeating-)?(linear|radial|conic)-gradient\(/.test(image)) break;
                    const color = image.match(/rgb\((\d+), (\d+), (\d+)\)/);
                    if (color) return color.slice(1).map(Number);
                    break;
                }
            })()
            """#
        let current = token
        web.evaluateJavaScript(source, in: nil, in: .defaultClient) { [weak self] result in
            guard let self, current == token, case .success(let value) = result,
                  let rgb = value as? [Int], rgb.count == 3 else { return }
            web.underPageBackgroundColor = web.themeColor ?? UIColor(
                red: CGFloat(rgb[0]) / 255, green: CGFloat(rgb[1]) / 255, blue: CGFloat(rgb[2]) / 255, alpha: 1)
        }
    }

    private func clearCover() {
        restoreTask?.cancel()
        restoring = nil
        cover.image = nil
        cover.isHidden = true
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        guard navigation === self.navigation else { return }
        self.navigation = nil
        if Downloads.interrupted(error) {
            if !webView.isLoading { recovery.finish() }
            committed = webView.backForwardList.currentItem != nil
            return
        }
        if let restoringNative {
            restoreHistory(restoringNative)
            return
        }
        clearCover()
        recovery.fail(error)
    }

    func webView(
        _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error
    ) {
        self.webView(webView, didFail: navigation, withError: error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        pendingPolicy &+= 1
        navigation = nil
        if let restoringNative { restoreHistory(restoringNative) }
        else if !recovery.hasPendingLoad && lastURL == nil && !webView.isLoading && startedWithWelcome {
            web.loadHTMLString(Self.welcome, baseURL: nil)
        } else { recovery.terminated() }
    }

    func flushPublication() {
        if deferredPublication { publish() }
    }

    func publish() {
        guard committed, let pool, let url = web.url, web.backForwardList.currentItem?.url == url,
            let address = document?.allows(url) == true ? url.absoluteString : pool.host?.storedAddress(url)
        else { return }
        lastURL = url
        deferredPublication = pool.tracking || pool.host?.isBackground == true
        guard !deferredPublication,
            let update = Navigation(
                url: address,
                title: web.title ?? (url.isFileURL ? url.lastPathComponent : url.host ?? ""),
                isLoading: web.isLoading,
                canGoBack: history.canMove(-1, in: web), canGoForward: history.canMove(1, in: web),
                isAudible: signals.isAudible
            )
        else { return }
        Task { [weak self, token] in
            guard let self, self.token == token, self.pool === pool else { return }
            do {
                try await pool.store.updateTabNavigation(token, update)
                pool.host?.refreshChrome()
                if !pool.tracking, pool.host?.busy == false { pool.host?.bindSpaces() }
            } catch { pool.host?.report(error) }
        }
    }
}
