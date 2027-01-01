import ImageIO
import UniformTypeIdentifiers
import WebKit
import SwiftUI
import WedgedDesignSystem
import WedgedContentBlocking
import WedgedCoreBridge
import WedgedMotion

struct Checkpoint {
  let image: NSImage
  let url: URL
}

final class Preview: NSView {
  var image: NSImage? { didSet { needsDisplay = true } }
  override func draw(_ dirtyRect: NSRect) {
    NSColor.windowBackgroundColor.setFill()
    bounds.fill()
    guard let image, image.size.width > 0, image.size.height > 0 else { return }
    let scale = max(bounds.width / image.size.width, bounds.height / image.size.height)
    let height = scale * image.size.height
    image.draw(
      in: NSRect(x: 0, y: bounds.height - height, width: image.size.width * scale, height: height))
  }
}

// AppKit reflects the extension in the container's coordinate space.
// Both views must use the same downward Y axis as the live WebKit page.
private final class PageExtension: NSBackgroundExtensionView {
  override var isFlipped: Bool { true }
}

// An attached inspector is a sibling of the page. Move their common parent
// without interfering with WebKit's resizing of the split or detached window.
private final class WebViewport: NSView {
  override var isFlipped: Bool { true }
  weak var surface: Surface?
  override func didAddSubview(_ subview: NSView) {
    super.didAddSubview(subview)
    surface?.needsLayout = true
  }
  override func willRemoveSubview(_ subview: NSView) {
    super.willRemoveSubview(subview)
    surface?.needsLayout = true
  }
}

@MainActor
final class Surface: NSView, WKNavigationDelegate, WKUIDelegate {
  let key: SurfaceKey
  let web: WKWebView
  lazy var recovery = NavigationRecovery(web)
  private var failure: NSView?
  private func showFailure(_ error: NSError?) {
    failure?.removeFromSuperview()
    failure = nil
    guard let error else { return }
    cover.isHidden = true
    let content = LoadFailure(error, recovery: recovery) { [weak self] in self?.showFailure(nil) }
    let card = NSHostingView(rootView: content)
    card.translatesAutoresizingMaskIntoConstraints = false
    addSubview(card)
    NSLayoutConstraint.activate([
      card.centerXAnchor.constraint(equalTo: viewport.centerXAnchor),
      card.centerYAnchor.constraint(equalTo: centerYAnchor),
      card.widthAnchor.constraint(lessThanOrEqualTo: viewport.widthAnchor, constant: -16)
    ])
    failure = card
  }
  private var navigation: WKNavigation?

  private let extensionView = PageExtension()
  private let viewport = WebViewport()
  private var clearance = NSEdgeInsetsZero
  private var dividerEnd: CGFloat = 0
  var document: LocalDocument?
  let store: BrowserStore
  let blocker: ContentBlocker
  let notifications = PageNotifications()
  let cover = Preview()
  private let welcome = NSTextField(labelWithString: "")
  private var loaded = false
  private var deferredPublication = false
  var image: NSImage?
  var scroll = ScrollFollower()
  var onScroll: (() -> Void)?
  var onChange: (() -> Void)?
  var onOpen: ((URL) -> Void)?
  var report: ((Error) -> Void)?
  var token: NavigationToken
  var tier = TabMemoryTier.active
  var transitioning = false
  private weak var clip: NSClipView?
  private var observation: NSKeyValueObservation?
  private var capture: Task<Void, Never>?
  private var pendingPolicy = 0
  private var live = true
  private var restoreURL: URL?
  let history = PageHistory()
  let signals = PageSignals()
  private var fallbackOffset = CGPoint.zero
  private(set) var dirty = false
  private var revision = 0
  private var tracking: Bool { (superview as? SurfacePool)?.tracking == true }
  init(
    key: SurfaceKey, store: BrowserStore, blocker: ContentBlocker,
    dataStore: WKWebsiteDataStore, extensions: WebExtensions
  ) {
    self.key = key
    self.store = store
    self.blocker = blocker
    token = store.beginNavigation(tabId: key.tab)
    let config = WKWebViewConfiguration()
    config.websiteDataStore = dataStore
    config.webExtensionController = extensions.controller
    signals.install(config.userContentController)
    notifications.install(config.userContentController)
    #if DIRECT_DIST
      NativeInspector.enable(config.preferences)
    #endif
    web = WKWebView(frame: .zero, configuration: config)
    super.init(frame: .zero)
    configureNotifications()
    signals.iconsChanged = { [weak web, weak store = store] in
        guard let web, let store else { return }
        Task { await store.icons.resolve(in: web, changed: true) }
    }
    signals.changed = { [weak self] in self?.publish() }
    signals.scrolled = { [weak self] offset, extent in
      guard let self, clip == nil else { return }
      fallbackOffset = offset
      scroll.observe(scrollY: offset.y, maxScrollY: extent)
      onScroll?()
      refreshImage()
    }
    web.isInspectable = true
    web.navigationDelegate = self
    recovery.present = { [weak self] in self?.showFailure($0) }
    web.uiDelegate = self
    web.allowsBackForwardNavigationGestures = true
    web.autoresizingMask = [.width, .height]
    viewport.surface = self
    viewport.clipsToBounds = true
    extensionView.automaticallyPlacesContentView = false
    extensionView.contentView = viewport
    addSubview(extensionView)
    viewport.addSubview(web)
    welcome.alignment = .center
    welcome.textColor = .secondaryLabelColor
    welcome.isHidden = true
    addSubview(welcome)
    addSubview(cover)
    cover.isHidden = true
    observation = web.observe(\.title, options: .new) { [weak self] _, _ in
      Task { @MainActor in self?.publish() }
    }
  }
  required init?(coder: NSCoder) { fatalError() }

