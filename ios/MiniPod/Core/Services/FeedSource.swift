import Foundation

// MARK: - FeedSource

protocol FeedSource: AnyObject {
    var onPendingPostsChanged: ((Int) -> Void)? { get set }

    func fetchPosts(selection: FeedSelection, limit: Int, until: Int?) async -> [AudioPost]
    func loadCachedPosts(selection: FeedSelection) async -> [AudioPost]
    func saveCachedPosts(_ posts: [AudioPost], selection: FeedSelection)

    func startPendingUpdates(selection: FeedSelection, since: Int?) async
    func stopPendingUpdates()
    func consumePendingPosts(existingIds: Set<String>) -> [AudioPost]
    /// The posts waiting behind the "new posts" pill, without taking them.
    func peekPendingPosts() -> [AudioPost]
    /// Adds posts found by a fetch to the ones waiting behind the "new posts" pill.
    func addPendingPosts(_ posts: [AudioPost])

    func playbackURL(for post: AudioPost, pinned: Bool) async throws -> URL
    func streamCandidates(for post: AudioPost) async -> [URL]
    func pinPlaybackWindow(_ posts: [AudioPost]) async
    func prefetch(_ post: AudioPost)

    /// The user's current bookmark list, or nil if it couldn't be confirmed.
    func fetchBookmarks(pubkey: String) async -> BookmarkSnapshot?
    func fetchProfileUpdates(pubkeys: [String]) async -> [FeedSourceProfileUpdate]
}

/// A kind-10003 list. All tags and the content are kept, because other clients store links,
/// topics and encrypted private bookmarks here, and publishing replaces the whole list.
struct BookmarkSnapshot {
    var tags: [[String]] = []
    var content: String = ""

    var eventIds: Set<String> {
        Set(tags.compactMap { $0.first == "e" ? $0[safe: 1] : nil })
    }
}

struct FeedSourceProfileUpdate {
    let pubkey: String
    let name: String
    let avatarURL: String?
    let lightningAddress: String?
}

// MARK: - NostrFeedSource

final class NostrFeedSource: FeedSource {
    var onPendingPostsChanged: ((Int) -> Void)?

    private let feedService: FeedService
    private let relayPool: RelayPool
    private let keyManager: KeyManager
    private let contactList: ContactListManager
    private let resolver: BlossomResolver

    private let pendingQueue = DispatchQueue(label: "net.minipod.feedsource.pending", qos: .userInitiated)
    private var pendingById: [String: AudioPost] = [:]
    private var pendingSubscriptionIds: [String] = []
    private var pendingSince: Int?
    private var pendingIncludesGlobal = false
    private var pendingVideoAuthors: Set<String> = []

    init(
        feedService: FeedService,
        relayPool: RelayPool,
        keyManager: KeyManager,
        contactList: ContactListManager,
        resolver: BlossomResolver
    ) {
        self.feedService = feedService
        self.relayPool = relayPool
        self.keyManager = keyManager
        self.contactList = contactList
        self.resolver = resolver
        feedService.onLateAudioPosts = { [weak self] posts in
            DispatchQueue.main.async {
                // Only offer them while Global is the feed on screen.
                guard let self, self.pendingIncludesGlobal else { return }
                let since = self.pendingSince ?? 0
                self.addPendingPosts(posts.filter { $0.timestamp > since })
            }
        }
    }

    // MARK: - Feed Loading

