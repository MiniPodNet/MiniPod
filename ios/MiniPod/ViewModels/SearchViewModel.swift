import SwiftUI
import Combine

// NIP-50 capable relays used for name and text search (the approach Damus and Amethyst use).
// Checked 2026-11-22: these return people for a name search; relay.nostr.band, the old
// default, no longer answers, and Primal and nos.lol reject the search field.
private let searchRelayURLs = [
    "wss://relay.ditto.pub",
    "wss://nostr.wine",
    "wss://search.nos.today"
]

/// A search relay that puts well-known people first (Vertex, by web of trust). The others list
/// people in no useful order, so a famous name was lost among look-alikes.
private let rankedSearchRelayURL = "wss://relay.vertexlab.io"

@MainActor
final class SearchViewModel: ObservableObject {
    enum Tab { case people, posts }

    @Published var query: String = ""
    @Published var selectedTab: Tab = .people
    @Published private(set) var userResults: [UserProfile] = []
    @Published private(set) var postResults: [AudioPost] = []
    @Published private(set) var isSearching: Bool = false
    @Published private(set) var hasSearched: Bool = false

    // Dedicated pool pointing only at NIP-50 search relays.
    // Kept alive for the lifetime of the view so the connection stays warm.
    private let searchPool: RelayPool
    private let feedService: FeedService
    private let profileService: ProfileService
    private let rankedPool: RelayPool
    private let rankedProfileService: ProfileService
    // Used for direct npub/hex lookups — general relays have better coverage than search-only relays.
    private let lookupProfileService: ProfileService
    // Client-side audio search against the main relays: the search relays don't
    // reliably index kind-1222, so NIP-50 alone returns nothing for audio.
    private let mainFeedService: FeedService

    private var searchTask: Task<Void, Never>?
    private var debounceTask: Task<Void, Never>?

    init(mainRelayPool: RelayPool? = nil) {
        let pool = RelayPool()
        pool.connect(relays: searchRelayURLs)
        self.searchPool = pool
        self.feedService = FeedService(relayPool: pool)
        self.profileService = ProfileService(relayPool: pool)
        let ranked = RelayPool()
        ranked.connect(relays: [rankedSearchRelayURL])
        self.rankedPool = ranked
        self.rankedProfileService = ProfileService(relayPool: ranked)

        if let mainRelayPool {
            self.lookupProfileService = ProfileService(relayPool: mainRelayPool)
            self.mainFeedService = FeedService(relayPool: mainRelayPool)
        } else {
            // Fallback: create a pool with well-known general relays.
            let lookupPool = RelayPool()
            lookupPool.connect(relays: [
                "wss://relay.primal.net",
                "wss://relay.damus.io",
                "wss://nos.lol",
                "wss://relay.nostr.band"
            ])
            self.lookupProfileService = ProfileService(relayPool: lookupPool)
            self.mainFeedService = FeedService(relayPool: lookupPool)
        }
    }

    // Call on every keystroke — debounces 500 ms then fires search.
    func queryChanged() {
        debounceTask?.cancel()
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2 else {
            if trimmed.isEmpty { clearResults() }
            return
        }
        debounceTask = Task {
            try? await Task.sleep(nanoseconds: 500_000_000)
            guard !Task.isCancelled else { return }
            fireSearch(trimmed)
        }
    }

    // Explicit search (keyboard submit button).
    func search() {
        debounceTask?.cancel()
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { clearResults(); return }
        fireSearch(trimmed)
    }

    func clear() {
        debounceTask?.cancel()
        searchTask?.cancel()
        query = ""
        clearResults()
    }

    // MARK: - Private

    private func fireSearch(_ trimmed: String) {
        searchTask?.cancel()
        userResults = []
        postResults = []
        isSearching = true
        hasSearched = true

        searchTask = Task {
            // Wait up to 6 s for at least one search relay to connect, polling
            // every 250 ms — fires immediately if already connected.
            await waitForConnection(timeout: 6.0)
            guard !Task.isCancelled else { return }

            // Handle npub or raw hex pubkey — bypass NIP-50 and do a direct author lookup
            // against general relays (better coverage than search-only relays).
            if let hexPubkey = resolveHexPubkey(from: trimmed) {
                let profile = await lookupProfileService.fetchProfile(pubkey: hexPubkey)
                guard !Task.isCancelled else { return }
                // A pasted npub always finds the person, even one with no profile yet (many new
                // accounts have none), so they can still be followed or sent a private note.
                self.userResults = [profile ?? UserProfile(
                    id: hexPubkey, username: NostrName.shortNpub(hexPubkey), displayName: nil, avatarUrl: nil,
                    bannerUrl: nil, bio: nil, nip05: nil, lud16: nil, followersCount: 0, followingCount: 0,
                    postsCount: 0, avatarPattern: String(hexPubkey.prefix(6)))]
                self.selectedTab = .people
                self.isSearching = false
                return
            }

            guard !Task.isCancelled else { return }

            // NIP-05 identifier (name@domain) — resolve to hex over HTTPS, then fetch the
            // profile from general relays. Done BEFORE relay search because NIP-50 full-text
            // search can't match NIP-05 addresses (they live in the domain's nostr.json,
            // not in kind-0 event content). Mirrors the Android SearchViewModel.
            if trimmed.contains("@"), let hexPubkey = await resolveNip05(trimmed) {
                let profile = await lookupProfileService.fetchProfile(pubkey: hexPubkey)
                guard !Task.isCancelled else { return }
                if let profile {
                    self.userResults = [profile]
                    self.selectedTab = .people
                    self.isSearching = false
                    return
                }
            }

            guard !Task.isCancelled else { return }

            // A single word is also tried as a hashtag (#t), which every relay supports.
            let tag = trimmed.hasPrefix("#") ? String(trimmed.dropFirst()) : trimmed
            let isTag = !tag.isEmpty && !tag.contains(" ")
            let wantsPeople = !trimmed.hasPrefix("#")
            // People appear as soon as they're found; clips fill in after.
            if wantsPeople {
                Task { [weak self] in
                    guard let self else { return }
                    async let ranked = self.rankedProfileService.searchProfilesInRelayOrder(query: trimmed)
                    async let others = self.profileService.searchProfiles(query: trimmed)
                    let found = await Self.bestFirst(ranked + others, query: trimmed)
                    guard !Task.isCancelled, self.query.trimmingCharacters(in: .whitespacesAndNewlines) == trimmed else { return }
                    self.userResults = found
                }
            }
            async let posts = trimmed.hasPrefix("#") ? [] : feedService.searchAudioPosts(query: trimmed)
            async let fallbackPosts = mainFeedService.searchAudioPostsClientSide(query: tag)
            async let tagPosts = isTag ? mainFeedService.searchAudioPostsByHashtag(tag) : []
            let (p, fp, tp) = await (posts, fallbackPosts, tagPosts)
            guard !Task.isCancelled else { return }
            var seenPostIds = Set(p.map(\.id))
            let merged = p + (tp + fp).filter { seenPostIds.insert($0.id).inserted }
            self.postResults = merged.sorted { $0.timestamp > $1.timestamp }
            self.isSearching = false
        }
    }

