import UserNotifications
import WebKit
import WedgedCoreBridge

@MainActor
final class Extensions {
  let controller: WKWebExtensionController
  private let window = ExtensionWindow()
  private weak var anchor: NSView?
  private var popup: NSPopover?
  private var contexts: [String: WKWebExtensionContext] = [:]
  private var grants: [String: Bool] = [:]
  private(set) var native: [String: String] = [:]
  private var access: [URL] = []
  private var loading = Set<String>()
  private var enabled = Set<String>()
  private lazy var delegate = ExtensionHost { [weak self] action, _ in
    guard let self, let anchor, let popover = action.popupPopover,
      window.activeTabID != nil
    else { throw URLError(.resourceUnavailable) }
    popup?.close()
    popup = popover
    popover.behavior = .transient
    let rect = NSRect(x: anchor.bounds.midX, y: 42, width: 1, height: 1)
    popover.show(relativeTo: rect, of: anchor, preferredEdge: .maxY)
  }

  init(anchor: NSView, profile: Profile, dataStore: WKWebsiteDataStore) {
    self.anchor = anchor
    let config: WKWebExtensionController.Configuration
    switch profile {
    case .primary: config = .default()
    case .persistent(let id): config = .init(identifier: id)
    case .ephemeral: config = .nonPersistent()
    }
    config.defaultWebsiteDataStore = dataStore
    controller = WKWebExtensionController(configuration: config)
    window.privateBrowsing = profile.isPrivate
    delegate.windows = [window]
    delegate.focused = window
    controller.delegate = delegate
    controller.didOpenWindow(window)
    controller.didFocusWindow(window)
  }

  func update(tabs: [TabNodeSnapshot], active: String?, view: (String) -> WKWebView?) {
    let known = Dictionary(uniqueKeysWithValues: window.contentTabs.map { ($0.id, $0) })
    let old = window.activeTabID.flatMap { known[$0] }
    let live = tabs.map { tab in
      let adapter = known[tab.id] ?? ExtensionTab(id: tab.id, view: nil)
      adapter.view = view(tab.id)
      return adapter
    }
    if window.activeTabID != active { popup?.close() }
    window.activeTabID = active
    window.contentTabs = live
    let ids = Set(tabs.map(\.id))
    for tab in known.values where !ids.contains(tab.id) { controller.didCloseTab(tab) }
    for tab in live where known[tab.id] == nil { controller.didOpenTab(tab) }
    if let selected = live.first(where: { $0.id == active }), selected !== old {
      controller.didActivateTab(selected, previousActiveTab: old)
    }
  }

  func perform(_ id: String) {
    guard let tab = window.contentTabs.first(where: { $0.id == window.activeTabID }) else { return }
    contexts[id]?.performAction(for: tab)
  }

  // A user-selected, already native Safari app extension. CRX and ZIP never enter this path.
  func loadNative(_ url: URL) async throws {
    let granted = url.startAccessingSecurityScopedResource()
    var retained = false
    defer { if granted && !retained { url.stopAccessingSecurityScopedResource() } }
    guard url.pathExtension == "appex", let bundle = Bundle(url: url),
      let identifier = bundle.bundleIdentifier
    else { throw CocoaError(.fileReadCorruptFile) }
    let id = "native." + identifier
    guard native[id] == nil else { return }
    let ext = try await WKWebExtension(appExtensionBundle: bundle)
    let name = ext.displayName ?? identifier
    guard let host = anchor?.window, try await authorize(ext, name: name, id: id, host: host) else {
      return
    }
    native[id] = name
    retained = granted
    if granted { access.append(url) }
  }

  private func authorize(_ ext: WKWebExtension, name: String, id: String, host: NSWindow)
    async throws -> Bool
  {
    let context = WKWebExtensionContext(for: ext)
    context.uniqueIdentifier = id
    let alert = NSAlert()
    alert.messageText = "Allow \(name) to read and change all websites?"
    alert.informativeText =
      "<all_urls>\n" + ext.requestedPermissions.map(\.rawValue).sorted().joined(separator: ", ")
    alert.addButton(withTitle: "Allow")
    alert.addButton(withTitle: "Deny")
    let allowed = await alert.beginSheetModal(for: host) == .alertFirstButtonReturn
    guard anchor?.window === host, enabled.contains(id) || id.hasPrefix("native.") else {
      return false
    }
    grants[id] = allowed
    let pattern = try WKWebExtension.MatchPattern(string: "<all_urls>")
    context.setPermissionStatus(allowed ? .grantedExplicitly : .deniedExplicitly, for: pattern)
    guard allowed else { return false }
    for permission in ext.requestedPermissions {
      context.setPermissionStatus(.grantedExplicitly, for: permission)
    }
    try controller.load(context)
    contexts[id] = context
    return true
  }