    func fetchPosts(selection: FeedSelection, limit: Int, until: Int? = nil) async -> [AudioPost] {
        let activeFilters = Array(selection.activeFilters).sorted { $0.rawValue < $1.rawValue }
        guard !activeFilters.isEmpty else { return [] }

        if activeFilters.count == 1 {
            let filter = activeFilters[0]
            let posts = await fetchPosts(for: filter, limit: limit, until: until)
            return await injectRepliesIfNeeded(posts, filter: filter, selection: selection)
        }

        // Each feed's page reaches back a different distance. A mix only goes as far as the
        // shallowest of them: the next page starts from the oldest clip shown, so showing the
        // deepest feed's oldest clips now would skip the other feeds' clips in between.
        var collected: [[AudioPost]] = []
        var count = 0
        var cursor = until
        for _ in 0..<3 {
            let pageEnd = cursor
            let buckets: [[AudioPost]] = await withTaskGroup(of: [AudioPost].self) { group in
                for filter in activeFilters {
                    group.addTask { [weak self] in
                        guard let self else { return [] }
                        let posts = await self.fetchPosts(for: filter, limit: limit, until: pageEnd)
                        return await self.injectRepliesIfNeeded(posts, filter: filter, selection: selection)
                    }
                }

                var results: [[AudioPost]] = []
                for await bucket in group { results.append(bucket) }
                return results
            }
            guard let cutoff = buckets.compactMap({ $0.map(\.timestamp).min() }).max() else { break }
            let page = buckets.map { $0.filter { $0.timestamp >= cutoff } }
            collected += page
            count += page.reduce(0) { $0 + $1.count }
            if count >= limit / 2 { break }
            cursor = cutoff - 1
        }
        return mergeNewestFirst(collected)
    }

    func loadCachedPosts(selection: FeedSelection) async -> [AudioPost] {
        let filters = Array(selection.activeFilters)
        if filters.count == 1 {
            // A curator-backed MiniPicks must never serve stale disk cache (e.g. random
            // audio cached back when MiniPicks was the algorithmic default) — it's fetched
            // fresh from the curator's list instead.
            if filters[0] == .miniPicks, !MiniPicksConfig.ownerPubkey.isEmpty { return [] }
            return await savedPosts(for: filters[0])
        }

        var buckets: [[AudioPost]] = []
        for filter in filters.sorted(by: { $0.rawValue < $1.rawValue }) {
            if filter == .miniPicks, !MiniPicksConfig.ownerPubkey.isEmpty { continue }
            let cached = await savedPosts(for: filter)
            if !cached.isEmpty { buckets.append(cached) }
        }
        return mergeNewestFirst(buckets)
    }

    /// A feed's saved posts. Global also uses its archive, so it always has clips to show at
    /// once, however long ago it was last opened.
    private func savedPosts(for filter: FeedFilter) async -> [AudioPost] {
        var posts = await FeedCache.shared.load(for: filter)
        if filter == .global {
            let known = Set(posts.map(\.id))
            posts += FeedCache.shared.archivedGlobal(until: nil, limit: 40).filter { !known.contains($0.id) }
            posts.sort { $0.timestamp > $1.timestamp }
        }
        let allowVideo = filter == .following || filter == .custom
        return posts.map { refreshed($0, allowVideo: allowVideo) }
            .filter { feedService.isLikelyPlayable($0, allowVideo: allowVideo) }
    }

    /// A saved post rebuilt from its original note under the current rules (title, audio
    /// link), keeping the profile name and picture already loaded for it.
    private func refreshed(_ post: AudioPost, allowVideo: Bool) -> AudioPost {
        guard let event = post.nostrEvent,
              var rebuilt = feedService.makeAudioPost(from: event, allowVideo: allowVideo) else { return post }
        rebuilt.username = post.username
        rebuilt.avatarUrl = post.avatarUrl
        rebuilt.replyToId = post.replyToId
        return rebuilt
    }

    func saveCachedPosts(_ posts: [AudioPost], selection: FeedSelection) {
        // A mix belongs to none of its feeds: saving it under each put old MiniPicks in Global.
        guard selection.activeFilters.count == 1, let filter = selection.activeFilters.first else { return }
        FeedCache.shared.save(posts: posts.filter { $0.replyToId == nil }, for: filter)
    }

