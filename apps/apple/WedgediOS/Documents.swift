import UIKit
import UniformTypeIdentifiers
import WebKit
import WedgedCoreBridge

enum PickerPurpose {
    case file, rules
    #if DIRECT_DIST
        case package
    #endif
}

extension BrowserController: UIDocumentPickerDelegate {
    func openDocument(_ url: URL) {
        guard workspace == nil else { return }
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

    func pick(_ purpose: PickerPurpose) {
        pickerPurpose = purpose
        let types: [UTType]
        switch purpose {
        case .file: types = [.html, .plainText, .pdf, .svg, UTType("public.xhtml") ?? .xml]
        case .rules: types = [.plainText, .init(filenameExtension: "adblock") ?? .text]
        #if DIRECT_DIST
            case .package: types = [.data]
        #endif
        }
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: types)
        picker.delegate = self
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return }
        Task {
            do {
                switch pickerPurpose {
                case .file: openDocument(url)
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
}
