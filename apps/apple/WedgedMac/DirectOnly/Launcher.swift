#if DIRECT_DIST
  import WebKit
  import CryptoKit

  // [STORE-GATE: MAC-SANDBOX]
  enum Launcher {
    static func resolve(_ route: URL) -> URL? {
      let id = route.lastPathComponent
      guard route.scheme == "wedged", route.host == "pwa", !id.isEmpty,
        let path = UserDefaults.standard.url(forKey: "launcher." + id),
        let bundle = Bundle(url: path), bundle.bundleIdentifier == "app.doubao.wedged.pwa." + id,
        let start = URL.web(bundle.object(forInfoDictionaryKey: "WedgedStart") as? String),
        identity(start) == id
      else { return nil }
      return start
    }

    // Stable device-local launcher identity until the Apple registration endpoint exists.
    static func identity(_ start: URL) -> String {
      SHA256.hash(data: Data(start.absoluteString.utf8)).prefix(16).map {
        String(format: "%02x", $0)
      }.joined()
    }

    static func install(name: String, start: URL, hostID: String, icon: URL?, output: URL? = nil)
      throws -> URL
    {
      let manager = FileManager.default
      let id = identity(start)
      let root =
        output
        ?? manager.homeDirectoryForCurrentUser.appending(
          path: "Applications", directoryHint: .isDirectory)
      try manager.createDirectory(at: root, withIntermediateDirectories: true)
      let clean = name.components(
        separatedBy: CharacterSet(charactersIn: "/:").union(.controlCharacters)
      )
      .joined(separator: " ").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !clean.isEmpty, !clean.hasPrefix("."), clean.utf8.count < 200,
        hostID.range(of: "^[A-Za-z0-9.-]+$", options: .regularExpression) != nil
      else {
        throw CocoaError(.fileWriteInvalidFileName)
      }
      let target = root.appending(component: clean + ".app")
      let temp = root.appending(component: "." + UUID().uuidString + ".app")
      let contents = temp.appending(path: "Contents")
      let executable = contents.appending(path: "MacOS/WedgedLauncher")
      try manager.createDirectory(
        at: executable.deletingLastPathComponent(), withIntermediateDirectories: true)
      defer { try? manager.removeItem(at: temp) }
      let script = """
        #!/bin/sh
        exec /usr/bin/open -b '\(hostID)' 'wedged://pwa/\(id)'

        """
      try script.write(to: executable, atomically: false, encoding: .utf8)
      try manager.setAttributes([.posixPermissions: 0o755], ofItemAtPath: executable.path)
      var info = [
        "CFBundleIdentifier": "app.doubao.wedged.pwa." + id, "CFBundleName": clean,
        "CFBundleExecutable": "WedgedLauncher", "CFBundlePackageType": "APPL",
        "CFBundleVersion": "1", "WedgedStart": start.absoluteString,
      ]
      if let icon {
        let resources = contents.appending(path: "Resources")
        try manager.createDirectory(at: resources, withIntermediateDirectories: true)
        try manager.copyItem(at: icon, to: resources.appending(path: "AppIcon.icns"))
        info["CFBundleIconFile"] = "AppIcon.icns"
      }
      try PropertyListEncoder().encode(info).write(to: contents.appending(path: "Info.plist"))
      let signing = Process()
      signing.executableURL = URL(filePath: "/usr/bin/codesign")
      signing.arguments = ["--force", "--deep", "-s", "-", temp.path]
      try signing.run()
      signing.waitUntilExit()
      guard signing.terminationStatus == 0 else { throw CocoaError(.executableLoad) }
      if manager.fileExists(atPath: target.path) {
        guard
          UserDefaults.standard.url(forKey: "launcher." + id)?.standardizedFileURL
            == target.standardizedFileURL,
          Bundle(url: target)?.bundleIdentifier == info["CFBundleIdentifier"],
          (try target.resourceValues(forKeys: [.isSymbolicLinkKey])).isSymbolicLink != true
        else { throw CocoaError(.fileWriteFileExists) }
        _ = try manager.replaceItemAt(target, withItemAt: temp)
      } else {
        try manager.moveItem(at: temp, to: target)
      }
      guard manager.isReadableFile(atPath: target.path),
        Bundle(url: target)?.bundleIdentifier == info["CFBundleIdentifier"]
      else { throw CocoaError(.fileReadCorruptFile) }
      UserDefaults.standard.set(target, forKey: "launcher." + id)
      return target
    }
  }

  extension Browser {
    @objc func detach() {
      if let web = pool.current?.web, !NativeInspector.show(web, detached: true) { inspect() }
    }
    @objc func install() {
      guard let window, let web = pool.current?.web, let start = URL.web(web.url?.absoluteString),
        let host = Bundle.main.bundleIdentifier, !profile.isPrivate, project == nil
      else { return }
      let alert = NSAlert()
      alert.messageText = "Install Web App in ~/Applications?"
      alert.informativeText = start.absoluteString
      let field = NSTextField(string: String((web.title ?? label).prefix(48)))
      field.frame = NSRect(x: 0, y: 0, width: 320, height: 26)
      alert.accessoryView = field
      alert.addButton(withTitle: "Install")
      alert.addButton(withTitle: "Cancel")
      alert.beginSheetModal(for: window) { [weak self] result in
        guard result == .alertFirstButtonReturn else { return }
        let name = field.stringValue
        let icon = Bundle.main.url(forResource: "AppIcon", withExtension: "icns")
        Task {
          do {
            let path = try await Task.detached {
              try Launcher.install(name: name, start: start, hostID: host, icon: icon)
            }.value
            NSWorkspace.shared.activateFileViewerSelecting([path])
          } catch { self?.report(error) }
        }
      }
    }
  }
#endif
