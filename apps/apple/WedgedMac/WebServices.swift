import WebKit
import WedgedCoreBridge

extension SurfacePool {
  func makeExtensions() -> WebExtensions {
    let registry = WebExtensions(profile: profile, dataStore: dataStore)
    var popup: NSPopover?
    registry.dismiss = {
      popup?.close()
      popup = nil
    }
    registry.present = { [weak self] action in
      guard let self, let popover = action.popupPopover else {
        throw URLError(.resourceUnavailable)
      }
      popup?.close()
      popup = popover
      popover.behavior = .transient
      popover.show(
        relativeTo: NSRect(x: bounds.midX, y: 42, width: 1, height: 1), of: self,
        preferredEdge: .maxY)
    }
    registry.ask = { [weak self] name, permissions in
      guard let window = self?.window else { return false }
      let alert = NSAlert()
      alert.messageText = chromeText("extensions.permissions") + " · " + name
      alert.informativeText = permissions
      alert.addButton(withTitle: chromeText("common.allow"))
      alert.addButton(withTitle: chromeText("common.deny"))
      return await alert.beginSheetModal(for: window) == .alertFirstButtonReturn
    }
    return registry
  }
}

extension Surface {
  func configureNotifications() {
    notifications.foreground = { [weak self] web in
      self?.key.profile.isPrivate == false && web.window?.isKeyWindow == true
        && !web.isHiddenOrHasHiddenAncestor
        && (self?.superview as? SurfacePool)?.current === self
    }
    notifications.ask = { web, id in
      guard let window = web.window, window.attachedSheet == nil else { return false }
      let alert = NSAlert()
      alert.messageText = chromeText("permission.notifications", ["origin": id])
      alert.addButton(withTitle: chromeText("common.allow"))
      alert.addButton(withTitle: chromeText("common.deny"))
      return await alert.beginSheetModal(for: window) == .alertFirstButtonReturn
    }
  }
}
