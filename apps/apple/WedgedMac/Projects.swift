import WebKit
import WedgedCoreBridge
import WedgedLocalServer

struct LocalProject: Sendable {
  let server: ProjectServer
  let title: String
  let scratch: URL?
  func stop() {
    Task.detached {
      await server.stop()
      if let scratch { try? FileManager.default.removeItem(at: scratch) }
    }
  }

  static func single(_ file: URL) throws -> LocalProject {
    let scratch = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    let access = file.startAccessingSecurityScopedResource()
    defer { if access { file.stopAccessingSecurityScopedResource() } }
    let manager = FileManager.default
    try manager.createDirectory(at: scratch, withIntermediateDirectories: false)
    do {
      try manager.copyItem(at: file, to: scratch.appending(path: file.lastPathComponent))
      return .init(
        server: ProjectServer(projectID: scratch.lastPathComponent, folder: scratch),
        title: file.lastPathComponent, scratch: scratch)
    } catch {
      try? manager.removeItem(at: scratch)
      throw error
    }
  }

  static func authorized(_ folder: URL, remember: Bool) throws -> LocalProject {
    let grant = try ProjectGrant(folder: folder)
    let defaults = UserDefaults.standard
    let key = "project.grant." + folder.standardizedFileURL.path
    let id = (remember ? defaults.string(forKey: key) : nil) ?? UUID().uuidString
    if remember {
      defaults.set(id, forKey: key)
      defaults.set(grant.bookmark, forKey: "bookmark." + id)
      defaults.set(id, forKey: "lastProject")
    }
    return .init(
      server: ProjectServer(projectID: id, grant: grant), title: folder.lastPathComponent,
      scratch: nil)
  }

  static func reopen(identity: String? = nil) throws -> LocalProject {
    let defaults = UserDefaults.standard
    guard let id = identity ?? defaults.string(forKey: "lastProject"),
      let data = defaults.data(forKey: "bookmark." + id)
    else { throw CocoaError(.fileReadNoPermission) }
    let grant = try ProjectGrant(bookmark: data)
    defaults.set(grant.bookmark, forKey: "bookmark." + id)
    return .init(
      server: ProjectServer(projectID: id, grant: grant), title: grant.folder.lastPathComponent,
      scratch: nil)
  }

  func start(_ entry: String) async throws -> URL {
    _ = try await server.start()
    return try await server.url(relativePath: entry)
  }
}

@MainActor
private final class MissingResource: NSObject, WKScriptMessageHandler {
  weak var browser: Browser?
  let file: URL
  let page: URL

  init(browser: Browser, file: URL, page: URL) {
    self.browser = browser
    self.file = file
    self.page = page
  }

  func watch(_ controller: WKUserContentController) {
    let world = WKContentWorld.world(name: "WedgedProject")
    controller.add(self, contentWorld: world, name: "missingResource")
    let script = """
      (() => {
        let sent = false;
        function report(address) {
          if (sent || !address || new URL(address, location.href).origin !== location.origin) return;
          sent = true;
          window.webkit.messageHandlers.missingResource.postMessage(true);
        }
        addEventListener('error', event => report(event.target.src || event.target.href), true);
        new PerformanceObserver(list => {
          for (const entry of list.getEntries()) {
            if (entry.responseStatus === 403 || entry.responseStatus === 404) report(entry.name);
          }
        }).observe({type: 'resource', buffered: true});
      })()
      """
    controller.addUserScript(
      .init(source: script, injectionTime: .atDocumentStart, forMainFrameOnly: true, in: world))
  }

  func userContentController(
    _ userContentController: WKUserContentController, didReceive message: WKScriptMessage
  ) {
    guard message.frameInfo.isMainFrame, message.webView?.url == page,
      let browser, browser.project?.scratch != nil, !browser.closed
    else { return }
    browser.c.grant = file
    browser.c.banner = "This page needs files from its parent folder."
  }
}

