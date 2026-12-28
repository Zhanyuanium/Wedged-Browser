import UserNotifications
import WebKit

@MainActor
public final class PageNotifications: NSObject, WKScriptMessageHandlerWithReply {
    public var foreground: ((WKWebView) -> Bool)?
    public var ask: ((WKWebView, String) async -> Bool)?
    private var origin: String?
    private var pending = false
    private var last = Date.distantPast
    private var generation = UUID()
    private var live = true

    static let name = "wedgedNotification"
    public func install(_ content: WKUserContentController) {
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

    public func invalidate(closing: Bool = false) {
        generation = UUID()
        origin = nil
        live = !closing
    }

    public func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) async -> (Any?, String?) {
        let site = message.frameInfo.securityOrigin
        guard live, message.frameInfo.isMainFrame, site.protocol == "https", !site.host.isEmpty,
            let web = message.webView, foreground?(web) == true, web.url?.host == site.host,
            web.url?.scheme == "https", (web.url?.port ?? 443) == (site.port == 0 ? 443 : site.port),
            let values = message.body as? [String: Any]
        else { return ("denied", nil) }
        let id = "\(site.host):\(site.port)"
        let token = generation
        let center = UNUserNotificationCenter.current()
        do {
            if values["ask"] as? Bool == true {
                guard !pending, let ask else { return ("denied", nil) }
                pending = true
                defer { pending = false }
                guard await ask(web, id), token == generation, foreground?(web) == true,
                    try await center.requestAuthorization(options: [.alert, .sound]),
                    generation == token, foreground?(web) == true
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
