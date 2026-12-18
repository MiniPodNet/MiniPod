import Foundation

// MARK: - FeedService

final class FeedService {
    private let relayPool: RelayPool

    // Compiled once and reused – avoids per-call NSRegularExpression init overhead.
    private static let urlPattern: NSRegularExpression = {
        do {
            return try NSRegularExpression(pattern: "https?://[^\\s\"'<>]+", options: [])
        } catch {
            preconditionFailure("Invalid URL regex pattern: \(error)")
        }
    }()

    init(relayPool: RelayPool) {
        self.relayPool = relayPool
    }

    // MARK: - Fetch Feed

    /// Relays to scan for audio shared as ordinary notes (kind 1). On the busiest relays
    /// (Primal, Ditto) 500 notes cover about one minute, so a scan there costs the most data
    /// for the least audio. Measured 2026-11-09: these two carry about 5,000 notes a day, and
    /// every real audio note found in 24 hours was on them (and also on Primal and Ditto).
    static let audioNoteRelayHosts: Set<String> = ["nos.lol", "nostr.mom"]

    /// `audioNoteRelayHosts` that are connected, or nil (every relay) when none of them are,
    /// for example when the user has chosen their own relays.
    func audioNoteHosts() -> Set<String>? {
        // Configured, not just connected: at launch Global loads before relays finish
        // connecting, and queries wait for their relays.
        let available = relayPool.configuredHosts.intersection(Self.audioNoteRelayHosts)
        return available.isEmpty ? nil : available
    }

    func fetchGlobalFeed(limit: Int = 20, until: Int? = nil) async -> [AudioPost] {
        // Voice clips (kind 1222) come from every relay: there are few, so the query is small.
        var audioFilter = NostrFilter(kinds: [NostrKind.audioPost], limit: max(limit * 15, 300))
        audioFilter.until = until

        // Audio notes (kind 1 with an audio link) are rare among ordinary notes, so the scan is
        // wide but only runs on the quieter relays.
        var textFilter = NostrFilter(kinds: [NostrKind.textNote], limit: 500)
        textFilter.until = until

        // Return once most relays have answered (plus a short grace period, see RelayPool), or
        // after the timeout, instead of waiting for the slowest relay.
        let audioFilterNow = audioFilter, textFilterNow = textFilter   // fixed copies for the parallel queries
        async let audioEvents = relayPool.queryCoordinated(filters: [audioFilterNow], timeout: 3.0, eoseQuorum: 0.6)
        // Two small, targeted queries that answer in about a second, where finding the same
        // notes by scanning takes many: notes by people who have posted audio lately, on every
        // relay, and a text search for audio links on the one default relay that supports it.
        async let knownEvents = fetchKnownAudioAuthorNotes(until: until)
        async let searchedEvents = searchAudioNotes(until: until)
        // On the first page the cursor scan below covers the same notes, so this one-page scan
        // only runs for older pages (or when none of the quiet relays are in use).
        let noteHosts = audioNoteHosts()
        let needsPageScan = until != nil || noteHosts == nil
        async let textEvents: [NostrEvent] = needsPageScan
            ? relayPool.queryCoordinated(filters: [textFilterNow], timeout: 4.0, eoseQuorum: 0.8, hosts: noteHosts)
            : []

        // On the first page, also page back through the hours not yet scanned (see
        // scanRecentAudioNotes); one 500-note page reaches only an hour or two. It's only
        // waited for while there's little saved audio to show, or what's saved is hours old (the
        // feed would start on an old clip with the new ones behind "N new"); otherwise it runs
        // behind the feed and what it finds arrives as new posts.
        let saved = FeedCache.shared.archivedGlobal(until: nil, limit: 10)
        let isStale = saved.count < 10 || (saved.map(\.timestamp).max() ?? 0) < Int(Date().timeIntervalSince1970) - 6 * 3600
        async let scannedEvents: [NostrEvent] = until == nil
            ? scanRecentAudioNotesWaiting(upTo: isStale ? 2.5 : 0.05) : []

        var combined = await audioEvents
        combined.append(contentsOf: await textEvents.filter { extractAudioURL(from: $0) != nil })
        combined.append(contentsOf: await scannedEvents)
        combined.append(contentsOf: await knownEvents)
        combined.append(contentsOf: await searchedEvents)

        let sorted = deduplicated(combined).sorted { $0.created_at > $1.created_at }
        let fresh = filterPlayablePosts(sorted.compactMap { makeAudioPost(from: $0) }, limit: .max)

        // Merge with audio found earlier (scans and live updates), so a clip outside this
        // scan's reach still appears in its place by time.
        FeedCache.shared.archiveGlobal(fresh)
        // Rebuilt from the original note, so they follow the current title and link rules.
        let archived = FeedCache.shared.archivedGlobal(until: until, limit: limit * 3)
            .compactMap { $0.nostrEvent.flatMap { makeAudioPost(from: $0) } }
            .filter { isLikelyPlayable($0) }

        var seen = Set<String>()
        var merged: [AudioPost] = []
        for post in (fresh + archived).sorted(by: { $0.timestamp > $1.timestamp }) {
            guard seen.insert(post.id).inserted else { continue }
            merged.append(post)
            if merged.count == limit { break }
        }
        return merged
    }