  func reconcile(_ records: [InstalledExtensionInfo], report: @escaping (Error) -> Void) {
    let valid = records.filter { $0.enabled && $0.targetProfile == "AppleWKExt" }
    enabled = Set(valid.map(\.extensionId))
    for (id, context) in contexts where !enabled.contains(id) && native[id] == nil {
      do {
        try controller.unload(context)
        contexts[id] = nil
      } catch { report(error) }
    }
    for record in valid {
      let id = record.extensionId
      guard contexts[id] == nil, grants[id] != false, loading.insert(id).inserted else { continue }
      Task {
        defer { loading.remove(id) }
        do {
          let root = URL(filePath: record.unpackedDir, directoryHint: .isDirectory)
          let ext = try await WKWebExtension(resourceBaseURL: root)
          guard enabled.contains(id), let host = anchor?.window else { return }
          _ = try await authorize(ext, name: record.name, id: id, host: host)
        } catch { report(error) }
      }
    }
  }

  func close() {
    enabled.removeAll()
    popup?.close()
    controller.didCloseWindow(window)
    controller.delegate = nil
    delegate.windows = []
    contexts.removeAll()
    anchor = nil
    for url in access { url.stopAccessingSecurityScopedResource() }
    access.removeAll()
  }
}

@MainActor
final class PageNotifications: NSObject, WKScriptMessageHandlerWithReply {
  private var origin: String?
  private var pending = false
  private var last = Date.distantPast
  private var generation = UUID()
  private var live = true

  static let name = "wedgedNotification"
  func install(_ content: WKUserContentController) {
    content.addScriptMessageHandler(self, contentWorld: .page, name: Self.name)
    let source = """
      (() => {
        if (!isSecureContext) return;
        const post = value => window.webkit.messageHandlers.wedgedNotification.postMessage(value);
        let permission = 'default';
        window.Notification = class Notification extends EventTarget {
          static get permission() { return permission; }
          static async requestPermission(callback) {
            if (!navigator.userActivation.isActive) return permission;
            permission = await post({ask: true});
            callback?.(permission);
            return permission;
          }
          constructor(title, options = {}) {
            super();
            if (permission === 'granted') post({title: String(title), body: String(options.body || '')});
          }
        };
      })()
      """
    content.addUserScript(
      .init(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true))
  }

  func invalidate(closing: Bool = false) {
    generation = UUID()
    origin = nil
    live = !closing
  }

  func userContentController(
    _ userContentController: WKUserContentController,
    didReceive message: WKScriptMessage
  ) async -> (Any?, String?) {
    let site = message.frameInfo.securityOrigin
    guard live, message.frameInfo.isMainFrame, site.protocol == "https", !site.host.isEmpty,
      let web = message.webView, let window = web.window, window.isKeyWindow,
      !web.isHiddenOrHasHiddenAncestor, web.url?.host == site.host,
      let values = message.body as? [String: Any]
    else { return ("denied", nil) }
    let id = "\(site.host):\(site.port)"
    let token = generation
    let center = UNUserNotificationCenter.current()
    do {
      if values["ask"] as? Bool == true {
        guard !pending, window.attachedSheet == nil else { return ("denied", nil) }
        pending = true
        defer { pending = false }
        let alert = NSAlert()
        alert.messageText = "Allow notifications from \(id) while this page is open?"
        alert.addButton(withTitle: "Allow")
        alert.addButton(withTitle: "Deny")
        guard await alert.beginSheetModal(for: window) == .alertFirstButtonReturn,
          token == generation, try await center.requestAuthorization(options: [.alert, .sound]),
          generation == token
        else { return ("denied", nil) }
        origin = id
        return ("granted", nil)
      }
      guard origin == id, let title = values["title"] as? String,
        Date().timeIntervalSince(last) > 1
      else { return ("denied", nil) }
      last = Date()
      let content = UNMutableNotificationContent()
      content.title = "\(site.host) · " + title.prefix(100)
      content.body = String((values["body"] as? String ?? "").prefix(512))
      try await center.add(.init(identifier: UUID().uuidString, content: content, trigger: nil))
      return ("granted", nil)
    } catch { return ("denied", nil) }
  }
}
