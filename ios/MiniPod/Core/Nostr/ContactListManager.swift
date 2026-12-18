import Foundation
import Combine
import os

// MARK: - ContactListManager
// Owns the logged-in user's NIP-02 contact list (kind 3), plus private follows.
// Single source of truth for who the user follows.
//
// Private follows: people you follow without it showing on your public list. They're kept in a
// NIP-51 follow set (kind 30000, d = "minipod-private-follows") whose items are NIP-44 encrypted
// to your own key, so only you can read them. `followedPubkeys` is both lists together, so the
// Following feed and everything else treat them the same. Relays still see which people your
// feed asks for, and other Nostr apps won't show private follows.

final class ContactListManager: ObservableObject {
    private let log = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "net.minipod.ios",
        category: "ContactList"
    )

    /// Everyone you follow, public and private.
    @Published private(set) var followedPubkeys: Set<String> = []
    /// Only the private ones.
    @Published private(set) var privateFollows: Set<String> = [] { didSet { recompute() } }
    /// Only the public ones (the kind-3 list).
    private var publicFollows: Set<String> = [] { didSet { recompute() } }
    private func recompute() {
        var all = publicFollows.union(privateFollows)
        for change in inProgress.values { if change.following { all.insert(change.pubkey) } else { all.remove(change.pubkey) } }
        followedPubkeys = all
    }
    /// Changes shown at once while the newest list is read and the new one is sent.
    private var inProgress: [Int: (pubkey: String, following: Bool)] = [:] { didSet { recompute() } }
    private var changeCount = 0
    /// Changes run one after the other, so each starts from the list the one before it made.
    private var lastChange: Task<Void, Never>?

    static let privateListId = "minipod-private-follows"
    private var privateListLoaded = false

    private let relayPool: RelayPool
    private let keyManager: KeyManager
    private var cancellables = Set<AnyCancellable>()

    // Guards against clobbering: we must fetch the user's real kind-3 from relays before
    // republishing it, or a follow/unfollow made before the list loads would overwrite the
    // full list with a stale/partial local copy. We also preserve the `content` (NIP-02
    // relay list) and any non-`p` tags from the latest fetched event.
    private var remoteListLoaded = false
    /// Times of the newest lists known here. An older one from a relay never replaces them.
    private var publicListAt = 0
    private var privateListAt = 0
    /// The key was made on this phone in this session, so no other app can have a list for it.
    private var madeHere = false
    private var preservedContent = ""
    private var preservedOtherTags: [[String]] = []

    /// The account everything above belongs to ("" when signed out). Checked after every wait, so
    /// an answer that arrives late for one account never lands in, or is published under, another.
    private var owner = ""

    /// Starts again from the signed-in account's cache when the account has changed.
    private func adoptCurrentAccount() {
        let current = keyManager.isLoggedIn ? keyManager.publicKeyHex : ""
        guard current != owner else { return }
        owner = current
        privateListLoaded = false
        remoteListLoaded = false
        publicListAt = 0
        privateListAt = 0
        madeHere = false
        inProgress = [:]
        preservedContent = ""
        preservedOtherTags = []
        // Cached lists show at once, so the Following feed doesn't wait for relays.
        publicFollows = current.isEmpty ? [] : loadFromCache(for: current) ?? []
        privateFollows = current.isEmpty ? [] : Set(UserDefaults.standard.stringArray(forKey: privateCacheKey(for: current)) ?? [])
    }

    /// True while `account` is still the one in use and these lists are its own.
    private func isCurrent(_ account: String) -> Bool {
        !account.isEmpty && account == owner && keyManager.isLoggedIn && keyManager.publicKeyHex == account
    }

    // MARK: - UserDefaults persistence

    private func cacheKey(for pubkey: String) -> String { "contactList_\(pubkey)" }

    private func saveToCache(_ pubkeys: Set<String>, for pubkey: String) {
        UserDefaults.standard.set(Array(pubkeys), forKey: cacheKey(for: pubkey))
    }

    private func privateCacheKey(for pubkey: String) -> String { "privateFollows_\(pubkey)" }

    private func loadFromCache(for pubkey: String) -> Set<String>? {
        guard let saved = UserDefaults.standard.array(forKey: cacheKey(for: pubkey)) as? [String],
              !saved.isEmpty else { return nil }
        return Set(saved)
    }

    init(relayPool: RelayPool, keyManager: KeyManager) {
        self.relayPool = relayPool
        self.keyManager = keyManager

        adoptCurrentAccount()

        // Load (or clear) the contact list whenever login state changes.
        keyManager.$isLoggedIn
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] loggedIn in
                guard let self else { return }
                self.adoptCurrentAccount()
                guard loggedIn else { return }
                Task {
                    await self.loadContactList()
                    await self.loadPrivateFollows()
                }
            }
            .store(in: &cancellables)
    }

    // MARK: - Query

    func isFollowing(_ pubkey: String) -> Bool {
        followedPubkeys.contains(pubkey)
    }

    func isFollowingPrivately(_ pubkey: String) -> Bool {
        // Only when they really are off the public list: someone on both is followed publicly.
        privateFollows.contains(pubkey) && !publicFollows.contains(pubkey)
    }

    // MARK: - Load

    /// Reads the newest public list. True when it's sure to be the newest, so it can be changed and
    /// published: enough relays answered, or they still have the one this phone already knew.
    @MainActor
    @discardableResult
    func loadContactList() async -> Bool {
        adoptCurrentAccount()
        let account = owner
        guard !account.isEmpty else { return false }
        let filter = NostrFilter(
            authors: [account],
            kinds: [NostrKind.contactList],
            limit: 1
        )
        func newest(_ events: [NostrEvent]) -> NostrEvent? {
            events.filter { $0.pubkey == account && $0.kind == NostrKind.contactList }.max { $0.created_at < $1.created_at }
        }
        var query = await relayPool.queryWithStatus(filters: [filter], timeout: 6.0)
        var found = newest(query.events)
        // None on the relays in use. An account that started in another app may keep it elsewhere.
        if found == nil, query.isComplete, publicListAt == 0, !madeHere, isCurrent(account) {
            query = await RelayPool.queryIndexRelays(filter)
            found = newest(query.events)
        }
        guard isCurrent(account) else { return false }
        guard let latest = found else {
            // Only now is it sure that no relay has a list. Anything less may just be a slow relay,
            // with the real list still unknown. (Follows this phone remembers are kept.)
            if query.isComplete || madeHere { remoteListLoaded = true }
            return query.isComplete || madeHere
        }
        let sure = query.isComplete || madeHere || (remoteListLoaded && latest.created_at >= publicListAt)
        if sure { remoteListLoaded = true }
        // A relay that missed this phone's last change still has the list from before it.
        guard latest.created_at > publicListAt else { return sure }
        let pubkeys = latest.tags.compactMap { tag -> String? in
            guard tag.count >= 2, tag[0] == "p" else { return nil }
            let pk = tag[1].trimmingCharacters(in: .whitespacesAndNewlines)
            return pk.isEmpty ? nil : pk
        }
        publicFollows = Set(pubkeys)
        // Preserve everything that isn't a follow ("p") tag plus the relay-list content, so
        // a later follow/unfollow republish doesn't strip the user's relay list / other data.
        preservedContent = latest.content
        preservedOtherTags = latest.tags.filter { $0.first != "p" }
        publicListAt = latest.created_at
        saveToCache(publicFollows, for: account)
        return sure
    }

    /// Reads the encrypted private list. With a signer app, the signer decrypts it.
    @MainActor
    @discardableResult
    func loadPrivateFollows() async -> Bool {
        adoptCurrentAccount()
        let account = owner
        guard let signer = privateSigner(for: account) else { return false }
        let filter = NostrFilter(authors: [account], kinds: [NostrKind.followSet], limit: 1, d: [Self.privateListId])
        let query = await relayPool.queryWithStatus(filters: [filter], timeout: 6.0)
        guard isCurrent(account) else { return false }
        guard let latest = query.events.filter({ $0.pubkey == account && $0.kind == NostrKind.followSet })
            .max(by: { $0.created_at < $1.created_at }) else {
            if query.isComplete || madeHere { privateListLoaded = true }
            return query.isComplete || madeHere
        }
        let sure = query.isComplete || madeHere || (privateListLoaded && latest.created_at >= privateListAt)
        guard latest.created_at > privateListAt else { if sure { privateListLoaded = true }; return sure }
        var people: Set<String> = []
        if !latest.content.isEmpty {
            guard let plain = try? await signer.nip44Decrypt(latest.content, from: account),
                  let tags = try? JSONDecoder().decode([[String]].self, from: Data(plain.utf8)) else {
                log.error("[ContactList] Couldn't read the private follows list")
                return false
            }
            people = Set(tags.compactMap { $0.count >= 2 && $0[0] == "p" ? $0[1] : nil })
        }
        // A signer app can take a while to answer.
        guard isCurrent(account), latest.created_at > privateListAt else { return false }
        privateFollows = people
        privateListAt = latest.created_at
        if sure { privateListLoaded = true }
        UserDefaults.standard.set(Array(privateFollows), forKey: privateCacheKey(for: account))
        return sure
    }

    // MARK: - Mutate

    /// Runs one change after those before it. The new state shows at once and is taken back when
    /// the change couldn't be made. `work` starts with the real, newest list: a kind-3 list replaces
    /// the whole previous one, so publishing without it could wipe follows made in another app.
    @MainActor
    private func change(_ people: [String], following: Bool, onFailure: @escaping @MainActor () -> Void,
                        _ work: @escaping @MainActor (_ account: String) async -> Bool) {
        adoptCurrentAccount()
        let account = owner   // the account that was tapped in, even if it changes meanwhile
        let ids = people.map { person -> Int in
            changeCount += 1
            inProgress[changeCount] = (person, following)
            return changeCount
        }
        let before = lastChange
        lastChange = Task { @MainActor in
            await before?.value
            let done = isCurrent(account) ? await work(account) : false
            for id in ids { inProgress[id] = nil }
            if !done, isCurrent(account) {
                log.error("[ContactList] Couldn't confirm the current list; change not published")
                onFailure()
            }
        }
    }

    @MainActor
    func toggle(pubkey: String, onFailure: @escaping @MainActor () -> Void = {}) {
        adoptCurrentAccount()
        let following = !followedPubkeys.contains(pubkey)
        change([pubkey], following: following, onFailure: onFailure) { [self] account in
            guard await loadContactList(), isCurrent(account) else { return false }
            if following {
                guard !publicFollows.contains(pubkey), !privateFollows.contains(pubkey) else { return true }
                return await publish(publicFollows.union([pubkey]), account: account)
            }
            // Someone can be on both lists, or on one this phone hasn't read yet.
            if publicFollows.contains(pubkey) {
                guard await publish(publicFollows.subtracting([pubkey]), account: account) else { return false }
            }
            return privateFollows.contains(pubkey) ? await setPrivate(pubkey, following: false, account: account) : true
        }
    }

    /// Follows everyone given who isn't followed yet, in one list update. For a new account:
    /// MiniPicks and whoever's link brought them here. `isNew`: a key made just now has no list yet.
    @MainActor
    func follow(_ pubkeys: [String], isNew: Bool = false) {
        adoptCurrentAccount()
        if isNew, !owner.isEmpty { madeHere = true; remoteListLoaded = true }
        let people = pubkeys.filter { $0.count == 64 && $0 != owner && !followedPubkeys.contains($0) }
        guard !people.isEmpty else { return }
        change(people, following: true, onFailure: {}) { [self] account in
            if !isNew { guard await loadContactList(), isCurrent(account) else { return false } }
            let new = people.filter { !publicFollows.contains($0) && !privateFollows.contains($0) }
            return new.isEmpty ? true : await publish(publicFollows.union(new), account: account)
        }
    }

    /// Follow someone without it showing on your public list. Someone you already follow
    /// publicly moves to the private list (an older public list may still be kept by relays).
    @MainActor
    func followPrivately(pubkey: String, onFailure: @escaping @MainActor () -> Void = {}) {
        change([pubkey], following: true, onFailure: onFailure) { [self] account in
            guard await loadContactList(), isCurrent(account) else { return false }
            // On the private list first, so a failure in between never loses the person.
            guard await setPrivate(pubkey, following: true, account: account) else { return false }
            return publicFollows.contains(pubkey) ? await publish(publicFollows.subtracting([pubkey]), account: account) : true
        }
    }

    @MainActor
    private func setPrivate(_ pubkey: String, following: Bool, account: String) async -> Bool {
        // Like kind 3, the private list replaces itself; don't publish one without the real list.
        guard await loadPrivateFollows(), isCurrent(account), let signer = privateSigner(for: account) else { return false }
        guard privateFollows.contains(pubkey) != following else { return true }
        let people = following ? privateFollows.union([pubkey]) : privateFollows.subtracting([pubkey])
        let items = people.sorted().map { ["p", $0] }
        let at = max(Int(Date().timeIntervalSince1970), privateListAt + 1)
        guard let json = try? JSONEncoder().encode(items), let plain = String(data: json, encoding: .utf8),
              let content = try? await signer.nip44Encrypt(plain, to: account) else { return false }
        let unsigned = UnsignedEvent(
            pubkey: account,
            created_at: at,
            kind: NostrKind.followSet,
            tags: [["d", Self.privateListId]],
            content: content
        )
        guard let event = try? await signer.sign(event: unsigned), isCurrent(account) else { return false }
        // Counted only once a relay has kept it, so the lock never shows for a list nobody has.
        guard await relayPool.publishConfirmed(event: event), isCurrent(account) else { return false }
        privateFollows = people
        privateListAt = at
        UserDefaults.standard.set(Array(people), forKey: privateCacheKey(for: account))
        return true
    }

    /// The account's own key, or nil once another account is in use: a list is only ever signed
    /// by the account it belongs to.
    private func privateSigner(for account: String) -> PrivateSigner? {
        guard isCurrent(account), let signer = try? keyManager.makePrivateSigner(), signer.publicKey == account else { return nil }
        return signer
    }

    // MARK: - Publish to relays

    /// Signs and sends the whole public list, and only then counts it as the list.
    @MainActor
    private func publish(_ people: Set<String>, account: String) async -> Bool {
        guard isCurrent(account), let signer = try? keyManager.makeSigner(), signer.publicKey == account else { return false }
        // Never older than the list it replaces, or relays would keep the old one.
        let at = max(Int(Date().timeIntervalSince1970), publicListAt + 1)
        let unsigned = UnsignedEvent(
            pubkey: account,
            created_at: at,
            kind: NostrKind.contactList,
            tags: preservedOtherTags + people.map { ["p", $0] },
            content: preservedContent
        )
        guard let event = try? await signer.sign(event: unsigned), isCurrent(account) else { return false }
        guard await relayPool.publishConfirmed(event: event), isCurrent(account) else { return false }
        publicFollows = people
        publicListAt = at
        saveToCache(people, for: account)
        log.debug("[ContactList] Published updated list with \(people.count) follows")
        return true
    }
}
