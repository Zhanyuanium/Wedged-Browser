#if DIRECT_DIST
  import WebKit
  import WedgedCoreBridge

  // [STORE-GATE: MAC-SANDBOX]
  enum Launcher {
    private static let prefix = "app.doubao.wedged.pwa."

    static var standaloneStart: URL? {
      guard let identifier = Bundle.main.bundleIdentifier, identifier.hasPrefix(prefix),
        UUID(uuidString: String(identifier.dropFirst(prefix.count))) != nil
      else { return nil }
      return URL.web(Bundle.main.object(forInfoDictionaryKey: "WedgedStart") as? String)
    }

    // Open ordinary windows in the browser that owns the profile, even if
    // the PWA is the only running process. Never open its SQLite file here.
    @MainActor static func openBrowser(_ url: URL? = nil) {
      guard let host = Bundle.main.object(forInfoDictionaryKey: "WedgedHost") as? String,
        let hostID = Bundle.main.object(forInfoDictionaryKey: "WedgedHostID") as? String
      else { return }
      let saved = URL(filePath: host)
      let target = Bundle(url: saved)?.bundleIdentifier == hostID
        ? saved : NSWorkspace.shared.urlForApplication(withBundleIdentifier: hostID)
      guard let target else { NSApp.presentError(CocoaError(.fileNoSuchFile)); return }
      var route = URLComponents()
      route.scheme = "wedged"
      route.host = "new-window"
      if let url, url.isWebPage { route.queryItems = [URLQueryItem(name: "url", value: url.absoluteString)] }
      guard let command = route.url else { return }
      let request = url.flatMap { $0.isFileURL ? $0 : nil } ?? command
      Task {
        do {
          _ = try await NSWorkspace.shared.open([request], withApplicationAt: target, configuration: .init())
        } catch { NSApp.presentError(error) }
      }
    }

    // Installed PWAs embed the host executable, so upgrading the browser alone
    // otherwise leaves existing standalone windows on the previous input code.
    private static let hostVersion = Bundle.main.executableURL.flatMap {
      try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
    }.map { String($0.timeIntervalSince1970) } ?? ""

    // Upgrade only registered, matching legacy shortcuts. Preserve the
    // user's chosen name, original icon, start URL and Dock location.
    static func upgradeLegacyShortcuts() {
      let defaults = UserDefaults.standard
      let root = FileManager.default.homeDirectoryForCurrentUser.appending(path: "Applications")
      for key in defaults.dictionaryRepresentation().keys where key.hasPrefix("launcher.") {
        let id = String(key.dropFirst("launcher.".count))
        guard UUID(uuidString: id) != nil, let path = defaults.url(forKey: key),
          path.deletingLastPathComponent().standardizedFileURL == root.standardizedFileURL,
          let bundle = Bundle(url: path), bundle.bundleIdentifier == prefix + id,
          let executable = bundle.object(forInfoDictionaryKey: "CFBundleExecutable") as? String,
          let start = URL.web(bundle.object(forInfoDictionaryKey: "WedgedStart") as? String),
          let host = Bundle.main.bundleIdentifier,
          executable == "WedgedLauncher" || (executable == "WedgedWebApp"
            && (bundle.object(forInfoDictionaryKey: "WedgedHost") as? String == Bundle.main.bundleURL.path
              || bundle.object(forInfoDictionaryKey: "WedgedHostID") as? String == host)
            && bundle.object(forInfoDictionaryKey: "WedgedHostVersion") as? String != hostVersion)
        else { continue }
        do {
          _ = try install(id: id, name: path.deletingPathExtension().lastPathComponent, start: start,
                          icon: path.appending(path: "Contents/Resources/AppIcon.icns"), hostID: host, output: root)
        } catch { NSLog("Failed to upgrade web app %@: %@", id, error.localizedDescription) }
      }
    }

    static func resolve(_ route: URL) -> (start: URL, name: String)? {
      let id = route.lastPathComponent
      guard route.scheme == "wedged", route.host == "pwa", !id.isEmpty,
        let path = UserDefaults.standard.url(forKey: "launcher." + id),
        let bundle = Bundle(url: path), bundle.bundleIdentifier == "app.doubao.wedged.pwa." + id,
        let start = URL.web(bundle.object(forInfoDictionaryKey: "WedgedStart") as? String),
        UUID(uuidString: id) != nil
      else { return nil }
      return (start, path.deletingPathExtension().lastPathComponent)
    }

    static func install(app: PwaAppInfo, hostID: String, output: URL? = nil) throws -> URL {
      guard UUID(uuidString: app.id) != nil, let start = URL.web(app.startUrl)
      else { throw CocoaError(.fileReadCorruptFile) }
      return try install(id: app.id, name: app.name, start: start, icon: URL(filePath: app.iconPath),
                         hostID: hostID, output: output)
    }

    private static func install(id: String, name: String, start: URL, icon: URL, hostID: String, output: URL?) throws -> URL {
      let manager = FileManager.default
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
      let executable = contents.appending(path: "MacOS/WedgedWebApp")
      try manager.createDirectory(
        at: executable.deletingLastPathComponent(), withIntermediateDirectories: true)
      defer { try? manager.removeItem(at: temp) }
      // Copy only the native host and its resource bundles. The browser owns
      // document handling, the URL scheme and the share extension.
      guard let host = Bundle.main.executableURL, let hostResources = Bundle.main.resourceURL
      else { throw CocoaError(.executableNotLoadable) }
      try manager.copyItem(at: host, to: executable)
      #if DEBUG
        let library = host.appendingPathExtension("debug.dylib")
        if manager.fileExists(atPath: library.path) {
          try manager.copyItem(at: library, to: executable.deletingLastPathComponent().appending(component: library.lastPathComponent))
        }
      #endif
      let info = [
        "CFBundleIdentifier": prefix + id, "CFBundleName": clean, "CFBundleDisplayName": clean,
        "CFBundleExecutable": executable.lastPathComponent, "CFBundlePackageType": "APPL",
        "CFBundleIconFile": "AppIcon.icns", "CFBundleShortVersionString": "1.0",
        "WedgedHostVersion": hostVersion, "WedgedHost": Bundle.main.bundleURL.path, "WedgedHostID": hostID,
        "CFBundleVersion": "1", "WedgedStart": start.absoluteString,
      ]
      let resources = contents.appending(path: "Resources")
      try manager.createDirectory(at: resources, withIntermediateDirectories: true)
      for resource in try manager.contentsOfDirectory(at: hostResources, includingPropertiesForKeys: nil)
      where resource.pathExtension == "bundle" {
        try manager.copyItem(at: resource, to: resources.appending(component: resource.lastPathComponent))
      }
      try manager.copyItem(at: icon, to: resources.appending(path: "AppIcon.icns"))
      try PropertyListEncoder().encode(info).write(to: contents.appending(path: "Info.plist"))
      let signing = Process()
      signing.executableURL = URL(filePath: "/usr/bin/codesign")
      signing.arguments = ["--force", "--deep", "-s", "-", "--identifier", prefix + id, temp.path]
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
          alert.messageText = chromeText("pwa.installConfirm", ["name": candidate.name])
          alert.informativeText = candidate.startUrl + "\n~/Applications"
          let field = NSTextField(string: String(candidate.name.prefix(48)))
          field.frame = NSRect(x: 0, y: 0, width: 320, height: 26)
          alert.accessoryView = field
          alert.addButton(withTitle: chromeText("common.install"))
          alert.addButton(withTitle: chromeText("common.cancel"))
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
