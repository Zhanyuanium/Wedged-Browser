import SwiftUI
import WedgedCoreBridge

public struct DownloadsView: View {
    private let downloads: Downloads
    @Environment(\.dismiss) private var dismiss

    public init(_ downloads: Downloads) { self.downloads = downloads }

    public var body: some View {
        NavigationStack {
            List(downloads.entries) { entry in
                VStack(alignment: .leading, spacing: 6) {
                    Text(entry.name).lineLimit(2)
                    switch entry.status {
                    case .receiving(let progress):
                        ProgressView(progress)
                    case .saved(let url):
                        HStack {
                            Label("Completed", systemImage: "checkmark.circle")
                            Spacer()
                            #if os(macOS)
                                Button("Show in Finder") { NSWorkspace.shared.activateFileViewerSelecting([url]) }
                            #else
                                ShareLink(item: url)
                            #endif
                        }
                    case .failed(let reason):
                        Label(reason, systemImage: "exclamationmark.triangle").foregroundStyle(.red)
                    }
                }.padding(.vertical, 4)
            }
            .overlay {
                if downloads.entries.isEmpty { ContentUnavailableView("No Downloads", systemImage: "arrow.down.circle") }
            }
            .navigationTitle("Downloads")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
        }
    }
}