    /// Recent notes with audio by people whose audio notes the app has found before.
    private func fetchKnownAudioAuthorNotes(until: Int?) async -> [NostrEvent] {
        let authors = FeedCache.shared.audioNoteAuthors(limit: 150)
        guard !authors.isEmpty else { return [] }
        var filter = NostrFilter(authors: authors, kinds: [NostrKind.textNote], limit: 300)
        filter.until = until
        filter.since = (until ?? Int(Date().timeIntervalSince1970)) - 3 * 24 * 3600
        let events = await relayPool.queryCoordinated(filters: [filter], timeout: 2.5, eoseQuorum: 0.6)
        return events.filter { extractAudioURL(from: $0) != nil }
    }

    /// The default relay that holds most notes and supports text search (NIP-50); the others reject the filter.
    private static let searchableHosts: Set<String> = ["relay.ditto.pub"]

    /// Hashtags audio notes are usually posted with.
    private static let audioHashtags = ["podcast", "podcasting", "audio", "audiobook", "radio", "music",
                                        "voice", "voicenote", "interview", "minipod", "minipicks"]

    private func searchAudioNotes(until: Int?) async -> [NostrEvent] {
        let hosts = relayPool.configuredHosts.intersection(Self.searchableHosts)
        guard !hosts.isEmpty else { return [] }
        let since = (until ?? Int(Date().timeIntervalSince1970)) - 3 * 24 * 3600
        var search = NostrFilter(kinds: [NostrKind.textNote], limit: 100, search: "mp3")
        search.until = until
        search.since = since
        var tagged = NostrFilter(kinds: [NostrKind.textNote], limit: 300)
        tagged.t = Self.audioHashtags
        tagged.until = until
        tagged.since = since
        // Separate queries: not every relay accepts a text search next to another filter.
        let searchNow = search, taggedNow = tagged   // fixed copies for the parallel queries
        async let found = relayPool.queryCoordinated(filters: [searchNow], timeout: 2.5, eoseQuorum: 1.0, hosts: hosts)
        async let byTag = relayPool.queryCoordinated(filters: [taggedNow], timeout: 2.5, eoseQuorum: 1.0, hosts: hosts)
        let events = await found + byTag
        return events.filter { extractAudioURL(from: $0) != nil }
    }

    // MARK: - Audio note scan
    //
    // Audio notes are a handful a day among thousands of ordinary notes, so a single page
    // can't find them. Like the per-relay "since" cursors in Amethyst and Damus, each relay's
    // scanned stretch is remembered: the first scan pages back up to 24 hours, and later ones
    // only cover the time since. Everything found goes into the archive, so it stays in Global.

    private static let scanWindow = 24 * 3600
    private static let scanPageLimit = 500
    private static let scanMaxPages = 16
    private static func scanCursorKey(_ host: String) -> String { "minipod.audioScan.\(host)" }

    /// Called with audio posts a scan found after the feed stopped waiting for it, so they can
    /// be offered behind the "new posts" pill. (They are archived either way.)
    var onLateAudioPosts: (([AudioPost]) -> Void)?

    /// Runs the scan, but returns what it has after `seconds`; the scan keeps going in the
    /// background so its cursor can still advance, and reports the rest through
    /// `onLateAudioPosts`.
    private func scanRecentAudioNotesWaiting(upTo seconds: TimeInterval) async -> [NostrEvent] {
        let scan = Task { await scanRecentAudioNotes() }
        // Not a task group: a group waits for all its children, so the time limit had no effect
        // and Global waited for the whole scan.
        let waited: [NostrEvent]? = await withCheckedContinuation { continuation in
            let once = OnceFlag()
            Task {
                let events = await scan.value
                if once.claim() { continuation.resume(returning: events) }
            }
            Task {
                try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                if once.claim() { continuation.resume(returning: nil) }
            }
        }
        if let waited { return waited }

        Task { [weak self] in
            guard let self else { return }
            let events = await scan.value
            let posts = self.filterPlayablePosts(events.compactMap { self.makeAudioPost(from: $0) }, limit: .max)
            guard !posts.isEmpty else { return }
            FeedCache.shared.archiveGlobal(posts)
            self.onLateAudioPosts?(posts)
        }
        return []
    }

