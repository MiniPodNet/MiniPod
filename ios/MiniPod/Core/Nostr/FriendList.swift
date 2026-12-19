import Foundation

// MARK: - Friends
// The people who can hear the clips you send to Friends. Only you know who is on it: the list is
// a NIP-51 follow set (kind 30000, d = "minipod-friends") whose names are encrypted to your own
// key, so it follows you to a new phone and nobody else can read it. Nobody is told when they're
// added or removed.

@MainActor
final class FriendList: ObservableObject {
    static let listId = "minipod-friends"
    /// Every friend gets their own encrypted copy, so a very long list would be slow to send.
    nonisolated static let limit = 30

    enum ListError: LocalizedError {
        case notSaved, full
        var errorDescription: String? {
            switch self {
            case .notSaved: return "Couldn't save your friends. Check your connection and try again."
            case .full: return "You can have up to \(FriendList.limit) friends."
            }
        }
    }

    @Published private(set) var friends: [String] = []
    @Published private(set) var isSaving = false

    // Set once, in the init (which the app calls before the main actor runs), and never changed.
    nonisolated(unsafe) private let relayPool: RelayPool
    nonisolated(unsafe) private let keyManager: KeyManager
    private var owner = ""
    /// The list was read from relays, so saving can't replace a longer one with a stale copy.
    private var isLoaded = false
    private var savedAt = 0

    nonisolated init(relayPool: RelayPool, keyManager: KeyManager) {
        self.relayPool = relayPool
        self.keyManager = keyManager
    }

    private func cacheKey(_ account: String) -> String { "friends_" + account }

    private func isCurrent(_ account: String) -> Bool {
        !account.isEmpty && account == owner && keyManager.isLoggedIn && keyManager.publicKeyHex == account
    }

    /// The account in use changed: its own list, from this phone first and then from relays.
    func accountChanged() async {
        let account = keyManager.isLoggedIn ? keyManager.publicKeyHex : ""
        if account != owner {
            owner = account
            isLoaded = false
            savedAt = 0
            friends = account.isEmpty ? [] : UserDefaults.standard.stringArray(forKey: cacheKey(account)) ?? []
        }
        if !account.isEmpty, !isLoaded { _ = await load() }
    }

    /// Reads the newest list. True when it's sure to be the newest: enough relays answered, or they
    /// still have the one this phone already knew.
    @discardableResult
    private func load() async -> Bool {
        let account = owner
        guard isCurrent(account), let signer = try? keyManager.makePrivateSigner(), signer.publicKey == account else { return false }
        let filter = NostrFilter(authors: [account], kinds: [NostrKind.followSet], limit: 1, d: [Self.listId])
        let answer = await relayPool.queryWithStatus(filters: [filter], timeout: 6)
        guard isCurrent(account) else { return false }
        guard let newest = answer.events.filter({ $0.pubkey == account && $0.kind == NostrKind.followSet })
            .max(by: { $0.created_at < $1.created_at }) else {
            if answer.isComplete { isLoaded = true }
            return answer.isComplete
        }
        let sure = answer.isComplete || (isLoaded && newest.created_at >= savedAt)
        guard newest.created_at > savedAt else { if sure { isLoaded = true }; return sure }
        var people: [String] = []
        if !newest.content.isEmpty {
            guard let plain = try? await signer.nip44Decrypt(newest.content, from: account),
                  let tags = try? JSONDecoder().decode([[String]].self, from: Data(plain.utf8)) else { return false }
            var seen = Set<String>([account])
            people = tags.compactMap { $0.count > 1 && $0[0] == "p" && $0[1].count == 64 && seen.insert($0[1]).inserted ? $0[1] : nil }
        }
        guard isCurrent(account) else { return false }
        show(people, savedAt: newest.created_at)
        if sure { isLoaded = true }
        return sure
    }

    private func show(_ people: [String], savedAt: Int) {
        friends = people
        self.savedAt = savedAt
        UserDefaults.standard.set(people, forKey: cacheKey(owner))
    }

    func add(_ people: [String]) async throws {
        try await change { list in
            for person in people where !list.contains(person) { list.append(person) }
            if list.count > Self.limit { throw ListError.full }
        }
    }

    func remove(_ person: String) async throws {
        try await change { $0.removeAll { $0 == person } }
    }

    /// Changes the real list, saves it, and only then shows it: a friend shown as removed must
    /// really be removed before the next clip goes out.
    private func change(_ edit: (inout [String]) throws -> Void) async throws {
        let account = owner
        isSaving = true
        defer { isSaving = false }
        // Read again each time: the list may have changed on another phone since.
        guard await load() else { throw ListError.notSaved }
        var people = friends
        try edit(&people)
        guard people != friends else { return }
        guard isCurrent(account), let signer = try? keyManager.makePrivateSigner(), signer.publicKey == account,
              let json = try? JSONEncoder().encode(people.map { ["p", $0] }),
              let content = try? await signer.nip44Encrypt(String(decoding: json, as: UTF8.self), to: account)
        else { throw ListError.notSaved }
        let now = max(Int(Date().timeIntervalSince1970), savedAt + 1)
        let unsigned = UnsignedEvent(pubkey: account, created_at: now, kind: NostrKind.followSet,
                                     tags: [["d", Self.listId]], content: content)
        guard let event = try? await signer.sign(event: unsigned), isCurrent(account),
              await relayPool.publishConfirmed(event: event) else { throw ListError.notSaved }
        guard isCurrent(account) else { return }
        show(people, savedAt: now)
    }
}
