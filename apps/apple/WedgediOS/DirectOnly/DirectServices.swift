#if DIRECT_DIST
    import UIKit
    import WebKit
    import WedgedCoreBridge

    // [STORE-GATE: IOS-EXT] Only a Rust-validated Apple package may reach WebKit.
    extension BrowserController {
        var extensionDirectory: URL? {
            guard project == nil else { return nil }
            return pool.profile.database?.deletingLastPathComponent().appending(path: "Extensions")
        }

        func addInstallActions(to sheet: UIAlertController) {
            sheet.item("Import CRX or ZIP") { [weak self] in
                guard let self, !self.isPrivate else { return }
                self.pick(.package)
            }
            sheet.item("Install from HTTPS or Chrome Web Store") { [weak self] in
                guard let self, !self.isPrivate else { return }
                prompt("Install Extension", hint: "HTTPS URL or Chrome Web Store ID") { [weak self] value in
                    Task { await self?.download(value) }
                }
            }
        }

        private func download(_ value: String) async {
            do {
                let source = URL(string: value)
                let store = source?.host == "chromewebstore.google.com"
                let id = store ? (source?.lastPathComponent ?? "") : value
                let url: URL
                if id.wholeMatch(of: /[a-p]{32}/) != nil {
                    url = URL(
                        string:
                            "https://clients2.google.com/service/update2/crx?response=redirect&prodversion=140.0.0.0&acceptformat=crx3&x=id%3D\(id)%26uc"
                    )!
                } else if !store, let source, source.isWebPage, source.scheme == "https" {
                    url = source
                } else {
                    throw URLError(.badURL)
                }
                let (file, response) = try await URLSession(configuration: .ephemeral).download(from: url)
                guard (response as? HTTPURLResponse)?.statusCode == 200, response.url?.scheme == "https" else {
                    throw URLError(.badServerResponse)
                }
                try await importPackage(Self.read(file))
            } catch { report(error) }
        }

        func importPackage(_ data: Data) async throws {
            guard let root = extensionDirectory else {
                throw CocoaError(.fileWriteNoPermission)
            }
            let source = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: source) }
            try await Task.detached { try data.write(to: source, options: .withoutOverwriting) }.value
            let record = try await store.installExtensionPackageForTarget(
                sourcePath: source.path, extensionsRootDir: root.path)
            guard record.targetProfile == "AppleWKExt" else { throw CocoaError(.fileReadCorruptFile) }
            await send(.refresh)
        }
    }
#endif