  func setClearance(_ insets: NSEdgeInsets, dividerEnd: CGFloat) {
    guard !NSEdgeInsetsEqual(clearance, insets) || self.dividerEnd != dividerEnd else { return }
    clearance = insets
    self.dividerEnd = dividerEnd
    fitViewport()
  }

  private func fitViewport() {
    let attached = viewport.subviews.contains { $0 is WKWebView && $0 !== web }
    if extensionView.frame != bounds { extensionView.frame = bounds }
    var insets = attached ? NSEdgeInsetsZero : clearance
    insets.left = 0
    let left = max(clearance.left, dividerEnd)
    let frame = attached
      ? CGRect(x: left, y: clearance.top, width: max(1, bounds.width - left),
               height: max(1, bounds.height - clearance.top - clearance.bottom))
      : CGRect(x: clearance.left, y: 0, width: max(1, bounds.width - clearance.left), height: bounds.height)
    if viewport.frame != frame { viewport.frame = frame }
    if !NSEdgeInsetsEqual(web.obscuredContentInsets, insets) { web.obscuredContentInsets = insets }
  }

  override func layout() {
    super.layout()
    fitViewport()
    if cover.frame != bounds {
      cover.frame = bounds
      welcome.frame = CGRect(x: 0, y: bounds.midY - 22, width: bounds.width, height: 44)
      refreshImage()
    }
  }

  func hydrate(_ tab: TabNodeSnapshot) {
    if let url = URL.web(tab.url) {
      Task { [weak self, store, token] in
        let saved = try? await store.checkpoint(for: token, url: tab.url)
        guard let self, live, token == self.token, !web.isLoading, web.url == nil else { return }
        guard let saved, let image = NSImage(data: saved.snapshot), image.isValid else {
          restoreHistory(url)
          return
        }
        cover.image = image
        cover.isHidden = false
        restoreURL = url
        web.interactionState = saved.state
        if let item = web.backForwardList.currentItem, item.url == url, !web.isLoading {
          web.go(to: item)
        }
        Task { [weak self] in
          try? await Task.sleep(for: .seconds(2))
          guard let self, live, restoreURL == url, !web.isLoading else { return }
          retryRestore()
        }
      }
    } else {
      web.isHidden = true
      welcome.isHidden = false
      localizeWelcome()
    }
  }

  func localizeWelcome() {
    guard !welcome.isHidden else { return }
    let title = NSMutableAttributedString(string: "Wedged\n⌘L · " + chromeText("address.placeholder"))
    title.addAttribute(.font, value: NSFont.systemFont(ofSize: 24, weight: .semibold),
                       range: NSRange(location: 0, length: 6))
    let centered = NSMutableParagraphStyle()
    centered.alignment = .center
    title.addAttribute(.paragraphStyle, value: centered, range: NSRange(location: 0, length: title.length))
    welcome.attributedStringValue = title
  }

  private func restoreHistory(_ url: URL) {
    Task { [weak self, store, token] in
      let saved = try? await store.history(for: token)
      guard let self, live, token == self.token, !web.isLoading else { return }
      history.restore(saved, matching: url)
      recovery.load(url)
    }
  }