extension Browser {
  // Keep loopback ports and capability tokens out of the shared projection.
  func loadPendingProject() {
    guard let pendingProject, c.model != nil, let web = pool.current?.web else { return }
    self.pendingProject = nil
    if let project, let token = pendingProject.url.pathComponents.dropFirst().first,
      let root = URL(string: "/\(token)/", relativeTo: pendingProject.url)?.absoluteURL
    {
      pool.current?.projectOrigin = ProjectOrigin(root: root, id: project.server.projectID)
    }
    if let file = pendingProject.file {
      MissingResource(browser: self, file: file, page: pendingProject.url).watch(
        web.configuration.userContentController)
    }
    web.load(URLRequest(url: pendingProject.url))
  }

  func externalHTML(_ url: URL) {
    Task {
      do {
        let project = try await Task.detached { try LocalProject.single(url) }.value
        let local = try await project.start(url.lastPathComponent)
        guard !closed else {
          project.stop()
          return
        }
        self.project = project
        pendingProject = (local, url)
        loadPendingProject()
      } catch { report(error) }
    }
  }

  func authorize(parentOf file: URL?) {
    guard let window else { return }
    let panel = NSOpenPanel()
    panel.title = "Authorize Local Project Folder"
    panel.prompt = "Authorize"
    panel.canChooseDirectories = true
    panel.canChooseFiles = false
    panel.directoryURL = file?.deletingLastPathComponent()
    panel.beginSheetModal(for: window) { [weak self] response in
      guard let self, response == .OK, let folder = panel.url else { return }
      if let file,
        file.deletingLastPathComponent().standardizedFileURL != folder.standardizedFileURL
      {
        c.banner = "Choose the parent folder of \(file.lastPathComponent)."
        return
      }
      let remember = !profile.isPrivate || file != nil
      loadProject(entry: file?.lastPathComponent ?? "index.html", replace: file != nil) {
        try LocalProject.authorized(folder, remember: remember)
      }
    }
  }
  @objc func reopenProject() {
    loadProject(entry: "index.html", replace: false) { try LocalProject.reopen() }
  }
  func openRegisteredProject(_ entryURL: String) {
    guard !profile.isPrivate, let url = URL(string: entryURL), url.scheme == "wedged-project",
      let id = url.host,
      let identity = UserDefaults.standard.string(forKey: "project.identity." + id)
    else {
      authorize(parentOf: nil)
      return
    }
    let entry = String(url.path(percentEncoded: false).dropFirst())
    loadProject(entry: entry, replace: false) { try LocalProject.reopen(identity: identity) }
  }

  private func loadProject(
    entry: String, replace: Bool, factory: @Sendable @escaping () throws -> LocalProject
  ) {
    Task {
      do {
        let local = try await Task.detached(operation: factory).value
        let record = try await store.registerLocalProjectWithIdentity(
          folderIdentity: local.server.projectID, displayName: local.title, entryRelativePath: entry
        )
        if !profile.isPrivate {
          UserDefaults.standard.set(local.server.projectID, forKey: "project.identity." + record.id)
        }
        refresh()
        let url = try await local.start(entry)
        guard !closed else {
          local.stop()
          return
        }
        let target: Browser?
        if replace {
          target = self
          project?.stop()
          c.grant = nil
          c.banner = nil
          pool.current?.web.configuration.userContentController.removeScriptMessageHandler(
            forName: "missingResource", contentWorld: .world(name: "WedgedProject"))
        } else {
          let id = UUID(uuidString: local.server.projectID) ?? UUID()
          target = (NSApp.delegate as? WedgedMacApp)?.open(
            profile: profile.isPrivate ? .ephemeral(UUID()) : .persistent(id))
        }
        target?.project = local
        target?.pendingProject = (url, nil)
        target?.loadPendingProject()
      } catch {
        report(error)
        if error is CocoaError && !replace { authorize(parentOf: nil) }
      }
    }
  }
}
