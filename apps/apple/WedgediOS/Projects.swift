import UIKit
import UniformTypeIdentifiers
import WebKit
import WedgedCoreBridge
import WedgedLocalServer

enum PickerPurpose {
    case file, folder, rules
    #if DIRECT_DIST
        case package
    #endif
}

@MainActor
final class LocalProject {
    struct Grant: Codable {
        let name: String
        let id: UUID
        let bookmark: Data
        let entry: String
        let projectID: String?
    }

    static var saved: [Grant] {
        get {
            guard let data = UserDefaults.standard.data(forKey: "folderGrants") else { return [] }
            return (try? PropertyListDecoder().decode([Grant].self, from: data)) ?? []
        }
        set { UserDefaults.standard.set(try? PropertyListEncoder().encode(newValue), forKey: "folderGrants") }
    }

    let server: ProjectServer
    private var root: URL?
    let entryURL: String
    private var operation: Task<Void, Never>?

    init(_ grant: ProjectGrant, entry: String, id: UUID, record: LocalProjectInfo) {
        server = ProjectServer(projectID: record.id, grant: grant)
        entryURL = record.entryUrl
        let saved = Grant(
            name: record.displayName, id: id, bookmark: grant.bookmark,
            entry: entry, projectID: record.id)
        Self.saved = Self.saved.filter { $0.id != id } + [saved]
    }

    private var prefix: String { "wedged-project://\(server.projectID)/" }

    func logicalURL(_ url: URL) -> String? {
        guard let root, contains(url) else { return nil }
        return ProjectOrigin(root: root, id: server.projectID).logicalURL(url)?.absoluteString
    }

    func load(_ address: String, in web: WKWebView) {
        guard let root, address.hasPrefix(prefix),
            let url = URL(string: root.absoluteString + address.dropFirst(prefix.count)),
            contains(url)
        else { return }
        web.load(URLRequest(url: url))
    }

    func contains(_ url: URL) -> Bool {
        guard let root else { return false }
        return url.absoluteString.hasPrefix(root.absoluteString)
    }

    func suspend() {
        root = nil
        operation?.cancel()
        operation = Task { [server] in await server.stop() }
    }

    func resume(in browser: BrowserController) {
        operation = Task { [weak self, weak browser, previous = operation] in
            await previous?.value
            guard let self, !Task.isCancelled else { return }
            do {
                let base = try await server.start()
                guard !Task.isCancelled, let browser, !browser.isBackground else { return }
                root = base
                for tab in browser.store.model?.tabs ?? [] {
                    if let page = browser.pool.live[browser.pool.key(tab.id)] {
                        load(tab.url, in: page.web)
                    }
                }
            } catch {
                if !Task.isCancelled { browser?.grantBanner() }
            }
        }
    }
}

extension BrowserController: UIDocumentPickerDelegate {
    func openDocument(_ url: URL) {
        guard workspace == nil, project == nil else { return }
        do {
            let document = try LocalDocument(url)
            Task {
                let existing = Set(store.model?.tabs.map(\.id) ?? [])
                await send(
                    .openTab(url: "about:blank", spaceId: store.model?.activeSpaceId,
                             parentTabId: nil, activate: true, pinned: false))
                guard let active, !existing.contains(active.key.tab),
                    active.key.tab == store.model?.activeTabId, store.model?.selected?.url == "about:blank"
                else { return }
                do {
                    active.document = document
                    try document.load(in: active.web)
                } catch {
                    active.document = nil
                    report(error)
                    command(.closeTab(active.key.tab))
                }
            }
        } catch { report(error) }
    }

    func pick(_ purpose: PickerPurpose, directory: URL? = nil) {
        pickerPurpose = purpose
        let types: [UTType]
        switch purpose {
        case .file: types = [.html, .plainText, .pdf, .svg, UTType("public.xhtml") ?? .xml]
        case .folder: types = [.folder]
        case .rules: types = [.plainText, .init(filenameExtension: "adblock") ?? .text]
        #if DIRECT_DIST
            case .package: types = [.data]
        #endif
        }
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: types)
        picker.directoryURL = directory
        picker.delegate = self
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return }
        Task {
            do {
                switch pickerPurpose {
                case .file: openDocument(url)
                case .folder:
                    let grant = try await Task.detached { try ProjectGrant(folder: url) }.value
                    let saved = LocalProject.saved
                    let id = await Task.detached {
                        saved.first { record in
                            let previous = try? ProjectGrant(bookmark: record.bookmark)
                            return previous?.folder.standardizedFileURL == grant.folder.standardizedFileURL
                        }?.id ?? UUID()
                    }.value
                    try await openProject(grant, entry: "index.html", id: id)
                    banner.isHidden = true
                case .rules:
                    let data = try await Self.read(url)
                    guard let rules = String(data: data, encoding: .utf8) else {
                        throw CocoaError(.fileReadCorruptFile)
                    }
                    try await store.importCustomFilterList(name: url.lastPathComponent, rawRules: rules)
                    try await pool.reloadRules()
                    for page in pool.live.values where page.lastURL != nil { page.web.reload() }
                #if DIRECT_DIST
                    case .package: try await importPackage(Self.read(url))
                #endif
                }
            } catch { report(error) }
        }
    }

    nonisolated static func read(_ url: URL) async throws -> Data {
        let scope = url.startAccessingSecurityScopedResource()
        defer { if scope { url.stopAccessingSecurityScopedResource() } }
        guard let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= 64 * 1024 * 1024 else {
            throw CocoaError(.fileReadTooLarge)
        }
        return try Data(contentsOf: url)
    }

    func grantBanner() {
        banner.setTitle("Authorize Local Project Folder", for: .normal)
        banner.isHidden = false
    }

    func projectsMenu() {
        let sheet = actions("Local Projects")
        for record in LocalProject.saved {
            sheet.item(record.name) { [weak self] in
                self?.reopen(record)
            }
        }
        sheet.item("Forget Folder Grants", style: .destructive) { LocalProject.saved = [] }
        present(sheet, animated: true)
    }

    func reopenProject(_ address: String) {
        guard let id = URL(string: address)?.host,
            let grant = LocalProject.saved.first(where: { $0.projectID == id })
        else {
            grantBanner()
            return
        }
        reopen(grant)
    }

    private func reopen(_ record: LocalProject.Grant) {
        Task {
            do {
                let grant = try await Task.detached { try ProjectGrant(bookmark: record.bookmark) }.value
                try await openProject(grant, entry: record.entry, id: record.id)
            } catch { grantBanner() }
        }
    }

    func openProject(_ grant: ProjectGrant, entry: String, id: UUID) async throws {
        let record = try await store.registerLocalProjectWithIdentity(
            folderIdentity: id.uuidString, displayName: grant.folder.lastPathComponent, entryRelativePath: entry)
        guard !isBackground else { return }
        let browser = BrowserController(profile: .persistent(id))
        browser.project = LocalProject(grant, entry: entry, id: id, record: record)
        browser.modalPresentationStyle = .fullScreen
        present(browser, animated: true)
    }
}
