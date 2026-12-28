import Foundation

/// Retain for the lifetime of the project. Persist updated bookmark data after
/// resolution. On denial, request another folder grant from the host.
public final class ProjectGrant: Sendable {
    public let folder: URL
    public let bookmark: Data

    #if os(macOS)
        private static let creation: URL.BookmarkCreationOptions = [
            .withSecurityScope, .securityScopeAllowOnlyReadAccess,
        ]
        private static let resolution: URL.BookmarkResolutionOptions = [.withSecurityScope, .withoutUI]
    #else
        private static let creation: URL.BookmarkCreationOptions = [.minimalBookmark]
        private static let resolution: URL.BookmarkResolutionOptions = [.withoutUI]
    #endif

    public convenience init(folder: URL) throws {
        try self.init(folder: folder, saved: nil)
    }

    public convenience init(bookmark: Data) throws {
        var stale = false
        let url = try URL(
            resolvingBookmarkData: bookmark, options: Self.resolution,
            relativeTo: nil, bookmarkDataIsStale: &stale)
        try self.init(folder: url, saved: stale ? nil : bookmark)
    }

    private init(folder: URL, saved: Data?) throws {
        guard folder.startAccessingSecurityScopedResource() else { throw CocoaError(.fileReadNoPermission) }
        do {
            guard try folder.resourceValues(forKeys: [.isDirectoryKey]).isDirectory == true else {
                throw CocoaError(.fileReadNoSuchFile)
            }
            self.folder = folder
            bookmark =
                try saved
                ?? folder.bookmarkData(
                    options: Self.creation,
                    includingResourceValuesForKeys: nil, relativeTo: nil)
        } catch {
            folder.stopAccessingSecurityScopedResource()
            throw error
        }
    }

    deinit { folder.stopAccessingSecurityScopedResource() }
}