    private func fetchPosts(for filter: FeedFilter, limit: Int, until: Int?) async -> [AudioPost] {
        switch filter {
        case .global:
            return await feedService.fetchGlobalFeed(limit: limit, until: until)

        case .miniPicks:
            return await feedService.fetchMiniPicksFeed(limit: limit, until: until)

        case .following:
            guard keyManager.isLoggedIn else { return [] }
            let pubkeys: [String] = contactList.followedPubkeys.isEmpty
                ? await fetchFollowingPubkeys(for: keyManager.publicKeyHex)
                : Array(contactList.followedPubkeys)
            guard !pubkeys.isEmpty else { return [] }
            return await feedService.fetchFollowingFeed(pubkeys: pubkeys, limit: limit, until: until)

        case .custom:
            // Curated single-channel feed: this user's audio posts.
            guard !CustomFeedConfig.authorPubkeys.isEmpty else { return [] }
            return await feedService.fetchFollowingFeed(
                pubkeys: CustomFeedConfig.authorPubkeys, limit: limit, until: until
            )
        }
    }

    private func injectRepliesIfNeeded(
        _ posts: [AudioPost],
        filter: FeedFilter,
        selection: FeedSelection
    ) async -> [AudioPost] {
        guard selection.repliesOn(filter), !posts.isEmpty else { return posts }

        let parentIds = posts.map { $0.id }
        let replies = await feedService.fetchReplies(for: parentIds, limit: posts.count * 2)
        guard !replies.isEmpty else { return posts }

        var all = posts
        all.append(contentsOf: replies)
        return all.sorted { $0.timestamp > $1.timestamp }
    }

    private func fetchFollowingPubkeys(for pubkey: String) async -> [String] {
        let filter = NostrFilter(authors: [pubkey], kinds: [NostrKind.contactList], limit: 1)
        let events = await relayPool.queryCoordinated(filters: [filter])
        guard let latest = events.max(by: { $0.created_at < $1.created_at }) else { return [] }
        return latest.tags.compactMap { tag -> String? in
            guard tag.count >= 2, tag[0] == "p" else { return nil }
            let pk = tag[1].trimmingCharacters(in: .whitespacesAndNewlines)
            return pk.isEmpty ? nil : pk
        }
    }

    private func mergeNewestFirst(_ buckets: [[AudioPost]]) -> [AudioPost] {
        var seen = Set<String>()
        var flattened: [AudioPost] = []
        for bucket in buckets {
            flattened.append(contentsOf: bucket)
        }

        var merged: [AudioPost] = []
        for post in flattened.sorted(by: { $0.timestamp > $1.timestamp }) {
            guard seen.insert(post.id).inserted else { continue }
            merged.append(post)
        }
        return merged
    }

    // MARK: - Pending New Posts

    func startPendingUpdates(selection: FeedSelection, since: Int?) async {
        stopPendingUpdates()
        pendingSince = since

        pendingIncludesGlobal = selection.activeFilters.contains(.global)

        pendingVideoAuthors = await videoAuthors(selection: selection)

        let filters = await liveFilters(selection: selection, since: since)
        if !filters.isEmpty {
            let subId = "feed-live-\(UUID().uuidString.prefix(8))"
            pendingSubscriptionIds.append(subId)
            relayPool.subscribe(id: subId, filters: filters) { [weak self] event in
                self?.handlePendingEvent(event)
            }
        }

        // Global also listens for audio shared as ordinary notes, which is most audio on
        // Nostr. Every note is checked for an audio link, so this runs only on the quieter
        // relays (see FeedService.audioNoteRelayHosts); on the busiest ones it would be a
        // firehose of hundreds of notes a minute.
        if pendingIncludesGlobal, let hosts = feedService.audioNoteHosts() {
            // Also catches up on notes since the newest post shown (at most 6 hours back),
            // like the "since" cursors Damus and Amethyst keep per relay.
            let now = Int(Date().timeIntervalSince1970)
            var notes = NostrFilter(kinds: [NostrKind.textNote], since: max(since ?? now, now - 6 * 3600))
            notes.limit = 500
            let subId = "feed-live-notes-\(UUID().uuidString.prefix(8))"
            pendingSubscriptionIds.append(subId)
            relayPool.subscribe(id: subId, filters: [notes], hosts: hosts) { [weak self] event in
                self?.handlePendingEvent(event)
            }
        }
    }

