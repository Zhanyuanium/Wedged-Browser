import UIKit
import UserNotifications
import WebKit

final class NotificationPresenter: NSObject, UNUserNotificationCenterDelegate, Sendable {
    static let shared = NotificationPresenter()
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification)
        async -> UNNotificationPresentationOptions
    { [.banner, .sound] }
}

@MainActor
final class PageNotifications: NSObject, WKScriptMessageHandlerWithReply {
    weak var surface: Surface?
    private var permissions = [String: String]()
    private var asking = false
    private let channel = "wedgedNotification"

    func install(on controller: WKUserContentController) {
        controller.addScriptMessageHandler(self, contentWorld: .page, name: channel)
        let source = """
            (() => {
              if (!isSecureContext) return;
              const post = payload => webkit.messageHandlers.wedgedNotification.postMessage(payload);
              let permission = 'default';
              class PageNotification extends EventTarget {
                static get permission() { return permission }
                static async requestPermission(callback) {
                  permission = await post({action:'request'});
                  if (callback) callback(permission);
                  return permission;
                }
                constructor(title, options = {}) {
                  super();
                  if (permission !== 'granted') throw new DOMException('Permission required', 'NotAllowedError');
                  post({action:'show', title:String(title).slice(0,128), body:String(options.body || '').slice(0,512)});
                }
              }
              Object.defineProperty(window, 'Notification', {value:PageNotification, configurable:true});
              post({action:'status'}).then(value => {permission = value});
            })();
            """
        controller.addUserScript(.init(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    }

    func userContentController(
        _ userContentController: WKUserContentController, didReceive message: WKScriptMessage,
        replyHandler reply: @escaping @MainActor @Sendable (Any?, String?) -> Void
    ) {
        let origin = message.frameInfo.securityOrigin
        guard message.frameInfo.isMainFrame, origin.protocol == "https",
            let page = surface, let owner = page.pool?.host, owner.active === page, !owner.isPrivate,
            page.web.window != nil, page.web.url?.host == origin.host,
            UIApplication.shared.applicationState == .active,
            let input = message.body as? [String: String]
        else {
            reply("denied", nil)
            return
        }
        let site = "\(origin.host):\(origin.port)"
        let status = permissions[site] ?? "default"
        let center = UNUserNotificationCenter.current()
        switch input["action"] {
        case "request" where status == "default" && !asking && owner.presentedViewController == nil:
            asking = true
            let token = page.token
            let sheet = UIAlertController(
                title: "Allow notifications from \(site)?",
                message: "Only while the page is active.", preferredStyle: .alert)
            sheet.item("Deny", style: .cancel) { [weak self] in
                self?.asking = false
                self?.permissions[site] = "denied"
                reply("denied", nil)
            }
            sheet.item("Allow") { [weak self] in
                Task { @MainActor in
                    let granted = (try? await center.requestAuthorization(options: [.alert, .sound])) == true
                    let result = granted && self?.surface?.token == token ? "granted" : "denied"
                    self?.asking = false
                    self?.permissions[site] = result
                    reply(result, nil)
                }
            }
            owner.present(sheet, animated: true)
        case "show" where status == "granted":
            center.delegate = NotificationPresenter.shared
            let content = UNMutableNotificationContent()
            content.title = "\(origin.host) · " + String((input["title"] ?? "").prefix(128))
            content.body = String((input["body"] ?? "").prefix(512))
            center.add(.init(identifier: UUID().uuidString, content: content, trigger: nil)) { _ in }
            reply(status, nil)
        default: reply(status, nil)
        }
    }
}