    /// Audio notes from the stretch of each quiet relay not yet scanned. A relay's cursor only
    /// moves forward once its gap is fully scanned.
    func scanRecentAudioNotes() async -> [NostrEvent] {
        guard let hosts = audioNoteHosts() else { return [] }
        FeedCache.shared.prepareArchive()
        let now = Int(Date().timeIntervalSince1970)

        return await withTaskGroup(of: [NostrEvent].self) { group in
            for host in hosts {
                group.addTask { [weak self] in
                    guard let self else { return [] }
                    let scannedTo = UserDefaults.standard.integer(forKey: Self.scanCursorKey(host))
                    // Overlap the last scan by 10 minutes: relays receive notes late too.
                    let floor = max(scannedTo - 600, now - Self.scanWindow)
                    var until = now
                    var audio: [NostrEvent] = []
                    for _ in 0..<Self.scanMaxPages {
                        var filter = NostrFilter(kinds: [NostrKind.textNote], limit: Self.scanPageLimit)
                        filter.since = floor
                        filter.until = until
                        let page = await self.relayPool.queryCoordinated(
                            filters: [filter], timeout: 4.0, eoseQuorum: 1.0, hosts: [host]
                        )
                        audio.append(contentsOf: page.filter { self.extractAudioURL(from: $0) != nil })
                        guard let oldest = page.map(\.created_at).min() else {
                            // Nothing back. These relays carry hundreds of notes an hour, so
                            // for a long stretch that means a timeout or a rate limit, not "no
                            // notes": leave the cursor, and the next scan tries again.
                            if until - floor < 900 { UserDefaults.standard.set(now, forKey: Self.scanCursorKey(host)) }
                            return audio
                        }
                        guard oldest > floor else {
                            // Reached the end of the gap: remember it.
                            UserDefaults.standard.set(now, forKey: Self.scanCursorKey(host))
                            return audio
                        }
                        until = oldest - 1
                    }
                    // Out of pages: the newest stretch is covered, so the next scan starts here
                    // rather than re-reading the same thousands of notes on every launch.
                    UserDefaults.standard.set(now, forKey: Self.scanCursorKey(host))
                    return audio
                }
            }
            var all: [NostrEvent] = []
            for await events in group { all.append(contentsOf: events) }
            return all
        }
    }

    /// Whether AVPlayer is likely to play this post (checks the link and the declared format).
    /// Also re-checks saved posts against the current rules, so a video or stream cached by
    /// an older version doesn't come back from disk.
    func isLikelyPlayable(_ post: AudioPost, allowVideo: Bool = false) -> Bool {
        if let event = post.nostrEvent, mediaURL(from: event, allowVideo: allowVideo) == nil { return false }
        return isLikelyPlayableAudioURL(post.audioUrl, allowVideo: allowVideo)
    }

    func fetchMiniPicksFeed(limit: Int = 20, until: Int? = nil) async -> [AudioPost] {
        // When a MiniPicks owner is configured, show only their audio posts.
        if !MiniPicksConfig.ownerPubkey.isEmpty {
            return await fetchFollowingFeed(
                pubkeys: [MiniPicksConfig.ownerPubkey], limit: limit, until: until, allowVideo: false
            )
        }

        // No curator configured → algorithmic fallback (kind 1222 with a non-empty title).
        let pageSize = max(limit * 6, 60)
        var filter = NostrFilter(kinds: [NostrKind.audioPost], limit: pageSize)
        filter.until = until
        let events = await relayPool.queryCoordinated(filters: [filter])
        let sorted = deduplicated(events).sorted { $0.created_at > $1.created_at }
        let posts = sorted.compactMap { makeAudioPost(from: $0) }.filter { !$0.title.isEmpty }
        return filterPlayablePosts(posts, limit: limit)
    }

    /// Clips by these people. Their videos count too (played as sound): the listener chose them.
    func fetchFollowingFeed(
        pubkeys: [String], limit: Int = 20, until: Int? = nil, allowVideo: Bool = true
    ) async -> [AudioPost] {
        guard !pubkeys.isEmpty else { return [] }

        // Fetch kind 1222 and kind 1 text notes in parallel.
        var audioFilter = NostrFilter(kinds: [NostrKind.audioPost], limit: max(limit * 3, 60))
        audioFilter.authors = pubkeys
        audioFilter.until = until

        var textFilter = NostrFilter(kinds: [NostrKind.textNote], limit: max(limit * 8, 120))
        textFilter.authors = pubkeys
        textFilter.until = until

        let audioFilters = [audioFilter]
        let textFilters = [textFilter]
        // Feed loads wait for a quorum of relays' EOSE (~4 of 5) with a 4s fallback cap,
        // instead of cutting at 1.5s / 3-of-5. Per NIP-01 best practice the timeout is a
        // fallback, not the primary cut — this captures recent posts that slower relays
        // hold, which is the main cause of large time-gaps between consecutive feed posts.
        // Healthy relays EOSE in well under a second, so this stays fast in the common case.
        async let audioEvents = relayPool.queryCoordinated(filters: audioFilters, timeout: 4.0, eoseQuorum: 0.8)
        async let textEvents = relayPool.queryCoordinated(filters: textFilters, timeout: 4.0, eoseQuorum: 0.8)

        var combined = await audioEvents
        combined.append(contentsOf: await textEvents)

        let sorted = deduplicated(combined).sorted { $0.created_at > $1.created_at }
        let posts = sorted.compactMap { makeAudioPost(from: $0, allowVideo: allowVideo) }
        return filterPlayablePosts(posts, limit: limit, allowVideo: allowVideo)
    }

