import WebKit
import ImageIO
import UniformTypeIdentifiers
import WedgedContentBlocking
import WedgedCoreBridge
import WedgedMotion

enum Profile: Hashable {
  case primary
  case persistent(UUID)
  case ephemeral(UUID)
  @MainActor var dataStore: WKWebsiteDataStore {
    switch self {
    case .primary: .default()
    case .persistent(let id): WKWebsiteDataStore(forIdentifier: id)
    case .ephemeral: .nonPersistent()
    }
  }
  var isPrivate: Bool { if case .ephemeral = self { true } else { false } }
}

struct SurfaceKey: Hashable {
  let profile: Profile
  let tab: String
}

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

@MainActor
final class Surface: NSView, WKNavigationDelegate, WKUIDelegate {
  let key: SurfaceKey
  let web: WKWebView
  let store: BrowserStore
  let blocker: ContentBlocker
  let notifications = PageNotifications()
  let cover = Preview()
  private let welcome = NSTextField(labelWithString: "Wedged\n⌘L to search or enter an address")
  private var loaded = false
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
  private var request = UUID()
  private var live = true
  private var restoreURL: URL?
  private var fallbackY = 0.0
  private var observedExtent = 0.0

  init(
    key: SurfaceKey, store: BrowserStore, blocker: ContentBlocker,
    dataStore: WKWebsiteDataStore, extensions: Extensions
  ) {
    self.key = key
    self.store = store
    self.blocker = blocker
    token = store.beginNavigation(tabId: key.tab)
    let config = WKWebViewConfiguration()
    config.websiteDataStore = dataStore
    config.webExtensionController = extensions.controller
    notifications.install(config.userContentController)
    #if DIRECT_DIST
      NativeInspector.enable(config.preferences)
    #endif
    web = WKWebView(frame: .zero, configuration: config)
    super.init(frame: .zero)
    web.isInspectable = true
    web.navigationDelegate = self
    web.uiDelegate = self
    web.allowsBackForwardNavigationGestures = true
    addSubview(web)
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

  override func layout() {
    super.layout()
    if web.frame != bounds {
      web.frame = bounds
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
          web.load(URLRequest(url: url))
          return
        }
        cover.image = image
        cover.isHidden = false
        restoreURL = url
        web.interactionState = saved.state
        Task { [weak self] in
          try? await Task.sleep(for: .seconds(2))
          guard let self, live, restoreURL == url, !web.isLoading else { return }
          retryRestore()
        }
      }
    } else {
      web.isHidden = true
      welcome.isHidden = false
      let title = NSMutableAttributedString(string: welcome.stringValue)
      title.addAttribute(
        .font, value: NSFont.systemFont(ofSize: 24, weight: .semibold),
        range: NSRange(location: 0, length: 6))
      let centered = NSMutableParagraphStyle()
      centered.alignment = .center
      title.addAttribute(
        .paragraphStyle, value: centered, range: NSRange(location: 0, length: title.length))
      welcome.attributedStringValue = title
    }
  }

  private func retryRestore() {
    if let restoreURL {
      self.restoreURL = nil
      web.load(URLRequest(url: restoreURL))
    }
  }

  func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async
    -> WKNavigationActionPolicy
  {
    guard live, let url = action.request.url, !url.isFileURL else { return .cancel }
    guard action.targetFrame?.isMainFrame == true, let host = url.host else { return .allow }
    guard !host.hasSuffix(".local.wedged.invalid") else { return .cancel }
    let generation = UUID()
    request = generation
    do {
      let filters =
        host == "127.0.0.1" ? nil : try await store.cosmeticFilters(pageURL: url.absoluteString)
      guard request == generation, live else { return .cancel }
      try blocker.attach(web.configuration.userContentController, host: host, filters: filters) {
        [weak web] in
        web?.reload()
      }
    } catch { report?(error) }
    return live && request == generation ? .allow : .cancel
  }

  func webView(
    _ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
    for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures
  ) -> WKWebView? {
    if let url = URL.web(navigationAction.request.url?.absoluteString) { onOpen?(url) }
    return nil
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
    token = store.beginNavigation(tabId: key.tab)
    notifications.invalidate()
    capture?.cancel()
  }

  func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
    loaded = false
    image = nil
    welcome.isHidden = true
    web.isHidden = false
    scroll = ScrollFollower()
    fallbackY = 0
    observedExtent = 0
    scroll.observe(scrollY: 0, maxScrollY: 0)
    bindScrollView()
    publish()
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    if restoreURL != nil, URL.web(web.url?.absoluteString) == nil {
      retryRestore()
      return
    }
    restoreURL = nil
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
    guard (error as NSError).code != NSURLErrorCancelled else { return }
    if restoreURL != nil {
      retryRestore()
    } else {
      cover.isHidden = true
      report?(error)
    }
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
    if live { webView.reload() }
  }

  private func publish() {
    guard live, let url = URL.web(web.url?.absoluteString), url.host != "127.0.0.1" else { return }
    let value = Navigation(
      url: url.absoluteString, title: web.title ?? url.host ?? url.absoluteString,
      isLoading: web.isLoading, canGoBack: web.canGoBack, canGoForward: web.canGoForward)
    Task { [weak self, store, token] in
      do {
        try await store.updateTabNavigation(token, value)
        guard let self, live, self.token == token else { return }
        onChange?()
      } catch { self?.report?(error) }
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

  // Some WebKit surfaces have no AppKit clip view. Never integrate both signals.
  func wheel(_ event: NSEvent) {
    if event.phase.contains(.began) { bindScrollView() }
    guard clip == nil else { return }
    fallbackY = max(
      0, fallbackY - event.scrollingDeltaY * (event.hasPreciseScrollingDeltas ? 1 : 12))
    observedExtent = max(observedExtent, fallbackY)
    scroll.observe(scrollY: fallbackY, maxScrollY: observedExtent)
    onScroll?()
    refreshImage()
  }

  func refreshImage(immediate: Bool = false) {
    capture?.cancel()
    guard loaded, !web.isLoading else { return }
    capture = Task { [weak self, token] in
      if !immediate { try? await Task.sleep(for: .milliseconds(180)) }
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
    let list = web.backForwardList
    guard let item = list.currentItem, let url = URL.web(web.url?.absoluteString), item.url == url,
      !web.isLoading, !bounds.isEmpty
    else { return nil }
    let items = list.backList + [item] + list.forwardList
    guard items.allSatisfy({ URL.web($0.url.absoluteString) != nil && $0.url.host != "127.0.0.1" })
    else { return nil }
    let history = NavigationHistorySnapshot(
      currentIndex: Int32(list.backList.count),
      entries: items.map { .init(url: $0.url.absoluteString, title: $0.title ?? "") },
      scrollX: Double(clip?.bounds.minX ?? 0),
      scrollY: clip.map { Double($0.bounds.minY) } ?? fallbackY)
    let start = token
    let snapshot: NSImage
    if let image { snapshot = image } else { snapshot = try await web.takeSnapshot(configuration: nil) }
    guard live, token == start, web.url == url, snapshot.isValid,
      let state = web.interactionState as? Data, !state.isEmpty,
      let cgImage = snapshot.cgImage(forProposedRect: nil, context: nil, hints: nil),
      let pixels = await Self.encodePreview(cgImage), live, token == start, !Task.isCancelled
    else { return nil }
    // Only explicit eviction saves syncable history. Frequent image refreshes are device-local.
    if image == nil {
      guard try await store.saveHistory(history, for: start), token == start, live else { return nil }
    }
    let data = WebKitCheckpoint(url: url.absoluteString, state: state, snapshot: pixels)
    guard try await store.saveCheckpoint(data, for: start), token == start, live else { return nil }
    return Checkpoint(image: snapshot, url: url)
  }

  @concurrent private static func encodePreview(_ image: CGImage) async -> Data? {
    let buffer = NSMutableData()
    guard let destination = CGImageDestinationCreateWithData(
      buffer, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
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
    web.navigationDelegate = nil
    web.uiDelegate = nil
    notifications.invalidate(closing: true)
    let content = web.configuration.userContentController
    blocker.detach(content)
    content.removeAllScriptMessageHandlers()
    content.removeAllUserScripts()
    web.stopLoading()
    web.removeFromSuperview()
    removeFromSuperview()
  }
}
