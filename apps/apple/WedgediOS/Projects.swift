import UIKit
import UniformTypeIdentifiers
import WebKit
import WedgedLocalServer

enum PickerPurpose {
    case folder, rules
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
    private var path: String
    private var suffix = ""
    private var operation: Task<Void, Never>?

    init(_ grant: ProjectGrant, entry: String, id: UUID) {
        server = ProjectServer(projectID: id.uuidString, grant: grant)
        path = entry
        let record = Grant(name: grant.folder.lastPathComponent, id: id, bookmark: grant.bookmark, entry: entry)
        Self.saved = Self.saved.filter { $0.id != id } + [record]
    }

    func contains(_ url: URL) -> Bool {
        guard let root else { return false }
        return url.absoluteString.hasPrefix(root.absoluteString)
    }

    func suspend(_ current: URL?) {
        if let url = current, let root, contains(url) {
            path = String(url.path.dropFirst(root.path.count)).trimmingCharacters(
                in: CharacterSet(charactersIn: "/"))
            suffix = (url.query.map { "?" + $0 } ?? "") + (url.fragment.map { "#" + $0 } ?? "")
        }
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
                let entry = try await server.url(relativePath: path)
                guard !Task.isCancelled, let browser, !browser.isBackground,
                    let url = URL(string: entry.absoluteString + suffix)
                else { return }
                root = base
                browser.active?.web.load(URLRequest(url: url))
            } catch {
                if !Task.isCancelled { browser?.grantBanner() }
            }
        }
    }
}

extension BrowserController: UIDocumentPickerDelegate {
    func pick(_ purpose: PickerPurpose) {
        pickerPurpose = purpose
        let types: [UTType]
        switch purpose {
        case .folder: types = [.folder]
        case .rules: types = [.plainText, .init(filenameExtension: "adblock") ?? .text]
        #if DIRECT_DIST
            case .package: types = [.data]
        #endif
        }
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: types)
        picker.directoryURL = pendingFile?.deletingLastPathComponent()
        picker.delegate = self
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return }
        Task {
            do {
                switch pickerPurpose {
                case .folder:
                    let grant = try await Task.detached { try ProjectGrant(folder: url) }.value
                    openProject(grant, entry: pendingFile?.lastPathComponent ?? "index.html", id: UUID())
                    pendingFile = nil
                    banner.isHidden = true
                case .rules:
                    let data = try await Self.read(url)
                    guard let rules = String(data: data, encoding: .utf8) else {
                        throw CocoaError(.fileReadCorruptFile)
                    }
                    try await store.importCustomFilterList(name: url.lastPathComponent, rawRules: rules)
                    try await pool.blocker.sync(from: store)
                    active?.web.reload()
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
                Task {
                    do {
                        let grant = try await Task.detached { try ProjectGrant(bookmark: record.bookmark) }.value
                        self?.openProject(grant, entry: record.entry, id: record.id)
                    } catch { self?.grantBanner() }
                }
            }
        }
        sheet.item("Forget Folder Grants", style: .destructive) { LocalProject.saved = [] }
        present(sheet, animated: true)
    }

    func openProject(_ grant: ProjectGrant, entry: String, id: UUID) {
        let browser = BrowserController(profile: .persistent(id))
        browser.project = LocalProject(grant, entry: entry, id: id)
        browser.modalPresentationStyle = .fullScreen
        present(browser, animated: true)
    }
}