    // MARK: - Fetch Replies (kind 31338 voice comments that have audio URLs)

    /// Fetches audio replies (kind 31338) that reference any of the given parent event IDs.
    /// Returns `AudioPost` objects with `replyToId` populated from the root `#e` tag.
    func fetchReplies(for parentIds: [String], limit: Int = 40) async -> [AudioPost] {
        guard !parentIds.isEmpty else { return [] }
        // Chunk to avoid oversized filters
        var allEvents: [NostrEvent] = []
        for chunkStart in stride(from: 0, to: parentIds.count, by: 80) {
            let chunk = Array(parentIds[chunkStart..<min(chunkStart + 80, parentIds.count)])
            let filter = NostrFilter(kinds: [NostrKind.voiceComment], limit: limit, e: chunk)
            let events = await relayPool.queryCoordinated(filters: [filter])
            allEvents.append(contentsOf: events)
        }

        let sorted = deduplicated(allEvents).sorted { $0.created_at > $1.created_at }
        var posts: [AudioPost] = []
        for event in sorted {
            guard var post = makeAudioPost(from: event) else { continue }
            // Extract the root or reply-to event ID from the first "e" tag
            post.replyToId = event.tags.first { $0.count >= 2 && $0[0] == "e" }?[1]
            posts.append(post)
        }
        return filterPlayablePosts(posts, limit: limit)
    }

    func fetchUserPosts(pubkey: String, limit: Int = 30) async -> [AudioPost] {
        await fetchFollowingFeed(pubkeys: [pubkey], limit: limit)
    }

    // MARK: - Search (NIP-50)
    // Called from SearchViewModel which points its relayPool exclusively at
    // NIP-50 search relays (relay.nostr.band, search.nos.today).
    // Results come pre-filtered by the relay — no client-side content filter needed.

