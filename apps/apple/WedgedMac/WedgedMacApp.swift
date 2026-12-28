import AppKit
import WedgedCoreBridge
import UserNotifications

#if (DIRECT_DIST && STORE_COMPLIANT) || (!DIRECT_DIST && !STORE_COMPLIANT)
  #error("Select exactly one distribution track")
#endif

@main @MainActor
final class WedgedMacApp: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
  private var browsers: [Browser] = []
  private var active: Browser? { (NSApp.keyWindow as? BrowserWindow)?.browser ?? browsers.first }
  private var quitting = false
  private var terminationPending = false
  private var readyToExit = false
  private var closing: [ObjectIdentifier: Task<Bool, Never>] = [:]
  private var launched = false
  private var pending: [URL] = []

  static func main() {
    let app = NSApplication.shared
    let delegate = WedgedMacApp()
    app.delegate = delegate
    withExtendedLifetime(delegate) { app.run() }
  }

  func applicationDidFinishLaunching(_ notification: Notification) {
    launched = true
    for url in pending { route(url) }
    pending.removeAll()
    if browsers.isEmpty { open() }
    NSApp.activate()
    buildMenu()
    UNUserNotificationCenter.current().delegate = self
    #if DEBUG
      let seed = CommandLine.arguments.contains("--wedged-persistence-seed")
      if (seed || CommandLine.arguments.contains("--wedged-persistence-verify")), let browser = browsers.first {
        Task { await MacSmoke.persistence(browser, seed: seed) }
      } else if CommandLine.arguments.contains("--wedged-smoke"), let browser = browsers.first {
        Task { await MacSmoke.run(browser) }
      }
    #endif
  }
  nonisolated func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    willPresent notification: UNNotification
  ) async -> UNNotificationPresentationOptions { [.banner, .sound] }

  @discardableResult
  func open(start: URL? = nil, profile: Profile = .primary, standalone: Bool = false) -> Browser {
    // Standalone windows share website data but must never replace the browser's active tab.
    let shared = browsers.first { !$0.standalone && $0.profile == profile }
    let store = standalone ? BrowserStore(configuration: .init(dbPath: ":memory:"))
      : shared?.store ?? BrowserStore(configuration: .init(dbPath: profile.database?.path ?? ":memory:"))
    let browser = Browser(store: store, start: start, profile: profile, standalone: standalone)
    browsers.append(browser)
    browser.onClose = { [weak self] closed in
      guard let self else { return }
      browsers.removeAll { $0 === closed }
      if !browsers.contains(where: { $0.store === closed.store }) { drain(closed.store) }
      if browsers.isEmpty { NSApp.terminate(nil) }
    }
    return browser
  }
  func application(_ application: NSApplication, open urls: [URL]) {
    if launched { urls.forEach(route) } else { pending.append(contentsOf: urls) }
  }
  private func route(_ url: URL) {
    if url.isFileURL && ["html", "htm"].contains(url.pathExtension.lowercased()) {
      let browser = open(profile: .ephemeral(UUID()))
      browser.externalHTML(url)
    }
    #if DIRECT_DIST
      if let start = Launcher.resolve(url) { open(start: start, standalone: true) }
    #endif
  }

  private func armDeadline() {
    guard !quitting else { return }
    quitting = true
    // Last-resort process deadline independent of a blocked main actor or worker destructor.
    DispatchQueue.global(qos: .userInteractive).asyncAfter(deadline: .now() + .milliseconds(400)) {
      Darwin._exit(EXIT_SUCCESS)
    }
  }
  func willClose(_ browser: Browser) {
    if browsers.count == 1 && browsers.first === browser { armDeadline() }
  }
  private func drain(_ store: BrowserStore) {
    let id = ObjectIdentifier(store)
    guard closing[id] == nil else { return }
    closing[id] = Task {
      let done = await store.closeWithTimeoutMs(500)
      closing[id] = nil
      return done
    }
  }

  func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
    if readyToExit { return .terminateNow }
    guard !terminationPending else { return .terminateCancel }
    terminationPending = true
    armDeadline()
    for browser in browsers {
      drain(browser.store)
      browser.shutdown()
    }
    let tasks = Array(closing.values)
    Task {
      var drained = true
      for task in tasks where !(await task.value) { drained = false }
      #if DEBUG
        print("PROFILE_DRAINED", drained)
        fflush(nil)
      #endif
      readyToExit = true
      sender.terminate(nil)
    }
    // Return to the normal run loop so MainActor can resume after the worker drains.
    return .terminateCancel
  }

  private func buildMenu() {
    let main = NSMenu()
    func group(_ name: String) -> NSMenu {
      let item = main.addItem(withTitle: name, action: nil, keyEquivalent: "")
      let menu = NSMenu(title: name)
      item.submenu = menu
      return menu
    }
    func command(
      _ menu: NSMenu, _ title: String, _ key: String, _ action: Selector,
      _ mask: NSEvent.ModifierFlags = .command
    ) {
      menu.addItem(withTitle: title, action: action, keyEquivalent: key).keyEquivalentModifierMask =
        mask
    }
    let app = group("Wedged")
    command(app, "Hide Wedged", "h", #selector(NSApplication.hide(_:)))
    command(app, "Quit Wedged", "q", #selector(NSApplication.terminate(_:)))
    let file = group("File")
    command(file, "New Window", "n", #selector(newWindow))
    command(file, "New Private Window", "n", #selector(newPrivate), [.command, .shift])
    command(file, "New Tab", "t", #selector(newTab))
    command(file, "Authorize Local Project Folder…", "o", #selector(folder))
    command(file, "Close Tab", "w", #selector(closeTab))
    let edit = group("Edit")
    command(edit, "Cut", "x", #selector(NSText.cut(_:)))
    command(edit, "Copy", "c", #selector(NSText.copy(_:)))
    command(edit, "Paste", "v", #selector(NSText.paste(_:)))
    command(edit, "Select All", "a", #selector(NSText.selectAll(_:)))
    let view = group("View")
    command(view, "Address", "l", #selector(address))
    command(view, "Toggle Sidebar", "s", #selector(sidebar))
    command(view, "Reload", "r", #selector(reloadPage))
    command(view, "Web Inspector", "i", #selector(inspect), [.option, .command])
    command(view, "Page Options", ",", #selector(options))
    NSApp.mainMenu = main
  }
  @objc func newWindow() { open() }
  @objc func newPrivate() { open(profile: .ephemeral(UUID())) }
  @objc func folder() { active?.openProject() }
  @objc func newTab() { active?.handle(.newTab) }
  @objc func closeTab() {
    if let id = active?.store.model?.activeTabId {
      active?.closeTab(id)
    } else {
      active?.window?.close()
    }
  }
  @objc func address() { active?.handle(.focus) }
  @objc func sidebar() { active?.handle(.tabs) }
  @objc func reloadPage() { active?.pool.current?.web.reload() }
  @objc func inspect() { active?.inspect() }
  @objc func options() { active?.menu() }
}