  private func retryRestore() {
    if let restoreURL {
      self.restoreURL = nil
      restoreHistory(restoreURL)
    }
  }

  func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async
    -> WKNavigationActionPolicy
  {
    guard live, let url = action.request.url else { return .cancel }
    if url.isFileURL {
      guard action.targetFrame?.isMainFrame == true, document?.allows(url) == true else { return .cancel }
      pendingPolicy &+= 1
      recovery.allow(action.request)
      return .allow
    }
    if action.shouldPerformDownload && (url.isWebPage || url.scheme == "blob" || url.scheme == "data") {
      return .download
    }
    guard action.targetFrame?.isMainFrame == true else { return .allow }
    guard url.isWebPage, let host = url.host else {
      guard url.scheme == "about" else { return .cancel }
      pendingPolicy &+= 1
      recovery.allow(action.request)
      return .allow
    }
    pendingPolicy &+= 1
    let request = pendingPolicy
    let filters = try? await store.cosmeticFilters(pageURL: url.absoluteString)
    guard request == pendingPolicy, live else { return .cancel }
    do {
      try blocker.attach(webView.configuration.userContentController, host: host, filters: filters) {
        [weak webView] in webView?.reload()
      }
    } catch { report?(error) }
    recovery.allow(action.request)
    return .allow
  }

  func webView(
    _ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
    for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures
  ) -> WKWebView? {
    if let url = URL.web(navigationAction.request.url?.absoluteString) { onOpen?(url) }
    return nil
  }

