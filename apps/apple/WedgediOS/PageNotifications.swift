import UIKit
import UserNotifications
import WebKit
import WedgedCoreBridge

final class NotificationPresenter: NSObject, UNUserNotificationCenterDelegate, Sendable {
    static let shared = NotificationPresenter()
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification)
        async -> UNNotificationPresentationOptions
    { [.banner, .sound] }
}

extension BrowserController {
    func askPermission(_ title: String, details: String) async -> Bool {
        guard presentedViewController == nil, view.window != nil else { return false }
        return await withCheckedContinuation { continuation in
            let sheet = UIAlertController(title: title, message: details, preferredStyle: .alert)
            sheet.item(chromeText("common.deny"), style: .cancel) { continuation.resume(returning: false) }
            sheet.item(chromeText("common.allow")) { continuation.resume(returning: true) }
            present(sheet, animated: true)
        }
    }
}

extension Surface {
    func configureNotifications() {
        UNUserNotificationCenter.current().delegate = NotificationPresenter.shared
        notifications.foreground = { [weak self] web in
            guard let self, let owner = pool?.host else { return false }
            return owner.active === self && !owner.isPrivate && web.window?.isKeyWindow == true
                && UIApplication.shared.applicationState == .active
        }
        notifications.ask = { [weak self] _, id in
            await self?.pool?.host?.askPermission(
                chromeText("permission.notifications", ["origin": id]), details: "") ?? false
        }
    }
}
