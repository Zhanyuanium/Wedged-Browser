import AppKit
import UniformTypeIdentifiers
import UserNotifications
import WedgedCoreBridge

#if (STORE_BUILD && !STORE_COMPLIANT) || (DIRECT_DIST && STORE_COMPLIANT) || (!DIRECT_DIST && !STORE_COMPLIANT)
  #error("Select exactly one distribution track")
#endif
#if STORE_BUILD
    private typealias RequiredStoreBindings = WedgedCoreBridge.StoreCompliantBindings
#endif

@main @MainActor
final class WedgedMacApp: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
  private var browsers: [Browser] = []
  private var active: Browser? { (NSApp.keyWindow as? BrowserWindow)?.browser ?? browsers.first }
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
    #if DIRECT_DIST
      if let start = Launcher.standaloneStart {
        open(start: start, standalone: true)
      } else {
        Launcher.upgradeLegacyShortcuts()
      }
    #endif
    for url in pending { route(url) }
    pending.removeAll()
    if browsers.isEmpty { open() }
    NSApp.activate()
    buildMenu()
    UNUserNotificationCenter.current().delegate = self
    #if WEDGED_SMOKE
      if CommandLine.arguments.contains("--wedged-extension-smoke"), let browser = browsers.first {
        Task { await MacSmoke.verifyFileExtensions(browser) }
      }
      if CommandLine.arguments.contains("--wedged-handoff-smoke"), browsers.first?.standalone == true {
        Task {
          try? await Task.sleep(for: .seconds(2))
          if let file = NSApp.mainMenu?.item(withTitle: "File")?.submenu,
             let index = file.items.firstIndex(where: { $0.title == "New Window" }) {
            file.performActionForItem(at: index)
          }
        }
      }
      let seed = CommandLine.arguments.contains("--wedged-persistence-seed")
      if seed || CommandLine.arguments.contains("--wedged-persistence-verify"),
        let browser = browsers.first
      {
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
  func open(start: URL? = nil, profile requested: Profile = .primary, standalone: Bool = false,
            document: URL? = nil) -> Browser {
    // The store and extension registry must agree on the profile. An empty
    // workspace must never reconcile against the primary approval file.
    let profile = standalone ? Profile.workspace(UUID()) : requested
    let shared = browsers.first { $0.profile == profile }
    let store = shared?.store ?? BrowserStore(configuration: .init(dbPath: profile.database?.path ?? ":memory:"))
    let browser = Browser(store: store, start: start, profile: profile, standalone: standalone,
                          document: document)
    browsers.append(browser)
    return browser
  }
  func application(_ application: NSApplication, open urls: [URL]) {
    if launched { urls.forEach(route) } else { pending.append(contentsOf: urls) }
  }
  func openDocument(_ url: URL, privately: Bool = false) {
    #if DIRECT_DIST
      if !privately, Launcher.standaloneStart != nil { Launcher.openBrowser(url); return }
    #endif
    open(profile: privately ? .ephemeral(UUID()) : .primary, document: url)
  }
  func openBrowser(_ url: URL? = nil) {
    #if DIRECT_DIST
      if Launcher.standaloneStart != nil { Launcher.openBrowser(url); return }
    #endif
    open(start: url)
  }
  private func route(_ url: URL) {
    if url.isFileURL {
      openDocument(url)
      return
    }
    #if DIRECT_DIST
      if url.scheme == "wedged", url.host == "new-window", Launcher.standaloneStart == nil {
        let input = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "url" }
        openBrowser(URL.web(input?.value))
        return
      }
      if let start = Launcher.resolve(url) { open(start: start, standalone: true) }
    #endif
  }

  private var checkpointTasks: [ObjectIdentifier: Task<Void, Never>] = [:]
  private var quitBudget: ShutdownBudget?

  private func armDeadline() -> ShutdownBudget {
    if let quitBudget { return quitBudget }
    let budget = ShutdownBudget()
    quitBudget = budget
    DispatchQueue.global(qos: .userInteractive).asyncAfter(deadline: budget.deadline) {
      Darwin._exit(EXIT_FAILURE)
    }
    return budget
  }

  func willClose(_ browser: Browser) {
    guard browsers.contains(where: { $0 === browser }) else { return }
    browsers.removeAll { $0 === browser }
    let budget = browsers.isEmpty ? armDeadline() : ShutdownBudget()
    checkpoint(browser, budget)
    if !browsers.contains(where: { $0.store === browser.store }) { drain(browser.store, budget) }
    if browsers.isEmpty { NSApp.terminate(nil) }
  }

  private func checkpoint(_ browser: Browser, _ budget: ShutdownBudget) {
    let id = ObjectIdentifier(browser)
    guard checkpointTasks[id] == nil else { return }
    browser.prepareToClose()
    checkpointTasks[id] = Task {
      await budget.checkpoint {
        guard let page = browser.pool.current, page.dirty else { return }
        page.pauseCapture()
        _ = try? await page.checkpoint()
      }
      browser.shutdown()
      checkpointTasks[id] = nil
    }
  }

  private func drain(_ store: BrowserStore, _ budget: ShutdownBudget) {
    let id = ObjectIdentifier(store)
    guard closing[id] == nil else { return }
    let checkpoints = Array(checkpointTasks.values)
    closing[id] = Task {
      for task in checkpoints { await task.value }
      let done = await store.closeWithTimeoutMs(budget.remainingForRust)
      closing[id] = nil
      return done
    }
  }

  func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
    if readyToExit { return .terminateNow }
    guard !terminationPending else { return .terminateCancel }
    terminationPending = true
    let budget = armDeadline()
    for browser in browsers { checkpoint(browser, budget) }
    for browser in browsers { drain(browser.store, budget) }
    let tasks = Array(closing.values)
    Task {
      var drained = true
      for task in tasks where !(await task.value) { drained = false }
      if !drained { NSLog("Profile drain exceeded its deadline") }
      #if WEDGED_SMOKE
        print("PROFILE_DRAINED", drained)
        fflush(nil)
      #endif
      readyToExit = true
      sender.terminate(nil)
    }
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
    command(file, "Open File…", "o", #selector(chooseFile))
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
    command(view, "Settings…", ",", #selector(options))
    NSApp.mainMenu = main
  }
  @objc func newWindow() { openBrowser() }
  @objc func newPrivate() { open(profile: .ephemeral(UUID())) }
  @objc func chooseFile() {
    let privately = active?.profile.isPrivate == true
    let panel = NSOpenPanel()
    panel.allowedContentTypes = [.html, .plainText, .pdf, .svg, .init("public.xhtml") ?? .xml]
    panel.begin { [weak self] result in
      if result == .OK, let url = panel.url { self?.openDocument(url, privately: privately) }
    }
  }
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
  @objc func options() { active?.showSettings() }
}
