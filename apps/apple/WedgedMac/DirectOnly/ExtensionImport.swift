#if DIRECT_DIST
  import AppKit
  import UniformTypeIdentifiers
  import WedgedCoreBridge

  extension Browser {
    @objc func importExtension() {
      guard let window, let root = profile.database?.deletingLastPathComponent(), !standalone else { return }
      let panel = NSOpenPanel()
      panel.allowedContentTypes = [.zip, UTType(filenameExtension: "crx") ?? .data]
      panel.beginSheetModal(for: window) { [weak self] response in
        guard response == .OK, let source = panel.url, let self else { return }
        Task {
          let granted = source.startAccessingSecurityScopedResource()
          defer { if granted { source.stopAccessingSecurityScopedResource() } }
          do {
            _ = try await store.installExtensionPackageForTarget(
              sourcePath: source.path, extensionsRootDir: root.appending(path: "Extensions").path)
            refresh()
          } catch { report(error) }
        }
      }
    }
  }
#endif
