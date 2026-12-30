#if DIRECT_DIST
  import WebKit

  // [STORE-GATE: MAC-INSPECTOR]
  @MainActor enum NativeInspector {
    static func enable(_ preferences: WKPreferences) {
      guard preferences.responds(to: NSSelectorFromString("_setDeveloperExtrasEnabled:"))
        || preferences.responds(to: NSSelectorFromString("setDeveloperExtrasEnabled:")) else {
        return
      }
      preferences.setValue(true, forKey: "developerExtrasEnabled")
    }

    static func visible(_ view: WKWebView) -> Bool {
      let getter = NSSelectorFromString("_inspector")
      guard view.responds(to: getter),
        let inspector = view.perform(getter)?.takeUnretainedValue() as? NSObject,
        inspector.responds(to: NSSelectorFromString("isVisible"))
      else { return false }
      return (inspector.value(forKey: "isVisible") as? Bool) == true
    }

    static func show(_ view: WKWebView, detached: Bool) -> Bool {
      let getter = NSSelectorFromString("_inspector")
      let show = NSSelectorFromString("show")
      let mode = NSSelectorFromString(detached ? "detach" : "attach")
      guard view.responds(to: getter),
        let inspector = view.perform(getter)?.takeUnretainedValue() as? NSObject,
        inspector.responds(to: show), inspector.responds(to: mode)
      else { return false }
      inspector.perform(show)
      inspector.perform(mode)
      return true
    }
  }
#endif
