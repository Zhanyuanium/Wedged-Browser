#if DIRECT_DIST
    import Network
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

        // [STORE-GATE: IOS-WEBCLIP] User-initiated, time-limited Safari handoff.
        func addProfileAction(to sheet: UIAlertController, page: URL) {
            sheet.item("Experimental WebClip…") { [weak self] in
                let confirm = UIAlertController(
                    title: "Download a configuration profile?",
                    message:
                        "The profile contains this page’s address. Safari downloads it from this device. Review and install it yourself in Settings.",
                    preferredStyle: .alert)
                confirm.item("Download") { [weak self] in
                    do { try self?.delivery.start(page) } catch { self?.report(error) }
                }
                confirm.addAction(UIAlertAction(title: "Cancel", style: .cancel))
                self?.present(confirm, animated: true)
            }
        }
    }

    @MainActor
    final class ProfileDelivery {
        private var listener: NWListener?
        private var expiration: Task<Void, Never>?

        func stop() {
            expiration?.cancel()
            listener?.cancel()
            listener = nil
        }

        func start(_ page: URL) throws {
            stop()
            let id = UUID().uuidString
            let host = page.host ?? "Wedged"
            var route = URLComponents(string: "wedged://open")
            route?.queryItems = [URLQueryItem(name: "url", value: page.absoluteString)]
            guard let target = route?.string else { throw URLError(.badURL) }
            let clip: [String: Any] = [
                "PayloadType": "com.apple.webClip.managed", "PayloadVersion": 1,
                "PayloadIdentifier": "app.doubao.wedged.clip.\(id)", "PayloadUUID": UUID().uuidString,
                "Label": host, "URL": target, "IsRemovable": true, "FullScreen": true,
            ]
            let payload: [String: Any] = [
                "PayloadType": "Configuration", "PayloadVersion": 1, "PayloadUUID": id,
                "PayloadIdentifier": "app.doubao.wedged.profile.\(id)", "PayloadDisplayName": host,
                "PayloadContent": [clip],
            ]
            let bytes = try PropertyListSerialization.data(fromPropertyList: payload, format: .xml, options: 0)
            let path = "/\(UUID().uuidString)/Wedged.mobileconfig"
            let parameters = NWParameters.tcp
            parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
            parameters.requiredInterfaceType = .loopback
            let server = try NWListener(using: parameters)
            listener = server
            server.stateUpdateHandler = { [weak server] state in
                guard case .ready = state, let port = server?.port,
                    let url = URL(string: "http://127.0.0.1:\(port.rawValue)\(path)")
                else { return }
                Task { @MainActor in UIApplication.shared.open(url) }
            }
            server.newConnectionHandler = { [weak server] connection in
                connection.start(queue: .global())
                DispatchQueue.global().asyncAfter(deadline: .now() + 5) { connection.cancel() }
                connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) {
                    [weak server] data, _, _, _ in
                    guard let port = server?.port, let data, let request = String(data: data, encoding: .utf8),
                        request.hasPrefix("GET \(path) HTTP/1.1\r\n"),
                        request.lowercased().contains("\r\nhost: 127.0.0.1:\(port.rawValue)\r\n")
                    else {
                        connection.cancel()
                        return
                    }
                    let headers =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/x-apple-aspen-config\r\nContent-Length: \(bytes.count)\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                    connection.send(
                        content: Data(headers.utf8) + bytes,
                        completion: .contentProcessed { _ in connection.cancel() })
                }
            }
            server.start(queue: .global())
            expiration = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(60)) } catch { return }
                self?.stop()
            }
        }
    }
#endif
