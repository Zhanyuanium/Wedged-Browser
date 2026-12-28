import Foundation
import WedgedCoreBridge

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