    /// The people whose videos play in this selection (see FeedService.fetchFollowingFeed).
    private func videoAuthors(selection: FeedSelection) async -> Set<String> {
        var authors = Set<String>()
        if selection.activeFilters.contains(.custom) { authors.formUnion(CustomFeedConfig.authorPubkeys) }
        if selection.activeFilters.contains(.following), keyManager.isLoggedIn {
            authors.formUnion(contactList.followedPubkeys.isEmpty
                ? Set(await fetchFollowingPubkeys(for: keyManager.publicKeyHex))
                : contactList.followedPubkeys)
        }
        return authors
    }

    func stopPendingUpdates() {
        for subId in pendingSubscriptionIds {
            relayPool.unsubscribe(subId)
        }
        pendingSubscriptionIds = []
        pendingIncludesGlobal = false
        pendingQueue.async { [weak self] in
            guard let self else { return }
            self.pendingById.removeAll()
            DispatchQueue.main.async { self.onPendingPostsChanged?(0) }
        }
    }

    func consumePendingPosts(existingIds: Set<String>) -> [AudioPost] {
        var consumed: [AudioPost] = []
        pendingQueue.sync {
            consumed = pendingById.values
                .filter { !existingIds.contains($0.id) }
                .sorted { $0.timestamp > $1.timestamp }
            pendingById.removeAll()
        }
        DispatchQueue.main.async { [weak self] in self?.onPendingPostsChanged?(0) }
        return consumed
    }

    func peekPendingPosts() -> [AudioPost] {
        pendingQueue.sync { Array(pendingById.values) }
    }

    func addPendingPosts(_ posts: [AudioPost]) {
        guard !posts.isEmpty else { return }
        pendingQueue.async { [weak self] in
            guard let self else { return }
            for post in posts { self.pendingById[post.id] = post }
            let count = self.pendingById.count
            DispatchQueue.main.async { self.onPendingPostsChanged?(count) }
        }
    }

    private func handlePendingEvent(_ event: NostrEvent) {
        // Videos only from people the listener chose; Global's notes come from everyone.
        let allowVideo = pendingVideoAuthors.contains(event.pubkey)
        guard let post = feedService.makeAudioPost(from: event, allowVideo: allowVideo),
              feedService.isLikelyPlayable(post, allowVideo: allowVideo) else { return }
        if pendingIncludesGlobal, feedService.extractAudioURL(from: event) != nil { FeedCache.shared.archiveGlobal([post]) }
        if let since = pendingSince, post.timestamp <= since { return }

        pendingQueue.async { [weak self] in
            guard let self else { return }
            self.pendingById[post.id] = post
            let count = self.pendingById.count
            DispatchQueue.main.async { self.onPendingPostsChanged?(count) }
        }
    }

