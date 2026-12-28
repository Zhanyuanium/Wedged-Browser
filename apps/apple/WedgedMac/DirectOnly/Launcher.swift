#if DIRECT_DIST
  import WebKit
  import WedgedCoreBridge

  // [STORE-GATE: MAC-SANDBOX]
  enum Launcher {
    static func resolve(_ route: URL) -> URL? {
      let id = route.lastPathComponent
      guard route.scheme == "wedged", route.host == "pwa", !id.isEmpty,
        let path = UserDefaults.standard.url(forKey: "launcher." + id),
        let bundle = Bundle(url: path), bundle.bundleIdentifier == "app.doubao.wedged.pwa." + id,
        let start = URL.web(bundle.object(forInfoDictionaryKey: "WedgedStart") as? String),
        UUID(uuidString: id) != nil
      else { return nil }
      return start
    }

    static func install(app: PwaAppInfo, hostID: String, output: URL? = nil) throws -> URL {
      let manager = FileManager.default
      let id = app.id
      guard UUID(uuidString: id) != nil, let start = URL.web(app.startUrl)
      else { throw CocoaError(.fileReadCorruptFile) }
      let root =
        output
        ?? manager.homeDirectoryForCurrentUser.appending(
          path: "Applications", directoryHint: .isDirectory)
      try manager.createDirectory(at: root, withIntermediateDirectories: true)
      let clean = app.name.components(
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
      let icon = URL(filePath: app.iconPath)
      let resources = contents.appending(path: "Resources")
      try manager.createDirectory(at: resources, withIntermediateDirectories: true)
      try manager.copyItem(at: icon, to: resources.appending(path: "AppIcon.icns"))
      info["CFBundleIconFile"] = "AppIcon.icns"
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
      guard let window, let host = Bundle.main.bundleIdentifier else { return }
      Task {
        do {
          var candidate = try await manifest()
          let alert = NSAlert()
          alert.messageText = "Install Web App in ~/Applications?"
          alert.informativeText = candidate.startUrl
          let field = NSTextField(string: String(candidate.name.prefix(48)))
          field.frame = NSRect(x: 0, y: 0, width: 320, height: 26)
          alert.accessoryView = field
          alert.addButton(withTitle: "Install")
          alert.addButton(withTitle: "Cancel")
          guard await alert.beginSheetModal(for: window) == .alertFirstButtonReturn, !closed else { return }
          candidate.name = field.stringValue
          let app = try await register(candidate)
          let path = try await Task.detached {
            try Launcher.install(app: app, hostID: host)
          }.value
          try await store.send(.updatePwaShortcutPath(id: app.id, path: path.path))
          refresh()
          NSWorkspace.shared.activateFileViewerSelecting([path])
        } catch { report(error) }
      }
    }
  }
#endif