    /// Each person once, those whose name matches before those found by other text (such as
    /// their bio or domain). Otherwise keeps the order given.
    private static func bestFirst(_ people: [UserProfile], query: String) -> [UserProfile] {
        var seen = Set<String>()
        let unique = people.filter { seen.insert($0.id).inserted }
        let q = query.lowercased()
        func nameMatches(_ person: UserProfile) -> Bool {
            let handle = person.nip05?.split(separator: "@").first.map(String.init) ?? ""
            return [person.username, person.displayName ?? "", handle].contains { $0.lowercased().contains(q) }
        }
        return unique.filter(nameMatches) + unique.filter { !nameMatches($0) }
    }

    /// Polls until at least one relay in the search pool is connected, or `timeout` elapses.
    private func waitForConnection(timeout: TimeInterval) async {
        guard searchPool.connectedCount == 0 else { return }
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            try? await Task.sleep(nanoseconds: 250_000_000) // 250 ms
            if searchPool.connectedCount > 0 { return }
        }
    }

    /// Returns a hex pubkey if `query` is an npub or a 64-char hex string, otherwise nil.
    private func resolveHexPubkey(from raw: String) -> String? {
        var query = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if query.lowercased().hasPrefix("nostr:") { query = String(query.dropFirst(6)) }
        // nprofile: TLV whose first entry (type 0, 32 bytes) is the pubkey.
        if query.lowercased().hasPrefix("nprofile1"),
           let decoded = try? NIP19.decode(query), decoded.hrp == "nprofile",
           decoded.hex.hasPrefix("0020"), decoded.hex.count >= 68 {
            return String(decoded.hex.dropFirst(4).prefix(64))
        }
        if query.lowercased().hasPrefix("npub1"),
           let decoded = try? NIP19.decode(query),
           decoded.hrp == "npub" {
            return decoded.hex
        }
        if query.count == 64 && query.allSatisfy({ $0.isHexDigit }) {
            return query.lowercased()
        }
        return nil
    }

    private func clearResults() {
        userResults = []
        postResults = []
        hasSearched = false
        isSearching = false
    }

    /// NIP-05 resolution: `name@domain` → hex pubkey via
    /// `https://<domain>/.well-known/nostr.json?name=<name>`. For shorthand like
    /// `flash@primal` (no TLD) a few common completions are tried before giving up.
    private func resolveNip05(_ query: String) async -> String? {
        let parts = query.split(separator: "@", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { return nil }
        let name = parts[0].trimmingCharacters(in: .whitespaces).lowercased()
        let rawDomain = parts[1].trimmingCharacters(in: .whitespaces).lowercased()
        guard !name.isEmpty, !rawDomain.isEmpty,
              !rawDomain.contains(where: { $0.isWhitespace }) else { return nil }

        let candidateDomains = rawDomain.contains(".")
            ? [rawDomain]
            : ["\(rawDomain).net", "\(rawDomain).com", "\(rawDomain).org"]
        for domain in candidateDomains {
            if let hex = await tryFetchNip05(name: name, domain: domain) { return hex }
        }
        return nil
    }

    private func tryFetchNip05(name: String, domain: String) async -> String? {
        guard let encodedName = name.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
              let url = URL(string: "https://\(domain)/.well-known/nostr.json?name=\(encodedName)")
        else { return nil }

        guard let (data, response) = try? await URLSession.shared.data(from: url),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let names = json["names"] as? [String: Any] else { return nil }

        let hex = ((names[name] as? String) ?? (names[name.lowercased()] as? String))?.lowercased()
        guard let hex, hex.count == 64, hex.allSatisfy({ $0.isHexDigit }) else { return nil }
        return hex
    }
}
