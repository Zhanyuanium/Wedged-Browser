#if DIRECT_DIST
  import WebKit

  // [STORE-GATE: MAC-INSPECTOR]
  @MainActor enum NativeInspector {
    static func enable(_ preferences: WKPreferences) {
      guard preferences.responds(to: NSSelectorFromString("setDeveloperExtrasEnabled:")) else {
        return
      }
      preferences.setValue(true, forKey: "developerExtrasEnabled")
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