    private func liveFilters(selection: FeedSelection, since: Int?) async -> [NostrFilter] {
        var filters: [NostrFilter] = []
        for filter in selection.activeFilters {
            switch filter {
            case .global:
                // Live updates for Global: subscribe to audio posts (kind 1222) only.
                // Subscribing to ALL kind-1 text notes network-wide (authors: nil) is a
                // firehose — kind 1 is the highest-volume event type on Nostr — and nearly
                // all of it is discarded after the audio-URL filter. The one-shot feed
                // backfill still scans text notes; this only trims the live stream.
                var globalAudio = NostrFilter(kinds: [NostrKind.audioPost], since: since)
                globalAudio.limit = 100
                filters.append(globalAudio)

            case .following:
                guard keyManager.isLoggedIn else { continue }
                let pubkeys: [String] = contactList.followedPubkeys.isEmpty
                    ? await fetchFollowingPubkeys(for: keyManager.publicKeyHex)
                    : Array(contactList.followedPubkeys)
                guard !pubkeys.isEmpty else { continue }
                filters.append(contentsOf: audioAndTextFilters(authors: pubkeys, since: since))

            case .miniPicks:
                if !MiniPicksConfig.ownerPubkey.isEmpty {
                    filters.append(contentsOf: audioAndTextFilters(authors: [MiniPicksConfig.ownerPubkey], since: since))
                } else {
                    var audio = NostrFilter(kinds: [NostrKind.audioPost], since: since)
                    audio.limit = 50
                    filters.append(audio)
                }

            case .custom:
                guard !CustomFeedConfig.authorPubkeys.isEmpty else { continue }
                filters.append(contentsOf: audioAndTextFilters(authors: CustomFeedConfig.authorPubkeys, since: since))
            }
        }
        return filters
    }

    private func audioAndTextFilters(authors: [String]?, since: Int?) -> [NostrFilter] {
        var audio = NostrFilter(kinds: [NostrKind.audioPost], since: since, limit: 100)
        var text = NostrFilter(kinds: [NostrKind.textNote], since: since, limit: 150)
        audio.authors = authors
        text.authors = authors
        return [audio, text]
    }

    // MARK: - Playback URLs

    func playbackURL(for post: AudioPost, pinned: Bool) async throws -> URL {
        try await resolver.playbackURL(for: post, pinned: pinned)
    }

    func streamCandidates(for post: AudioPost) async -> [URL] {
        await resolver.streamCandidates(for: post)
    }

    func pinPlaybackWindow(_ posts: [AudioPost]) async {
        await resolver.pin(posts: posts)
    }

    func prefetch(_ post: AudioPost) {
        Task { await resolver.prefetch(post) }
    }

    // MARK: - Bookmarks

    func fetchBookmarks(pubkey: String) async -> BookmarkSnapshot? {
        let filter = NostrFilter(authors: [pubkey], kinds: [NostrKind.bookmarkList], limit: 1)
        let query = await relayPool.queryWithStatus(filters: [filter], timeout: 5.0, eoseQuorum: 0.8)
        guard let latest = query.events.max(by: { $0.created_at < $1.created_at }) else {
            return query.isComplete ? BookmarkSnapshot() : nil
        }
        return BookmarkSnapshot(tags: latest.tags, content: latest.content)
    }

    func fetchProfileUpdates(pubkeys: [String]) async -> [FeedSourceProfileUpdate] {
        let uniquePubkeys = Array(Set(pubkeys))
        guard !uniquePubkeys.isEmpty else { return [] }

        var latestByPubkey = [String: NostrEvent]()
        for chunkStart in stride(from: 0, to: uniquePubkeys.count, by: 80) {
            let chunk = Array(uniquePubkeys[chunkStart..<min(chunkStart + 80, uniquePubkeys.count)])
            let filter = NostrFilter(authors: chunk, kinds: [NostrKind.metadata], limit: chunk.count * 2)
            let events = await relayPool.queryCoordinated(filters: [filter], timeout: 2.0)
            for event in events {
                if let current = latestByPubkey[event.pubkey] {
                    if event.created_at > current.created_at { latestByPubkey[event.pubkey] = event }
                } else {
                    latestByPubkey[event.pubkey] = event
                }
            }
        }

        var updates: [FeedSourceProfileUpdate] = []
        for (pubkey, event) in latestByPubkey {
            guard let data = event.content.data(using: .utf8),
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { continue }
            let name = NostrName.display(from: json, pubkey: pubkey)
            updates.append(
                FeedSourceProfileUpdate(
                    pubkey: pubkey,
                    name: name,
                    avatarURL: json["picture"] as? String,
                    lightningAddress: json["lud16"] as? String
                )
            )
        }
        return updates
    }
}
