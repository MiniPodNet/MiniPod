import Foundation

final class ProfileService {
    private struct CachedProfileMetadata: Codable {
        let pubkey: String
        let username: String
        let displayName: String?
        let avatarUrl: String?
        let bannerUrl: String?
        let bio: String?
        let lud16: String?
        let updatedAt: Int
    }

    private enum CacheKeys {
        static let currentPrefix = "minipod.profile.local"
        static let legacyPrefix = "sharp.profile.local"
    }

    private let relayPool: RelayPool

    /// Sets the Lightning address on the public profile. A kind-0 event replaces the whole
    /// profile, so it starts from the latest one and changes nothing if that can't be loaded.
    func publishLightningAddress(_ address: String, signer: EventSigner) async -> Bool {
        let filter = NostrFilter(authors: [signer.publicKey], kinds: [NostrKind.metadata], limit: 1)
        let existing = await relayPool.queryWithStatus(filters: [filter], timeout: 5.0, eoseQuorum: 0.8)
        let latest = existing.events.filter { $0.pubkey == signer.publicKey && $0.kind == NostrKind.metadata }
            .max { $0.created_at < $1.created_at }
        guard latest != nil || existing.isComplete else { return false }
        var metadata: [String: Any] = [:]
        if let latest {
            // An unreadable profile must not be replaced by an almost empty one.
            guard let data = latest.content.data(using: .utf8),
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return false }
            metadata = json
        }
        metadata["lud16"] = address.isEmpty ? nil : address
        guard let data = try? JSONSerialization.data(withJSONObject: metadata),
              let content = String(data: data, encoding: .utf8),
              let event = try? await signer.sign(event: UnsignedEvent(
                pubkey: signer.publicKey, created_at: Int(Date().timeIntervalSince1970),
                kind: NostrKind.metadata, tags: latest?.tags ?? [], content: content)) else { return false }
        return await relayPool.publishConfirmed(event: event)
    }

    /// The first profile of an account that was just created here, so people see a name.
    func publishNewProfile(name: String, picture: String? = nil, signer: EventSigner) async {
        let now = Int(Date().timeIntervalSince1970)
        Self.persistLocalProfile(pubkey: signer.publicKey, username: name, displayName: name, avatarUrl: picture,
                                 bannerUrl: nil, bio: nil, lud16: nil, updatedAt: now)
        var fields: [String: String] = [:]
        if !name.isEmpty { fields["name"] = name; fields["display_name"] = name }
        if let picture { fields["picture"] = picture }
        guard let data = try? JSONSerialization.data(withJSONObject: fields),
              let content = String(data: data, encoding: .utf8),
              let event = try? await signer.sign(event: UnsignedEvent(
                pubkey: signer.publicKey, created_at: now, kind: NostrKind.metadata, tags: [], content: content)) else { return }
        // Signing up can happen before the relays have connected.
        for attempt in 0..<4 {
            if await relayPool.publishConfirmed(event: event) { return }
            try? await Task.sleep(nanoseconds: UInt64(attempt + 1) * 3_000_000_000)
        }
    }

    init(relayPool: RelayPool) {
        self.relayPool = relayPool
    }

    // Profile metadata is enrichment, not source-of-truth: 80% of relays EOSEing is enough,
    // and it stops one slow relay from pinning these queries to their full timeout.
    private static let enrichmentEOSEQuorum = 0.8

    func fetchProfile(pubkey: String) async -> UserProfile? {
        let filter = NostrFilter(authors: [pubkey], kinds: [NostrKind.metadata], limit: 1)
        let events = await relayPool.query(filters: [filter], timeout: 5.0, eoseQuorum: Self.enrichmentEOSEQuorum)
        let event = events.max(by: isOlderProfileEvent)
        let remoteProfile = event.flatMap(parseProfile)
        let cachedProfile = Self.loadCachedProfile(pubkey: pubkey)
        return mergedProfile(
            remoteProfile: remoteProfile,
            remoteTimestamp: event?.created_at,
            cachedProfile: cachedProfile,
            pubkey: pubkey
        )
    }

    func fetchFollowList(pubkey: String) async -> [String] {
        let filter = NostrFilter(authors: [pubkey], kinds: [NostrKind.contactList], limit: 1)
        let events = await relayPool.query(filters: [filter], timeout: 6.0, eoseQuorum: Self.enrichmentEOSEQuorum)
        guard let event = events.sorted(by: { $0.created_at > $1.created_at }).first else { return [] }
        let pubkeys = event.tags.filter { $0.first == "p" }.compactMap { $0[safe: 1] }
        return deduplicated(pubkeys)
    }

    /// Fetches real follower/following/post counts via NIP-85 kind 30382 from Primal's relay.
    /// Returns nil if Primal has no stats for this pubkey.
    func fetchUserStats(pubkey: String) async -> PrimalUserStats? {
        let filter = NostrFilter(
            authors: [PrimalConfig.statsPubkey],
            kinds: [NostrKind.primalUserStats],
            limit: 1,
            d: [pubkey]
        )
        let events = await relayPool.query(filters: [filter], timeout: 5.0)
        guard let event = events.max(by: { $0.created_at < $1.created_at }) else { return nil }

        func tagInt(_ name: String) -> Int {
            event.tags.first(where: { $0.first == name })?[safe: 1].flatMap(Int.init) ?? 0
        }

        let followers = tagInt("followers_count")
        let following = tagInt("following_count")
        let notes = tagInt("note_count")
        guard followers > 0 || following > 0 || notes > 0 else { return nil }
        return PrimalUserStats(followersCount: followers, followingCount: following, noteCount: notes)
    }

    func fetchFollowers(of pubkey: String, limit: Int = 200) async -> [String] {
        let filter = NostrFilter(kinds: [NostrKind.contactList], limit: limit, p: [pubkey])
        let events = await relayPool.query(filters: [filter], timeout: 7.0)
        let followerPubkeys = events.map(\.pubkey).filter { $0 != pubkey }
        return deduplicated(followerPubkeys)
    }

    func fetchProfiles(pubkeys: [String]) async -> [UserProfile] {
        let uniquePubkeys = deduplicated(pubkeys)
        guard !uniquePubkeys.isEmpty else { return [] }

        var latestMetadataByAuthor = [String: NostrEvent]()
        for chunkStart in stride(from: 0, to: uniquePubkeys.count, by: 80) {
            let chunk = Array(uniquePubkeys[chunkStart..<min(chunkStart + 80, uniquePubkeys.count)])
            let filter = NostrFilter(authors: chunk, kinds: [NostrKind.metadata], limit: chunk.count * 2)
            let events = await relayPool.query(filters: [filter], timeout: 6.0, eoseQuorum: Self.enrichmentEOSEQuorum)
            for event in events {
                if let current = latestMetadataByAuthor[event.pubkey] {
                    if event.created_at > current.created_at {
                        latestMetadataByAuthor[event.pubkey] = event
                    }
                } else {
                    latestMetadataByAuthor[event.pubkey] = event
                }
            }
        }

        return uniquePubkeys.map { pubkey in
            if let event = latestMetadataByAuthor[pubkey], let parsed = parseProfile(event: event) {
                return parsed
            }
            return UserProfile(
                id: pubkey,
                username: NostrName.shortNpub(pubkey),
                followersCount: 0,
                followingCount: 0,
                postsCount: 0,
                avatarPattern: String(pubkey.prefix(6))
            )
        }
    }

    // Called from SearchViewModel which points its relayPool exclusively at
    // NIP-50 search relays. Results are pre-filtered — no client-side filter needed.
    func searchProfiles(query: String, limit: Int = 20) async -> [UserProfile] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return [] }

        let filter = NostrFilter(kinds: [NostrKind.metadata], limit: 100, search: q)
        // Search is exploratory: 2 of 3 search relays answering is plenty — don't let one
        // dead relay pin results to the full timeout.
        // Return once the fastest search relay answers (plus the pool's short grace period for
        // the others), capped at 4s, so names appear quickly.
        let events = await relayPool.query(filters: [filter], timeout: 4.0, eoseQuorum: 0.34)

        // Keep only the latest metadata event per pubkey.
        var byPubkey = [String: NostrEvent]()
        for event in events {
            if let current = byPubkey[event.pubkey] {
                if event.created_at > current.created_at { byPubkey[event.pubkey] = event }
            } else {
                byPubkey[event.pubkey] = event
            }
        }

        return byPubkey.values
            .sorted { $0.created_at > $1.created_at }
            .prefix(limit)
            .compactMap { parseProfile(event: $0) }
    }

    /// People by name in the order the relay sends them. Use with a pool of one relay that
    /// orders results by reputation.
    func searchProfilesInRelayOrder(query: String, limit: Int = 20) async -> [UserProfile] {
        let filter = NostrFilter(kinds: [NostrKind.metadata], limit: limit, search: query)
        let events = await relayPool.query(filters: [filter], timeout: 2.5)
        var seen = Set<String>()
        return events.filter { seen.insert($0.pubkey).inserted }.compactMap { parseProfile(event: $0) }
    }

    func fetchRepostEventIds(pubkey: String, limit: Int = 100) async -> [String] {
        let filter = NostrFilter(authors: [pubkey], kinds: [NostrKind.repost, NostrKind.genericRepost], limit: limit)
        let events = await relayPool.query(filters: [filter], timeout: 6.0)
        let sorted = events.sorted { $0.created_at > $1.created_at }
        let ids = sorted.compactMap { repostEvent in
            repostEvent.tags.first(where: { $0.first == "e" })?[safe: 1]
        }
        return deduplicated(ids)
    }

    func fetchZapRecords(recipientPubkey: String, limit: Int = 100) async -> [ZapRecord] {
        let filter = NostrFilter(kinds: [NostrKind.zapReceipt], limit: limit, p: [recipientPubkey])
        let events = await relayPool.query(filters: [filter], timeout: 7.0)

        let zaps = events.compactMap { event -> ZapRecord? in
            // A receipt is signed by the recipient's Lightning provider. The sender and note
            // are in the embedded zap request, and the amount is in the invoice.
            guard let invoice = event.tags.first(where: { $0.first == "bolt11" })?[safe: 1],
                  let msats = Bolt11.amountMsats(invoice), msats >= 1_000 else { return nil }
            let request = event.tags.first(where: { $0.first == "description" })?[safe: 1]
                .flatMap { $0.data(using: .utf8) }
                .flatMap { try? JSONDecoder().decode(NostrEvent.self, from: $0) }
            return ZapRecord(
                id: event.id,
                senderPubkey: request?.pubkey ?? event.pubkey,
                amount: msats / 1_000,
                timestamp: event.created_at,
                comment: (request?.content).flatMap { $0.isEmpty ? nil : $0 }
            )
        }

        return zaps.sorted { $0.timestamp > $1.timestamp }
    }

    static func persistLocalProfile(
        pubkey: String,
        username: String,
        displayName: String?,
        avatarUrl: String?,
        bannerUrl: String?,
        bio: String?,
        lud16: String?,
        updatedAt: Int
    ) {
        let cached = CachedProfileMetadata(
            pubkey: pubkey,
            username: username,
            displayName: displayName,
            avatarUrl: avatarUrl,
            bannerUrl: bannerUrl,
            bio: bio,
            lud16: lud16,
            updatedAt: updatedAt
        )

        guard let data = try? JSONEncoder().encode(cached) else { return }
        UserDefaults.standard.set(data, forKey: cacheKey(pubkey))
    }

    private func parseProfile(event: NostrEvent) -> UserProfile? {
        guard let data = event.content.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return UserProfile(
                id: event.pubkey,
                username: NostrName.shortNpub(event.pubkey),
                followersCount: 0,
                followingCount: 0,
                postsCount: 0,
                avatarPattern: String(event.pubkey.prefix(6))
            )
        }
        let name = NostrName.display(from: json, pubkey: event.pubkey)
        return UserProfile(
            id: event.pubkey,
            username: name,
            displayName: json["display_name"] as? String,
            avatarUrl: json["picture"] as? String,
            bannerUrl: json["banner"] as? String,
            bio: json["about"] as? String,
            nip05: json["nip05"] as? String,
            lud16: json["lud16"] as? String,
            followersCount: 0,
            followingCount: 0,
            postsCount: 0,
            avatarPattern: String(event.pubkey.prefix(6))
        )
    }

    private func isOlderProfileEvent(_ lhs: NostrEvent, _ rhs: NostrEvent) -> Bool {
        if lhs.created_at != rhs.created_at {
            return lhs.created_at < rhs.created_at
        }
        return lhs.id < rhs.id
    }

    private func mergedProfile(
        remoteProfile: UserProfile?,
        remoteTimestamp: Int?,
        cachedProfile: CachedProfileMetadata?,
        pubkey: String
    ) -> UserProfile? {
        guard let cachedProfile else { return remoteProfile }

        if let remoteTimestamp, remoteTimestamp > cachedProfile.updatedAt {
            return remoteProfile
        }
        if let remoteTimestamp,
           remoteTimestamp == cachedProfile.updatedAt,
           cachedMatches(remoteProfile, cachedProfile: cachedProfile) {
            return remoteProfile
        }

        var profile = remoteProfile ?? UserProfile(
            id: pubkey,
            username: cachedProfile.username,
            followersCount: 0,
            followingCount: 0,
            postsCount: 0,
            avatarPattern: String(pubkey.prefix(6))
        )

        profile.username = cachedProfile.username
        profile.displayName = cachedProfile.displayName
        profile.avatarUrl = cachedProfile.avatarUrl
        profile.bannerUrl = cachedProfile.bannerUrl
        profile.bio = cachedProfile.bio
        profile.lud16 = cachedProfile.lud16
        return profile
    }

    private func cachedMatches(_ remoteProfile: UserProfile?, cachedProfile: CachedProfileMetadata) -> Bool {
        guard let remoteProfile else { return false }
        return remoteProfile.username == cachedProfile.username
            && remoteProfile.displayName == cachedProfile.displayName
            && remoteProfile.avatarUrl == cachedProfile.avatarUrl
            && remoteProfile.bannerUrl == cachedProfile.bannerUrl
            && remoteProfile.bio == cachedProfile.bio
            && remoteProfile.lud16 == cachedProfile.lud16
    }

    private static func loadCachedProfile(pubkey: String) -> CachedProfileMetadata? {
        if let data = UserDefaults.standard.data(forKey: cacheKey(pubkey, prefix: CacheKeys.currentPrefix)) {
            return try? JSONDecoder().decode(CachedProfileMetadata.self, from: data)
        }

        guard let legacyData = UserDefaults.standard.data(forKey: cacheKey(pubkey, prefix: CacheKeys.legacyPrefix)),
              let legacyProfile = try? JSONDecoder().decode(CachedProfileMetadata.self, from: legacyData) else {
            return nil
        }

        if let encodedLegacyProfile = try? JSONEncoder().encode(legacyProfile) {
            UserDefaults.standard.set(encodedLegacyProfile, forKey: cacheKey(pubkey, prefix: CacheKeys.currentPrefix))
        }
        return legacyProfile
    }

    private static func cacheKey(_ pubkey: String) -> String {
        cacheKey(pubkey, prefix: CacheKeys.currentPrefix)
    }

    private static func cacheKey(_ pubkey: String, prefix: String) -> String {
        "\(prefix).\(pubkey)"
    }

    private func deduplicated(_ pubkeys: [String]) -> [String] {
        var seen = Set<String>()
        return pubkeys.filter { seen.insert($0).inserted }
    }
}
