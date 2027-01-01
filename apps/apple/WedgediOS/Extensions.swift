import WebKit
import WedgedCoreBridge

extension BrowserController {
    func configureExtensions() {
        let registry = pool.extensions
        weak var presented: UIViewController?
        registry.dismiss = { presented?.dismiss(animated: false) }
        registry.ask = { [weak self] name, permissions in
            await self?.askPermission(chromeText("extensions.permissions") + " · " + name, details: permissions) ?? false
        }
        registry.present = { [weak self] action in
            guard let owner = self, let popup = action.popupViewController,
                owner.presentedViewController == nil
            else { throw URLError(.resourceUnavailable) }
            if owner.traitCollection.userInterfaceIdiom == .pad {
                popup.modalPresentationStyle = .popover
                owner.anchor(popup)
            } else {
                popup.modalPresentationStyle = .pageSheet
                popup.sheetPresentationController?.detents = [.medium(), .large()]
            }
            presented = popup
            owner.present(popup, animated: true)
        }
    }

    func runExtension(_ id: String) {
        if id == "reader", let url = Bundle.main.url(forResource: "ReadingTime", withExtension: "bundle") {
            Task {
                do { try await pool.extensions.performBuiltIn(id, directory: url) } catch { report(error) }
            }
        } else {
            pool.extensions.perform(id)
        }
    }

    func extensionsMenu() {
        let sheet = actions(chromeText("page.extensions"))
        if let manifest = Bundle.main.url(forResource: "ReadingTime", withExtension: "bundle")?
            .appending(path: "manifest.json"),
           let data = try? Data(contentsOf: manifest),
           let info = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let name = info["name"] as? String {
            sheet.item(name) { [weak self] in self?.runExtension("reader") }
        }
        #if DIRECT_DIST
            for item in store.model?.extensions ?? [] where item.enabled && item.targetProfile == "AppleWKExt" {
                sheet.item(item.name) { [weak self] in self?.runExtension(item.extensionId) }
            }
            addInstallActions(to: sheet)
        #endif
        present(sheet, animated: true)
    }
}
