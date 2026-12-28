import Foundation
import WedgedCoreBridge

extension SpaceSnapshot {
    var tabs: [TabNodeSnapshot] { pinnedTabs + treeTabs }
}

extension BrowserViewModel {
    var selectedSpace: SpaceSnapshot? { spaces.first { $0.id == activeSpaceId } }
    var tabs: [TabNodeSnapshot] { spaces.flatMap(\.tabs) }
}

extension Profile {
    var database: URL? {
        let primary: URL
        if let path = ProcessInfo.processInfo.environment["WEDGED_DB_PATH"], !path.isEmpty {
            if path == ":memory:" { return nil }
            primary = URL(filePath: path)
        } else {
            primary = URL.applicationSupportDirectory.appending(path: "Wedged/profile.sqlite")
        }
        switch self {
        case .standard: return primary
        case .persistent(let id):
            return primary.deletingLastPathComponent().appending(path: "Projects/\(id)/profile.sqlite")
        case .ephemeral, .workspace: return nil
        }
    }
}

/// Scenes share the worker for a profile. Only the last background scene closes it.
/// A closed BrowserStore rejects every subsequent command, including refresh.
@MainActor
final class ProfileSession {
    private static var sessions: [Profile: ProfileSession] = [:]
    private var owners: Set<ObjectIdentifier> = []
    let store: BrowserStore

    private init(_ profile: Profile) {
        store = BrowserStore(configuration: .init(dbPath: profile.database?.path ?? ":memory:"))
    }

    static func acquire(_ profile: Profile, owner: SurfacePool) -> ProfileSession {
        let session = sessions[profile] ?? ProfileSession(profile)
        sessions[profile] = session
        session.owners.insert(ObjectIdentifier(owner))
        return session
    }

    func release(_ owner: SurfacePool, timeoutMs: UInt64 = 500) async -> Bool {
        guard owners.remove(ObjectIdentifier(owner)) != nil, owners.isEmpty else { return true }
        Self.sessions[owner.profile] = nil
        return await store.closeWithTimeoutMs(timeoutMs)
    }
}
