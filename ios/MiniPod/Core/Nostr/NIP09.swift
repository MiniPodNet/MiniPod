import Foundation

// MARK: - NIP-09 deletion requests
// Asks relays to delete events the signer published. Relays that honor NIP-09 drop the events;
// some ignore it, so the app also remembers deleted ids on this device (MPDeletedClips) and
// keeps them out of every list.

enum NIP09 {
    static func makeDeletion(of events: [(id: String, kind: Int)], reason: String = "",
                             signer: EventSigner) async throws -> NostrEvent {
        let kinds = Set(events.map(\.kind)).sorted().map { ["k", String($0)] }
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: 5,
            tags: events.map { ["e", $0.id] } + kinds,
            content: reason
        )
        return try await signer.sign(event: unsigned)
    }
}

/// Ids of clips deleted on this device, so they disappear right away and stay gone even on
/// relays that don't honor deletions.
enum MPDeletedClips {
    private static let store = MPIdStore(key: "mp2.deleted")
    static func contains(_ id: String) -> Bool { store.contains(id) }
    static func add(_ id: String) { store.add(id) }
    static func clear() { store.clear() }
}

/// Ids of clips reported on this device, hidden from every list.
enum MPReportedClips {
    private static let store = MPIdStore(key: "mp2.reported")
    static func contains(_ id: String) -> Bool { store.contains(id) }
    static func add(_ id: String) { store.add(id) }
    static func clear() { store.clear() }
}

/// A set of ids kept in UserDefaults and mirrored in memory, since lists check it for every row.
private final class MPIdStore {
    private let key: String
    private let lock = NSLock()
    private var cache: Set<String>?

    init(key: String) { self.key = key }

    func contains(_ id: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return loaded().contains(id)
    }

    func add(_ id: String) {
        lock.lock(); defer { lock.unlock() }
        var ids = loaded()
        ids.insert(id)
        cache = ids
        UserDefaults.standard.set(Array(ids), forKey: key)
    }

    func clear() {
        lock.lock(); defer { lock.unlock() }
        cache = []
        UserDefaults.standard.removeObject(forKey: key)
    }

    private func loaded() -> Set<String> {
        if let cache { return cache }
        let ids = Set(UserDefaults.standard.stringArray(forKey: key) ?? [])
        cache = ids
        return ids
    }
}