    func searchAudioPosts(query: String, limit: Int = 30) async -> [AudioPost] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return [] }

        // Voice clips and notes with audio (most audio on Nostr is posted as notes).
        let filter = NostrFilter(kinds: [NostrKind.audioPost, NostrKind.textNote], limit: 300, search: q)
        // 6s fallback (was 2.5s): healthy search relays EOSE in ~1s so the quorum cuts
        // early anyway, but a hard 2.5s cap silently truncated results on slow networks.
        let events = await relayPool.queryCoordinated(filters: [filter], timeout: 6.0)

        let posts = deduplicated(events)
            .sorted { $0.created_at > $1.created_at }
            .compactMap { makeAudioPost(from: $0) }
        return Array(posts.prefix(limit))
    }

    /// Client-side audio search against this service's relays. The main app relays
    /// don't support NIP-50 — and the dedicated search relays don't reliably index
    /// kind-1222 audio at all — so pull recent audio and match locally on
    /// title/description/author/tags. Mirrors the PWA's search fallback.
    func searchAudioPostsClientSide(query: String, limit: Int = 30) async -> [AudioPost] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return [] }

        let filter = NostrFilter(kinds: [NostrKind.audioPost], limit: 200)
        let events = await relayPool.queryCoordinated(filters: [filter], timeout: 5.0)

        let posts = deduplicated(events)
            .sorted { $0.created_at > $1.created_at }
            .compactMap { makeAudioPost(from: $0) }
            .filter { post in
                post.title.lowercased().contains(q)
                || post.description.lowercased().contains(q)
                || post.username.lowercased().contains(q)
                || post.tags.contains { $0.lowercased().contains(q) }
            }
        return Array(posts.prefix(limit))
    }

    /// Audio posts with a hashtag (#t). Every relay supports this, so it reaches the main relays.
    func searchAudioPostsByHashtag(_ tag: String, limit: Int = 40) async -> [AudioPost] {
        let t = tag.trimmingCharacters(in: CharacterSet(charactersIn: "# ")).lowercased()
        guard !t.isEmpty else { return [] }
        var filter = NostrFilter(kinds: [NostrKind.audioPost, NostrKind.textNote], limit: 300)
        filter.t = [t]
        let events = await relayPool.queryCoordinated(filters: [filter], timeout: 5.0, eoseQuorum: 0.8)
        let posts = deduplicated(events)
            .sorted { $0.created_at > $1.created_at }
            .compactMap { makeAudioPost(from: $0) }
        return Array(filterPlayablePosts(posts, limit: limit))
    }

    func fetchPostsByIds(_ ids: [String]) async -> [AudioPost] {
        let orderedIds = Array(NSOrderedSet(array: ids)) as? [String] ?? []
        guard !orderedIds.isEmpty else { return [] }

        var eventsById = [String: NostrEvent]()
        for chunkStart in stride(from: 0, to: orderedIds.count, by: 80) {
            let chunk = Array(orderedIds[chunkStart..<min(chunkStart + 80, orderedIds.count)])
            let filter = NostrFilter(ids: chunk, kinds: [NostrKind.audioPost, NostrKind.textNote], limit: chunk.count)
            let events = await relayPool.queryCoordinated(filters: [filter])
            for event in events {
                eventsById[event.id] = event
            }
        }

        return orderedIds.compactMap { id in
            guard let event = eventsById[id] else { return nil }
            return makeAudioPost(from: event, allowVideo: true)
        }
    }

    // MARK: - Playability Filter
    //
    // URL-heuristics only. No network probing. Feed loading used to fire an HTTP
    // HEAD request (plus a fallback ranged GET) per candidate post, which could
    // mean 200+ concurrent requests before the user sees anything. AVPlayer
    // handles unplayable URLs gracefully on its own — let it decide at play time.

    private func filterPlayablePosts(_ posts: [AudioPost], limit: Int, allowVideo: Bool = false) -> [AudioPost] {
        guard !posts.isEmpty else { return [] }
        let scanLimit = limit == .max ? posts.count : min(posts.count, max(limit * 12, 200))
        let candidates = Array(posts.prefix(scanLimit))
        let filtered = candidates.filter { isLikelyPlayableAudioURL($0.audioUrl, allowVideo: allowVideo) }
        return Array(filtered.prefix(limit))
    }

    private func isLikelyPlayableAudioURL(_ rawURL: String, allowVideo: Bool = false) -> Bool {
        let trimmed = rawURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed) else { return false }
        if isKnownUnsupported(url: url) { return false }
        if allowVideo, VideoFile.hasPlayableExtension(url) { return URLSafety.isPublicHTTPS(url) }
        if isClearlyNonAudio(url: url) { return false }
        if isAudioLike(url: url) { return true }
        // Optimistic for an unknown extension: let AVPlayer decide.
        return URLSafety.isPublicHTTPS(url)
    }

    // MARK: - Audio URL Extraction (from NativeHomeView.swift + useVoiceFeed.ts)

    func extractAudioURL(from event: NostrEvent) -> URL? {
        // WebM and Ogg (often with no file extension) can't be played by AVPlayer; only the
        // declared type gives them away. Queuing them made the feed skip clips unplayed.
        if Self.declaresUnsupportedAudio(event) { return nil }

        let media = MediaInfo(event: event)
        // A voice clip (kind 1222) is audio by definition. Any other note only counts when
        // it shows its link is audio: an audio file type, or an audio file extension.
        let isVoiceClip = event.kind == NostrKind.audioPost

        var candidates: [(value: String, explicitTag: Bool)] = []

        // 1. Tags with explicit URL/audio keys and imeta URL fragments
        for tag in event.tags {
            guard tag.count >= 2 else { continue }
            let key = tag[0].lowercased()
            if key == "url" || key == "audio" || key == "r" || key == "u" {
                candidates.append((tag[1], true))
            } else if key == "imeta" {
                for value in tag.dropFirst() {
                    if let extracted = firstURL(in: value) {
                        candidates.append((extracted, true))
                    }
                }
            }
        }

        // 2. Fallback: links in the text
        candidates.append(contentsOf: extractURLs(from: event.content).map { ($0, false) })

        for candidate in candidates {
            let trimmed = candidate.value.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, let url = URLSafety.publicHTTPS(trimmed) else { continue }

            switch media.kind(of: trimmed) {
            case .audio:
                return url
            case .visual:
                // A picture or video (declared type, or width × height). Most "audio"
                // found in Global before were videos played without their picture.
                continue
            case .unknown:
                if isAudioExtension(url) { return url }
                // NIP-A0: a voice clip's content is its audio link.
                if isVoiceClip, !isKnownUnsupported(url: url), !isClearlyNonAudio(url: url) {
                    return url
                }
            }
        }
        return nil
    }

    /// The link to play for a note: its audio, or with `allowVideo` the sound of its video.
    func mediaURL(from event: NostrEvent, allowVideo: Bool) -> URL? {
        if let audio = extractAudioURL(from: event) { return audio }
        return allowVideo ? extractVideoURL(from: event) : nil
    }

    /// A note's first video the app can play: a link with a video file extension, or one its
    /// `imeta` declares as video. Many apps post just the link, with no details at all.
    private func extractVideoURL(from event: NostrEvent) -> URL? {
        var links = event.tags.filter { $0.count >= 2 && $0[0].lowercased() == "imeta" }
            .flatMap { $0.dropFirst() }
            .filter { $0.hasPrefix("url ") }
            .map { String($0.dropFirst(4)) }
        links += event.tags.filter { $0.count >= 2 && $0[0].lowercased() == "url" }.map { $0[1] }
        links += extractURLs(from: event.content)
        for link in links {
            let trimmed = link.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let url = URLSafety.publicHTTPS(trimmed), !isKnownUnsupported(url: url) else { continue }
            if VideoFile.isVideo(link: trimmed, event: event) { return url }
        }
        return nil
    }

    /// What a note's metadata says about each of its links: the `imeta` entries (per link)
    /// and the note-wide `m` / `mime` tag, which apps use when there is one file.
    private struct MediaInfo {
        enum Kind { case audio, visual, unknown }

        private var perURL: [String: Kind] = [:]
        private var noteWide: Kind = .unknown

        init(event: NostrEvent) {
            var imetaKinds: [Kind] = []
            for tag in event.tags where tag.count >= 2 {
                let key = tag[0].lowercased()
                if key == "m" || key == "mime" {
                    noteWide = Self.kind(mime: tag[1], hasDimensions: false)
                } else if key == "imeta" {
                    var url: String?
                    var mime: String?
                    var hasDimensions = false
                    for entry in tag.dropFirst() {
                        if entry.hasPrefix("url ") { url = String(entry.dropFirst(4)).trimmingCharacters(in: .whitespaces) }
                        if entry.hasPrefix("m ") { mime = String(entry.dropFirst(2)) }
                        if entry.hasPrefix("dim ") { hasDimensions = true }
                    }
                    let kind = Self.kind(mime: mime, hasDimensions: hasDimensions)
                    imetaKinds.append(kind)
                    if let url { perURL[url] = kind }
                }
            }
            // One imeta and no per-link match still describes the note's single file.
            if noteWide == .unknown, imetaKinds.count == 1 { noteWide = imetaKinds[0] }
        }

        func kind(of url: String) -> Kind {
            if let known = perURL[url], known != .unknown { return known }
            return noteWide
        }

        private static func kind(mime: String?, hasDimensions: Bool) -> Kind {
            let type = mime?.lowercased().trimmingCharacters(in: .whitespaces) ?? ""
            if type.hasPrefix("video/") || type.hasPrefix("image/") || hasDimensions { return .visual }
            if type.hasPrefix("audio/") { return .audio }
            return .unknown
        }
    }

    private func isAudioExtension(_ url: URL) -> Bool {
        ["mp3", "m4a", "aac", "wav", "aif", "aiff", "caf", "mpga"].contains(url.pathExtension.lowercased())
    }

    func isAudioLike(url: URL) -> Bool {
        let ext = url.pathExtension.lowercased()
        let audioExtensions = [
            // Formats AVPlayer handles reliably as audio.
            // .mp4 is intentionally excluded — it's ambiguous (video or audio container).
            // Events with .mp4 URLs rely on the MIME tag check above or AVPlayer auto-skip.
            // .m3u8 is left out: on Nostr these are live TV streams, which never end.
            "mp3", "m4a", "aac", "wav", "aif", "aiff", "caf"
        ]
        if audioExtensions.contains(ext) { return true }

        let host = url.host?.lowercased() ?? ""
        // Blossom URLs frequently omit extensions but still host playable audio.
        if host.contains("blossom"), !isKnownUnsupported(url: url) { return true }

        return false
    }

    /// True when the event's `m`/`mime` tag or an `imeta` `m` entry names a container AVPlayer
    /// can't play (WebM, Ogg, FLAC).
    static func declaresUnsupportedAudio(_ event: NostrEvent) -> Bool {
        var mimes: [String] = []
        for tag in event.tags where tag.count >= 2 {
            let key = tag[0].lowercased()
            if key == "m" || key == "mime" {
                mimes.append(tag[1])
            } else if key == "imeta" {
                for entry in tag.dropFirst() where entry.lowercased().hasPrefix("m ") {
                    mimes.append(String(entry.dropFirst(2)))
                }
            }
        }
        return mimes.contains { mime in
            let type = mime.lowercased().split(separator: ";").first.map(String.init)?
                .trimmingCharacters(in: .whitespaces) ?? ""
            return ["audio/webm", "video/webm", "audio/ogg", "application/ogg", "audio/flac", "audio/x-flac"].contains(type)
        }
    }

    private func isKnownUnsupported(url: URL) -> Bool {
        let ext = url.pathExtension.lowercased()
        // Common formats that frequently fail in AVPlayer.
        return ["webm", "weba", "ogg", "oga", "opus", "flac"].contains(ext)
    }

    private func isClearlyNonAudio(url: URL) -> Bool {
        let ext = url.pathExtension.lowercased()
        guard !ext.isEmpty else { return false }
        let nonAudioExtensions = [
            "jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "heic", "heif",
            "pdf", "txt", "json", "html", "htm", "css", "js", "md",
            "mov", "mkv", "avi", "m3u8"
        ]
        return nonAudioExtensions.contains(ext)
    }

    // MARK: - URL Extraction Helpers (use static compiled pattern)

    private func extractURLs(from text: String) -> [String] {
        guard !text.isEmpty else { return [] }
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        return Self.urlPattern.matches(in: text, options: [], range: range).compactMap {
            Range($0.range, in: text).map { String(text[$0]) }
        }
    }

    private func firstURL(in text: String) -> String? {
        guard !text.isEmpty else { return nil }
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        guard let match = Self.urlPattern.firstMatch(in: text, options: [], range: range),
              let matchRange = Range(match.range, in: text) else { return nil }
        return String(text[matchRange])
    }

    // MARK: - Duration from Tags

    private func extractDuration(from event: NostrEvent) -> Int {
        for tag in event.tags {
            if tag.count >= 2, tag[0].trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == "duration" {
                if let seconds = AudioLength.seconds(tag[1]) { return seconds }
            }
        }
        return 0
    }

    // MARK: - Title from Tags

    private func extractTitle(from event: NostrEvent) -> String? {
        if let taggedTitle = extractFirstTagValue(from: event, keys: ["title", "name", "subject"]) {
            return taggedTitle
        }
        if let imetaTitle = extractFirstImetaValue(from: event, keys: ["title", "name"]) {
            return imetaTitle
        }

        let content = extractContentMetadata(from: event)
        return content.title
    }

    // MARK: - Description from Tags

    private func extractDescription(from event: NostrEvent) -> String? {
        if let taggedDescription = extractFirstTagValue(from: event, keys: ["summary", "description", "desc", "alt"]) {
            return taggedDescription
        }
        if let imetaDescription = extractFirstImetaValue(from: event, keys: ["summary", "description", "desc", "alt"]) {
            return imetaDescription
        }

        let content = extractContentMetadata(from: event)
        if let contentDescription = content.description {
            return contentDescription
        }

        // Some events put title in tags and extra text in content.
        if let taggedTitle = extractFirstTagValue(from: event, keys: ["title", "name", "subject"]),
           let contentTitle = content.title,
           !equalsNormalized(taggedTitle, contentTitle) {
            return contentTitle
        }

        return nil
    }

    // MARK: - Topic Tags

    private func extractTopicTags(from event: NostrEvent) -> [String] {
        var seen = Set<String>()
        var tags: [String] = []

        for tag in event.tags {
            guard tag.count >= 2 else { continue }
            let key = tag[0].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard key == "t" else { continue }
            let trimmed = tag[1].trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { continue }
            let dedupeKey = trimmed.lowercased()
            guard seen.insert(dedupeKey).inserted else { continue }
            tags.append(trimmed)
        }

        return tags
    }

    private func extractFirstTagValue(from event: NostrEvent, keys: Set<String>) -> String? {
        for tag in event.tags {
            guard tag.count >= 2 else { continue }
            let key = tag[0].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard keys.contains(key) else { continue }
            let value = tag[1].trimmingCharacters(in: .whitespacesAndNewlines)
            if !value.isEmpty { return value }
        }
        return nil
    }

    private func extractFirstImetaValue(from event: NostrEvent, keys: Set<String>) -> String? {
        for tag in event.tags {
            guard let first = tag.first?.lowercased(), first == "imeta" else { continue }
            for rawEntry in tag.dropFirst() {
                let entry = rawEntry.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !entry.isEmpty else { continue }
                let lower = entry.lowercased()

                for key in keys {
                    let prefix = "\(key) "
                    guard lower.hasPrefix(prefix) else { continue }
                    let value = String(entry.dropFirst(prefix.count))
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    if !value.isEmpty { return value }
                }
            }
        }
        return nil
    }

    private struct ContentMetadata {
        let title: String?
        let description: String?
    }

    private func extractContentMetadata(from event: NostrEvent) -> ContentMetadata {
        let trimmed = event.content.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return ContentMetadata(title: nil, description: nil) }

        // Structured JSON content support.
        if let data = trimmed.data(using: .utf8),
           let anyObject = try? JSONSerialization.jsonObject(with: data),
           let object = anyObject as? [String: Any] {
            let jsonTitle = extractString(from: object, keys: ["title", "name", "subject"])
            let jsonDescription = extractString(from: object, keys: ["summary", "description", "desc", "alt", "text", "content", "body", "caption"])
            if jsonTitle != nil || jsonDescription != nil {
                return ContentMetadata(title: jsonTitle, description: jsonDescription)
            }
        }

        // Mentions (nostr:npub…, nostr:nprofile…, nostr:note…) are long codes, not words: a title
        // made of one is unreadable.
        let withoutMentions = stripURLs(from: trimmed).replacingOccurrences(
            of: #"nostr:[a-z0-9]+"#, with: "", options: [.regularExpression, .caseInsensitive]
        ).replacingOccurrences(of: #"[ \t]{2,}"#, with: " ", options: .regularExpression)
        let textOnly = withoutMentions.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !textOnly.isEmpty else { return ContentMetadata(title: nil, description: nil) }

        let lines = textOnly
            .components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }

        guard !lines.isEmpty else { return ContentMetadata(title: nil, description: nil) }
        if lines.count == 1 {
            return ContentMetadata(title: lines[0], description: nil)
        }

        let description = lines.dropFirst().joined(separator: " ")
        return ContentMetadata(
            title: lines[0],
            description: description.isEmpty ? nil : description
        )
    }

    private func extractString(from json: [String: Any], keys: [String]) -> String? {
        let lowercaseKeys = Set(keys.map { $0.lowercased() })
        for (key, value) in json {
            guard lowercaseKeys.contains(key.lowercased()), let str = value as? String else { continue }
            let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        return nil
    }

    private func stripURLs(from text: String) -> String {
        let mutable = NSMutableString(string: text)
        let fullRange = NSRange(location: 0, length: mutable.length)
        Self.urlPattern.replaceMatches(in: mutable, options: [], range: fullRange, withTemplate: "")
        return String(mutable)
    }

    private func equalsNormalized(_ lhs: String, _ rhs: String) -> Bool {
        lhs.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ==
        rhs.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    // MARK: - Make AudioPost

    func makeAudioPost(from event: NostrEvent, allowVideo: Bool = false) -> AudioPost? {
        guard let audioURL = mediaURL(from: event, allowVideo: allowVideo) else { return nil }

        return AudioPost(
            id: event.id,
            pubkey: event.pubkey,
            username: NostrName.shortNpub(event.pubkey),
            avatarUrl: nil,
            avatarPattern: String(event.pubkey.prefix(6)),
            title: extractTitle(from: event) ?? "",
            description: extractDescription(from: event) ?? "",
            tags: extractTopicTags(from: event),
            audioUrl: audioURL.absoluteString,
            duration: extractDuration(from: event),
            waveformData: WaveformGenerator.generate(from: event.pubkey),
            timestamp: event.created_at,
            likes: 0,
            zaps: 0,
            reposts: 0,
            commentsCount: 0,
            isLiked: false,
            isBookmarked: false,
            isZapped: false,
            isReposted: false,
            nostrEvent: event
        )
    }

    private func deduplicated(_ events: [NostrEvent]) -> [NostrEvent] {
        var seen = Set<String>()
        var unique = [NostrEvent]()
        for event in events {
            if seen.insert(event.id).inserted {
                unique.append(event)
            }
        }
        return unique
    }
}

/// Videos the app can play the sound of.
enum VideoFile {
    static func hasPlayableExtension(_ url: URL) -> Bool {
        ["mp4", "m4v", "mov"].contains(url.pathExtension.lowercased())
    }

    /// By the note's declared type for this link, else by the link's file extension.
    static func isVideo(link: String, event: NostrEvent?) -> Bool {
        let imeta = event?.tags.first { tag in
            tag.first?.lowercased() == "imeta" && tag.contains {
                $0.hasPrefix("url ") && $0.dropFirst(4).trimmingCharacters(in: .whitespaces) == link
            }
        }
        if let mime = imeta?.first(where: { $0.hasPrefix("m ") })?.dropFirst(2).lowercased() {
            return ["video/mp4", "video/quicktime", "video/x-m4v"].contains { mime.hasPrefix($0) }
        }
        return URL(string: link).map(hasPlayableExtension) ?? false
    }
}

/// Lets exactly one of several callers go ahead.
private final class OnceFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var claimed = false

    func claim() -> Bool {
        lock.lock(); defer { lock.unlock() }
        if claimed { return false }
        claimed = true
        return true
    }
}
