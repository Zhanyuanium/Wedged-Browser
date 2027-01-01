import Foundation
import Observation
import WebKit

/// Owned by the profile rather than the tab. WebKit holds its delegate weakly.
@MainActor @Observable
public final class Downloads: NSObject, WKDownloadDelegate {
    public struct Entry: Identifiable {
        public enum Status {
            case receiving(Progress)
            case saved(URL)
            case failed(String)
        }
        public let id: UUID
        public fileprivate(set) var name: String
        public fileprivate(set) var status: Status
    }

    private struct Transfer {
        let id: UUID
        let download: WKDownload
        var destination: URL?
    }

    // The primary store is reopened when iOS returns from the background.
    // Keep ongoing transfers alive and record only completed leaf names.
    static let primary = Downloads(history: .standard)
    private let history: UserDefaults?
    private static let historyKey = "Wedged.completedDownloads"
    public private(set) var entries: [Entry] = []

    init(history: UserDefaults? = nil) {
        self.history = history
        super.init()
        for name in history?.stringArray(forKey: Self.historyKey) ?? [] {
            guard !name.isEmpty, !name.hasPrefix("."), !name.contains("/") else { continue }
            let file = Self.directory.appending(component: name, directoryHint: .notDirectory)
            guard let values = try? file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
                  values.isRegularFile == true, values.isSymbolicLink != true else { continue }
            entries.append(Entry(id: UUID(), name: name, status: .saved(file)))
        }
    }

    @ObservationIgnored private var transfers: [ObjectIdentifier: Transfer] = [:]

    public static var directory: URL {
        #if os(macOS)
            .downloadsDirectory
        #else
            URL.documentsDirectory.appending(path: "Downloads", directoryHint: .isDirectory)
        #endif
    }

    public static func shouldDownload(_ response: URLResponse, canDisplay: Bool) -> Bool {
        guard response.url?.isFileURL != true else { return false }
        let disposition = (response as? HTTPURLResponse)?.value(forHTTPHeaderField: "Content-Disposition")
        let token = disposition?.components(separatedBy: ";").first?.trimmingCharacters(in: .whitespaces)
        return !canDisplay || token?.lowercased() == "attachment" || response.mimeType == "application/octet-stream"
    }

    public static func interrupted(_ error: Error) -> Bool {
        let ns = error as NSError
        // WebKit's policy handoff can precede didBecome. Transfer failures
        // are reported by WKDownloadDelegate, never by the provisional load.
        return (ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled)
            || (ns.domain == "WebKitErrorDomain" && ns.code == 102)
    }

    public func receive(_ download: WKDownload) {
        let id = UUID()
        transfers[ObjectIdentifier(download)] = Transfer(id: id, download: download)
        entries.insert(Entry(id: id, name: download.originalRequest?.url?.lastPathComponent ?? chromeText("more.downloads"),
                             status: .receiving(download.progress)), at: 0)
        download.delegate = self
    }

    public static func destination(for suggestion: String, in directory: URL, reserved: Set<URL>) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let leaf = (suggestion as NSString).lastPathComponent
            .components(separatedBy: .controlCharacters).joined().trimmingCharacters(in: .whitespaces)
        let name = leaf.isEmpty || leaf.hasPrefix(".") || leaf == "/" ? chromeText("more.downloads") : leaf
        let stem = (name as NSString).deletingPathExtension
        let ext = (name as NSString).pathExtension
        for i in 1...10000 {
            let suffix = i == 1 ? "" : " (\(i))"
            let file = directory.appending(component: stem + suffix + (ext.isEmpty ? "" : "." + ext),
                                           directoryHint: .notDirectory)
            if !reserved.contains(file) && !FileManager.default.fileExists(atPath: file.path) { return file }
        }
        throw CocoaError(.fileWriteFileExists)
    }

    public func download(_ download: WKDownload, decideDestinationUsing response: URLResponse,
                         suggestedFilename: String) async -> URL? {
        let key = ObjectIdentifier(download)
        guard let transfer = transfers[key], let index = entries.firstIndex(where: { $0.id == transfer.id })
        else { return nil }
        do {
            let file = try Self.destination(for: suggestedFilename, in: Self.directory,
                                            reserved: Set(transfers.values.compactMap(\.destination)))
            transfers[key]?.destination = file
            entries[index].name = file.lastPathComponent
            return file
        } catch {
            finish(download, error: error)
            return nil
        }
    }

    public func downloadDidFinish(_ download: WKDownload) { finish(download, error: nil) }

    public func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        finish(download, error: error)
    }

    private func finish(_ download: WKDownload, error: Error?) {
        guard let transfer = transfers.removeValue(forKey: ObjectIdentifier(download)),
              let index = entries.firstIndex(where: { $0.id == transfer.id }) else { return }
        if error == nil, let file = transfer.destination, FileManager.default.fileExists(atPath: file.path) {
            entries[index].status = .saved(file)
            if let history {
                let names = entries.compactMap { entry -> String? in
                    if case .saved = entry.status { return entry.name }
                    return nil
                }
                history.set(Array(names.prefix(200)), forKey: Self.historyKey)
            }
        } else {
            entries[index].status = .failed((error ?? CocoaError(.fileNoSuchFile)).localizedDescription)
        }
    }
}
