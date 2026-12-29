import WebKit
import WedgedCoreBridge
import WedgedLocalServer

struct LocalProject: Sendable {
  let server: ProjectServer
  let title: String
  func stop() {
    Task.detached { await server.stop() }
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
      server: ProjectServer(projectID: id, grant: grant), title: folder.lastPathComponent)
  }

  static func reopen(identity: String? = nil) throws -> LocalProject {
    let defaults = UserDefaults.standard
    guard let id = identity ?? defaults.string(forKey: "lastProject"),
      let data = defaults.data(forKey: "bookmark." + id)
    else { throw CocoaError(.fileReadNoPermission) }
    let grant = try ProjectGrant(bookmark: data)
    defaults.set(grant.bookmark, forKey: "bookmark." + id)
    return .init(
      server: ProjectServer(projectID: id, grant: grant), title: grant.folder.lastPathComponent)
  }

  func start(_ entry: String) async throws -> URL {
    _ = try await server.start()
    return try await server.url(relativePath: entry)
  }
}

extension Browser {
  func loadPendingDocument() {
    guard let pendingDocument, c.model != nil, let surface = pool.current else { return }
    self.pendingDocument = nil
    if pendingDocument.isFileURL {
      do {
        let document = try LocalDocument(pendingDocument)
        surface.document = document
        try document.load(in: surface.web)
      } catch {
        surface.document = nil
        report(error)
      }
      return
    }
    if let project, let token = pendingDocument.pathComponents.dropFirst().first,
      let root = URL(string: "/\(token)/", relativeTo: pendingDocument)?.absoluteURL
    {
      surface.projectOrigin = ProjectOrigin(root: root, id: project.server.projectID)
    }
    surface.web.load(URLRequest(url: pendingDocument))
  }

  func authorize() {
    guard let window else { return }
    let panel = NSOpenPanel()
    panel.title = "Authorize Local Project Folder"
    panel.prompt = "Authorize"
    panel.canChooseDirectories = true
    panel.canChooseFiles = false
    panel.beginSheetModal(for: window) { [weak self] response in
      guard let self, response == .OK, let folder = panel.url else { return }
      let remember = !profile.isPrivate
      loadProject(entry: "index.html") { try LocalProject.authorized(folder, remember: remember) }
    }
  }
  @objc func reopenProject() {
    loadProject(entry: "index.html") { try LocalProject.reopen() }
  }
  func openRegisteredProject(_ entryURL: String) {
    guard !profile.isPrivate, let url = URL(string: entryURL), url.scheme == "wedged-project",
      let id = url.host,
      let identity = UserDefaults.standard.string(forKey: "project.identity." + id)
    else {
      authorize()
      return
    }
    let entry = String(url.path(percentEncoded: false).dropFirst())
    loadProject(entry: entry) { try LocalProject.reopen(identity: identity) }
  }

  private func loadProject(
    entry: String, factory: @Sendable @escaping () throws -> LocalProject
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
        let id = UUID(uuidString: local.server.projectID) ?? UUID()
        let target = (NSApp.delegate as? WedgedMacApp)?.open(
          profile: profile.isPrivate ? .ephemeral(UUID()) : .persistent(id))
        target?.project = local
        target?.pendingDocument = url
        target?.loadPendingDocument()
      } catch {
        report(error)
        if error is CocoaError { authorize() }
      }
    }
  }
}