  func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse) async
    -> WKNavigationResponsePolicy
  {
    Downloads.shouldDownload(response.response, canDisplay: response.canShowMIMEType) ? .download : .allow
  }

  func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
    recovery.finish()
    store.downloads.receive(download)
  }

  func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
    recovery.finish()
    store.downloads.receive(download)
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
    self.navigation = navigation
    token = store.beginNavigation(tabId: key.tab)
    notifications.invalidate()
    capture?.cancel()
  }

  func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
    guard navigation === self.navigation else { return }
    loaded = false
    image = nil
    welcome.isHidden = true
    web.isHidden = false
    scroll = ScrollFollower()
    fallbackOffset = .zero
    if web.url?.isFileURL == true { onChange?() }
    recovery.commit()
    history.didCommit(web)
    signals.reset()
    dirty = true
    scroll.observe(scrollY: 0, maxScrollY: 0)
    bindScrollView()
    publish()
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    guard navigation === self.navigation else { return }
    self.navigation = nil
    if let restoreURL, web.url != restoreURL {
      retryRestore()
      return
    }
    restoreURL = nil
    recovery.finish()
    history.didFinish(web)
    Task { [weak web, weak store = store] in
        if let web, let store { await store.icons.resolve(in: web) }
    }
    loaded = true
    cover.isHidden = true
    cover.image = nil
    bindScrollView()
    publish()
    refreshImage()
  }

  func webView(
    _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
    withError error: Error
  ) {
    self.webView(webView, didFail: navigation, withError: error)
  }

  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
    guard navigation === self.navigation else { return }
    if Downloads.interrupted(error) {
      if !webView.isLoading { recovery.finish() }
      return
    }
    self.navigation = nil
    if restoreURL != nil {
      retryRestore()
    } else {
      cover.isHidden = true
      recovery.fail(error)
    }
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
    guard live else { return }
    pendingPolicy &+= 1
    navigation = nil
    if restoreURL != nil { retryRestore() }
    else { recovery.terminated() }
  }

  func flushPublication() {
    if deferredPublication { publish() }
  }

  private func publish() {
    deferredPublication = tracking
    guard !deferredPublication else { return }
    guard live, let url = web.url, url.isWebPage || document?.allows(url) == true else {
      return
    }
    let value = Navigation(
      url: url.absoluteString, title: web.title ?? (url.isFileURL ? url.lastPathComponent : url.host ?? url.absoluteString),
      isLoading: web.isLoading, canGoBack: history.canMove(-1, in: web),
      canGoForward: history.canMove(1, in: web), isAudible: signals.isAudible)
    Task { [weak self, store, token] in
      guard let self, live, token == self.token else { return }
      if tracking {
        deferredPublication = true
        return
      }
      do {
        try await store.updateTabNavigation(token, value)
        guard live, self.token == token else { return }
        onChange?()
      } catch { report?(error) }
    }
  }

  private func bindScrollView() {
    func find(_ view: NSView) -> NSScrollView? {
      if let scroll = view as? NSScrollView { return scroll }
      for child in view.subviews { if let scroll = find(child) { return scroll } }
      return nil
    }
    let target = (web.enclosingScrollView ?? find(web))?.contentView
    guard target !== clip else { return }
    NotificationCenter.default.removeObserver(
      self, name: NSView.boundsDidChangeNotification, object: clip)
    clip = target
    guard let target else { return }
    target.postsBoundsChangedNotifications = true
    NotificationCenter.default.addObserver(
      self, selector: #selector(boundsChanged),
      name: NSView.boundsDidChangeNotification, object: target)
    boundsChanged()
  }

  @objc private func boundsChanged() {
    guard let clip else { return }
    scroll.observe(
      scrollY: clip.bounds.minY, maxScrollY: max(0, clip.documentRect.height - clip.bounds.height))
    onScroll?()
    refreshImage()
  }

  func pauseCapture() { capture?.cancel() }

  func refreshImage() {
    dirty = true
    revision &+= 1
    capture?.cancel()
    guard loaded, !tracking, !web.isLoading else { return }
    capture = Task { [weak self, token] in
      do { try await Task.sleep(for: .milliseconds(180)) } catch { return }
      guard let self, live, loaded, !web.isLoading, !Task.isCancelled, !bounds.isEmpty,
        token == self.token,
        let image = try? await web.takeSnapshot(configuration: nil),
        !Task.isCancelled, live, token == self.token, image.isValid
      else { return }
      self.image = image
      do { _ = try await checkpoint(image: image) } catch { report?(error) }
    }
  }

  func checkpoint(image: NSImage? = nil) async throws -> Checkpoint? {
    let point = clip?.bounds.origin ?? fallbackOffset
    guard !tracking, live, !Task.isCancelled, let url = web.url, !bounds.isEmpty,
      let snapshotHistory = history.snapshot(in: web, offset: point),
      snapshotHistory.isRestorable
    else { return nil }
    let start = token
    let version = revision
    guard try await store.saveHistory(snapshotHistory, for: start), live, !tracking,
      token == start, !Task.isCancelled, revision == version
    else { return nil }
    let snapshot: NSImage
    if let image {
      snapshot = image
    } else {
      snapshot = try await web.takeSnapshot(configuration: nil)
    }
    func valid() -> Bool {
      live && !tracking && !Task.isCancelled && token == start && revision == version && web.url == url
    }
    guard valid(), snapshot.isValid else { return nil }
    if !history.portable, let state = web.interactionState as? Data, !state.isEmpty {
      guard let cgImage = snapshot.cgImage(forProposedRect: nil, context: nil, hints: nil),
        let pixels = await Self.encodePreview(cgImage), valid()
      else { return nil }
      let data = WebKitCheckpoint(url: url.absoluteString, state: state, snapshot: pixels)
      guard try await store.saveCheckpoint(data, for: start) else { return nil }
    } else {
      // A partial native list must never shadow the complete portable history.
      try await store.deleteTabNativeState(tabId: key.tab, kind: .interaction)
    }
    guard valid() else { return nil }
    dirty = false
    return Checkpoint(image: snapshot, url: url)
  }

  @concurrent private static func encodePreview(_ image: CGImage) async -> Data? {
    let buffer = NSMutableData()
    guard
      let destination = CGImageDestinationCreateWithData(
        buffer, UTType.jpeg.identifier as CFString, 1, nil)
    else { return nil }
    let options = [kCGImageDestinationLossyCompressionQuality: 0.82] as CFDictionary
    CGImageDestinationAddImage(destination, image, options)
    guard CGImageDestinationFinalize(destination) else { return nil }
    return buffer as Data
  }

  func close() {
    live = false
    capture?.cancel()
    observation?.invalidate()
    NotificationCenter.default.removeObserver(self)
    recovery.pause()
    web.navigationDelegate = nil
    web.uiDelegate = nil
    notifications.invalidate(closing: true)
    let content = web.configuration.userContentController
    blocker.detach(content)
    signals.detach(content)
    content.removeAllScriptMessageHandlers()
    content.removeAllUserScripts()
    web.stopLoading()
    web.removeFromSuperview()
    removeFromSuperview()
  }
}
