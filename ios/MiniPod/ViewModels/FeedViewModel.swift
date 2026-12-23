import SwiftUI
import Combine
import UIKit
import os

/// Clips already listened to, in any feed. They never play by themselves again.
/// (The stored keys still say "minipicks", which is where this started.)
private final class ListenHistory {
    static let shared = ListenHistory()

    private let listenedIdsKey = "net.minipod.minipicks.listened.ids.v1"
    private let listenedURLsKey = "net.minipod.minipicks.listened.urls.v1"
    private let maxEntries = 5_000

    private init() {}

    // In-memory mirror of the persisted maps. contains() runs in tight loops — the MiniPicks
    // page scan and every auto-advance — so bridging the full dictionary out of UserDefaults
    // per call was a real hot spot. The maps load once and write through on markListened.
    private let lock = NSLock()
    private var idsCache: [String: TimeInterval]?
    private var urlsCache: [String: TimeInterval]?

    func contains(_ post: AudioPost) -> Bool {
        lock.lock(); defer { lock.unlock() }
        if listenedIds()[post.id] != nil { return true }
        guard let key = normalizedAudioURLKey(post.audioUrl) else { return false }
        return listenedURLs()[key] != nil
    }

    func markListened(_ post: AudioPost) {
        let now = Date().timeIntervalSince1970
        lock.lock(); defer { lock.unlock() }
        var ids = listenedIds()
        ids[post.id] = now
        prune(&ids)
        idsCache = ids
        UserDefaults.standard.set(ids, forKey: listenedIdsKey)

        guard let key = normalizedAudioURLKey(post.audioUrl) else { return }
        var urls = listenedURLs()
        urls[key] = now
        prune(&urls)
        urlsCache = urls
        UserDefaults.standard.set(urls, forKey: listenedURLsKey)
    }

    /// Caller must hold `lock`.
    private func listenedIds() -> [String: TimeInterval] {
        if let idsCache { return idsCache }
        let loaded = UserDefaults.standard.dictionary(forKey: listenedIdsKey) as? [String: TimeInterval] ?? [:]
        idsCache = loaded
        return loaded
    }

    /// Caller must hold `lock`.
    private func listenedURLs() -> [String: TimeInterval] {
        if let urlsCache { return urlsCache }
        let loaded = UserDefaults.standard.dictionary(forKey: listenedURLsKey) as? [String: TimeInterval] ?? [:]
        urlsCache = loaded
        return loaded
    }

    private func prune(_ values: inout [String: TimeInterval]) {
        guard values.count > maxEntries else { return }
        let keep = values.sorted { $0.value > $1.value }.prefix(maxEntries)
        values = Dictionary(uniqueKeysWithValues: keep.map { ($0.key, $0.value) })
    }

    private func normalizedAudioURLKey(_ rawURL: String) -> String? {
        guard let components = URLComponents(string: rawURL.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased() else { return nil }

        var normalized = URLComponents()
        normalized.scheme = scheme
        normalized.host = host
        normalized.path = components.percentEncodedPath
        normalized.percentEncodedQuery = components.percentEncodedQuery
        return normalized.string
    }
}

// MARK: - FeedViewModel

final class FeedViewModel: ObservableObject {
    private let log = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "net.minipod.ios",
        category: "FeedPlayback"
    )

    enum FeedStatus {
        case idle, loading, loaded, loadingMore, empty, failed(String)
    }

    // MARK: Published

    @Published private(set) var status: FeedStatus = .idle
    /// MiniPicks only: every clip has been heard. The feed then shows the heard clips (so the
    /// listener can scroll back through them) without starting playback on its own.
    @Published private(set) var miniPicksCaughtUp = false
    /// The same for the other feeds and mixes: nothing unheard was found, so nothing starts.
    @Published private(set) var feedCaughtUp = false
    /// Until the first feed has loaded after the app was opened.
    private var isLaunchLoad = true
    /// The feed opened without starting; nothing starts by itself until the listener plays a clip
    /// or chooses a feed.
    private var waitsForTap = false
    /// Set by the screen: false while another page is open (Speak, a private chat, Profile) or an
    /// alert is opening the chats. A feed that loads then stays silent until the listener plays it.
    var mayStartByItself: () -> Bool = { true }
    private var restoredFeeds = false
    private var continuationPages = 0
    @Published private(set) var posts: [AudioPost] = [] {
        didSet { if !isReordering, clipSort != .newest { reorderPosts() } }
    }

    // MARK: Listener filters (Topics and Time pills)

    enum ClipSort: String, CaseIterable, Identifiable {
        case newest = "Newest", oldest = "Oldest", mostLiked = "Most liked"
        var id: String { rawValue }
    }

    /// The order clips are listed and played in. Applies to the clips loaded so far.
    @Published var clipSort: ClipSort = .newest {
        didSet { if clipSort != oldValue { reorderPosts() } }
    }

    /// Hides clips the listener filtered out (topic, language, time). Hidden clips stay loaded
    /// and auto-advance skips them. Set by the Listen screen.
    private var clipFilter = MPClipFilters()

    /// Looking further back for clips that match the filters.
    @Published private(set) var isLooking = false

    @MainActor
    func setFilters(_ filters: MPClipFilters) {
        guard filters != clipFilter else { return }
        clipFilter = filters
        resetDig()
        objectWillChange.send()
        digIfFew()
    }

    func isVisible(_ post: AudioPost) -> Bool {
        // Topics and languages are for public clips; a friend's clip always shows.
        !hiddenIds.contains(post.id)
            && (post.isFriendsOnly || !MPDeletedClips.contains(post.id) && !MPReportedClips.contains(post.id) && clipFilter.matches(post))
    }

    /// "Not interested": gone for this session.
    private(set) var hiddenIds: Set<String> = []

    @MainActor
    func hide(_ id: String) {
        hiddenIds.insert(id)
        clipWasHidden(id: id)
    }

    // MARK: The order of the list

    /// Where a clip stands in the newest-first list when that isn't its own time (see `startFromTheTop`).
    private var placed: [String: Double] = [:]
    /// Clips put on top from search, a link or Ask. They can be old, so paging ignores them.
    private var onTop: Set<String> = []

    private func placeOf(_ post: AudioPost) -> Double { placed[post.id] ?? Double(post.timestamp) }

    private func newestFirst(_ posts: [AudioPost]) -> [AudioPost] {
        posts.sorted {
            let a = placeOf($0), b = placeOf($1)
            return a == b ? $0.timestamp > $1.timestamp : a > b
        }
    }

    /// Where the next page starts: the oldest public clip that came with the feed.
    private func oldestLoaded() -> Int? {
        Self.publicOnly(posts).filter { !onTop.contains($0.id) && !dug.contains($0.id) }.map(\.timestamp).min()
    }

    /// The feed starts on the newest clip not heard yet. Clips above it that won't play (heard, or
    /// no longer working) move below this page, so what plays is always the first card. With nothing
    /// left to hear, the first card is the current one. False when nothing can start by itself.
    @MainActor @discardableResult
    private func startFromTheTop() -> Bool {
        guard let at = posts.firstIndex(where: startsByItself) else {
            currentIndex = posts.firstIndex(where: isVisible) ?? 0
            return false
        }
        guard at > 0, clipSort == .newest else { currentIndex = at; return true }
        let below = (posts.filter { !onTop.contains($0.id) }.map(placeOf).min() ?? 0) - 0.5
        for post in posts[..<at] { onTop.remove(post.id); placed[post.id] = below }
        let start = posts[at].id
        let list = newestFirst(posts)
        posts = list
        currentIndex = list.firstIndex { $0.id == start } ?? 0
        return true
    }

    /// A clip was just hidden here: redraw, and if it was the current one move to the next.
    @MainActor
    func clipWasHidden(id: String) {
        objectWillChange.send()
        guard currentPost?.id == id else { return }
        let next = posts.indices.first { $0 > currentIndex && isVisible(posts[$0]) } ?? posts.indices.last { $0 < currentIndex && isVisible(posts[$0]) }
        guard let next else { audioPlayer.stop(); return }
        if audioPlayer.state == .playing {
            play(at: next)
        } else {
            audioPlayer.stop()
            currentIndex = next
        }
    }

    private var isReordering = false

    /// Re-sorts the loaded clips, keeping the playing clip as the current one.
    private func reorderPosts() {
        let currentId = posts[safe: currentIndex]?.id
        let sorted: [AudioPost]
        switch clipSort {
        case .newest: sorted = newestFirst(posts)
        case .oldest: sorted = posts.sorted { $0.timestamp < $1.timestamp }
        case .mostLiked:
            sorted = posts.sorted { $0.likes == $1.likes ? $0.timestamp > $1.timestamp : $0.likes > $1.likes }
        }
        guard sorted.map(\.id) != posts.map(\.id) else { return }
        isReordering = true
        posts = sorted
        isReordering = false
        if let currentId, let index = posts.firstIndex(where: { $0.id == currentId }) {
            currentIndex = index
        }
    }
    @Published private(set) var currentIndex: Int = 0
    @Published var selection: FeedSelection = FeedSelection()
    @Published private(set) var hasMore: Bool = true
    @Published private(set) var pendingNewPostsCount: Int = 0

    // MARK: Dependencies

    private let feedSource: FeedSource
    private let reactionsService: ReactionsService
    let audioPlayer: AudioPlayer
    private let relayPool: RelayPool
    private let keyManager: KeyManager
    private let contactList: ContactListManager
    private let blockList: BlockList

    // Full set of event IDs the viewer has bookmarked (loaded from relay on first engagement fetch).
    private var bookmarks = BookmarkSnapshot()
    private var bookmarksLoaded = false
    private var bookmarkLoadTask: Task<Bool, Never>?

    // Lock screen / Now Playing integration
    private let lockScreen = LockScreenPlayer()

    // Set to true while any modal (comments, reply) is presented from the current card.
    var suppressAutoAdvance = false

    private var failedPostIDs = Set<String>()

    /// Clips that turned out to be videos with no sound. Remembered across launches so they're
    /// never picked as the next clip; their cards say "No audio".
    @Published private(set) var silentPostIDs: Set<String> =
        Set(UserDefaults.standard.stringArray(forKey: FeedViewModel.silentKey) ?? [])
    private static let silentKey = "mp.silentClips"
    /// The clip whose audio is preloaded on the player's second, muted player.
    private var preloadedPostId: String?

    func isSilent(_ post: AudioPost) -> Bool { silentPostIDs.contains(post.id) }

    @MainActor
    private func markSilent(_ id: String) {
        guard silentPostIDs.insert(id).inserted else { return }
        UserDefaults.standard.set(Array(silentPostIDs.suffix(500)), forKey: Self.silentKey)
    }

    // MARK: Pagination
    private var oldestTimestamp: Int?
    private var isLoadingMore = false
    private var pendingPlaybackContinuationAfterPageLoad = false
    // Empty pages in a row. An empty result can just mean relays timed out, so one alone
    // doesn't end the feed.
    private var consecutiveEmptyPages = 0

    // True while the feed is showing cached posts and hasn't yet refreshed from relays.
    private var pendingRelayRefresh = false
    // Bumped on every reset/tab switch. In-flight fetches capture it and drop their results
    // if it moved on — otherwise a slow old-tab fetch lands its posts under the new tab.
    private var loadGeneration = 0
    private var playbackGeneration = 0
    private var playbackTask: Task<Void, Never>?
    private var currentPlaybackPostId: String?
    private let miniPicksListenHistory = ListenHistory.shared
    private var miniPicksMarkedThisSession = Set<String>()

    // MARK: Combine
    private var cancellables = Set<AnyCancellable>()

    // MARK: - Init

    init(
        feedSource: FeedSource,
        reactionsService: ReactionsService,
        audioPlayer: AudioPlayer,
        relayPool: RelayPool,
        keyManager: KeyManager,
        contactList: ContactListManager,
        blockList: BlockList
    ) {
        self.feedSource = feedSource
        self.reactionsService = reactionsService
        self.audioPlayer = audioPlayer
        self.relayPool = relayPool
        self.keyManager = keyManager
        self.contactList = contactList
        self.blockList = blockList

        self.feedSource.onPendingPostsChanged = { [weak self] _ in
            DispatchQueue.main.async {
                // Count only clips the listener would actually get: not ones already on screen,
                // blocked, or (in MiniPicks) already heard. Counting those showed "20 new" for
                // nothing new.
                guard let self else { return }
                self.countNewPosts()
            }
        }

        // Bind lock screen controls
        lockScreen.bind(to: audioPlayer)
        audioPlayer.onNextCommand = { [weak self] in
            DispatchQueue.main.async { self?.navigateNext() }
        }
        audioPlayer.onPreviousCommand = { [weak self] in
            DispatchQueue.main.async { self?.navigatePrevious() }
        }
        audioPlayer.onPlaybackEnd = { [weak self] in
            DispatchQueue.main.async { self?.handlePlaybackEnd() }
        }
        // A preloaded next clip that has no sound is marked before it's ever reached.
        audioPlayer.onPreloadSilent = { [weak self] _ in
            Task { @MainActor in
                guard let self, let id = self.preloadedPostId else { return }
                self.markSilent(id)
            }
        }

        // Update Now Playing info when current post or playback state changes
        $currentIndex
            .combineLatest($posts)
            .debounce(for: .milliseconds(100), scheduler: DispatchQueue.main)
            .sink { [weak self] _, _ in
                self?.updateNowPlaying()
            }
            .store(in: &cancellables)

        audioPlayer.$state
            .receive(on: DispatchQueue.main)
            .sink { [weak self] state in
                self?.lockScreen.setPlaybackState(state)
                guard case .failed(let message) = state else { return }
                Task { @MainActor in
                    self?.skipFailedPostIfPossible(silent: message == AudioPlayer.silentVideoMessage)
                }
            }
            .store(in: &cancellables)

        audioPlayer.$currentTime
            .throttle(for: .seconds(1), scheduler: DispatchQueue.main, latest: true)
            .sink { [weak self] elapsed in
                self?.lockScreen.updateElapsed(elapsed)
                self?.markListenedIfThresholdMet(elapsed: elapsed)
            }
            .store(in: &cancellables)

        // Update the following feed whenever the contact list changes (follow/unfollow).
        contactList.$followedPubkeys
            .removeDuplicates()
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                guard let self, self.selection.activeFilters.contains(.following) else { return }
                Task { @MainActor in await self.followsChanged() }
            }
            .store(in: &cancellables)

        // Blocking a user must immediately purge their posts from the visible feed.
        blockList.$blockedPubkeys
            .removeDuplicates()
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] blocked in
                Task { @MainActor in self?.applyBlockFilter(blocked) }
            }
            .store(in: &cancellables)

        // Saved posts belong to one account, and must never carry over to the next.
        keyManager.$publicKeyHex
            .removeDuplicates()
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                guard let self else { return }
                self.bookmarkLoadTask?.cancel()
                self.bookmarkLoadTask = nil
                self.bookmarks = BookmarkSnapshot()
                self.bookmarksLoaded = false
                for idx in self.posts.indices { self.posts[idx].isBookmarked = false }
                MainActor.assumeIsolated { self.forgetFriendClips() }
            }
            .store(in: &cancellables)

        // Keep feed loading in sync with relay connectivity.
        relayPool.$connectedCount
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] connected in
                guard let self else { return }
                guard connected > 0 else { return }

                if self.posts.isEmpty {
                    switch self.status {
                    case .idle, .empty, .failed:
                        Task { @MainActor in await self.loadInitialFeed() }
                    default:
                        break
                    }
                } else if self.pendingRelayRefresh {
                    self.pendingRelayRefresh = false
                    Task { @MainActor in await self.silentRefresh() }
                } else if self.pendingPlaybackContinuationAfterPageLoad {
                    // Playback ran out while offline; pick the feed back up now.
                    Task { @MainActor in await self.loadNextPage() }
                }
            }
            .store(in: &cancellables)
    }

    private func countNewPosts() {
        let shown = Set(posts.map(\.id))
        let blocked = blockList.blockedPubkeys
        pendingNewPostsCount = feedSource.peekPendingPosts().filter { post in
            !shown.contains(post.id) && !blocked.contains(post.pubkey)
                && !miniPicksListenHistory.contains(post) && isVisible(post)
        }.count + newFriendClips.count
    }

    // MARK: - Computed

    var currentPost: AudioPost? { posts[safe: currentIndex] }

    // MARK: - Load Feed

    @MainActor
    func loadInitialFeed() async {
        guard selection.hasActiveFilter else {
            status = .empty
            posts = []
            return
        }

        switch status {
        case .loaded, .loading, .loadingMore: return
        default: break
        }

        status = .loading
        pendingPlaybackContinuationAfterPageLoad = false
        let generation = loadGeneration

        // Cache first, as Damus, Amethyst and Nostur do: show the saved feed at once, then
        // fold in what the relays return instead of making the listener wait for them.
        let blocked = blockList.blockedPubkeys
        let cached = await feedSource.loadCachedPosts(selection: selection)
            .filter { !blocked.contains($0.pubkey) }
        guard generation == loadGeneration else { return }
        var showedCache = !cached.isEmpty
        if showedCache {
            // Shown at once but not started: playback waits for the newest clips, so it doesn't
            // begin on an old one and leave the fresh ones waiting behind the "new" pill.
            applyFreshPosts(cached, context: "cache", saveCache: false, autoplay: false)
        }
        firstFetch = generation
        defer { if firstFetch == generation { firstFetch = nil } }
        if let id = playFirst {
            playFirst = nil
            putAndPlay(id)
            showedCache = !posts.isEmpty
        }

        let fetched = await fetchPostsForSelection(limit: 20)
        // Superseded by a tab switch / reset while fetching — these posts belong to the
        // old feed selection and must not land under the new tab.
        guard generation == loadGeneration else { return }
        defer {
            firstFetch = nil
            placeFriendClips()
            digIfFew()
            // Slow relays answer a moment later. While nobody has started a clip, what they found goes
            // straight in, once, rather than waiting behind "N new" above an older clip.
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                guard let self, generation == self.loadGeneration, self.currentPlaybackPostId == nil,
                      self.pendingNewPostsCount > 0 else { return }
                self.applyPendingNewPosts(play: false)
            }
        }

        if showedCache {
            mergeFetchedIntoShown(fetched)
        } else if fetched.isEmpty {
            status = isIntentionallyEmpty ? .loaded : .empty
            hasMore = false
        } else {
            applyFreshPosts(fetched, context: "initial", saveCache: true)
        }
    }

    /// Folds a relay fetch into a feed already on screen (from the cache) without moving the
    /// listener: posts newer than the top wait behind the "new posts" pill, and older ones
    /// fill in by time while the current clip keeps its place and keeps playing.
    @MainActor
    private func mergeFetchedIntoShown(_ fetched: [AudioPost]) {
        // Nobody has started a clip yet: put the newest first and start there.
        let untouched = currentPlaybackPostId == nil
        guard !fetched.isEmpty else {
            if untouched { autoStart() }
            return
        }
        let existingIds = Set(posts.map(\.id))
        let newestShown = Self.publicOnly(posts).map(\.timestamp).max() ?? .max
        let unseen = fetched.filter { !existingIds.contains($0.id) }

        if untouched {
            posts = newestFirst(posts + unseen)
            reorderPosts()
            oldestTimestamp = oldestLoaded()
            feedSource.saveCachedPosts(Self.publicOnly(posts), selection: selection)
            // Listen for new clips from here on; the ones just shown aren't "new" any more.
            let newest = Self.publicOnly(posts).map(\.timestamp).max()
            Task { await feedSource.startPendingUpdates(selection: selection, since: newest) }
            autoStart()
            Task { await loadProfilesForPosts(unseen) }
            Task { await loadEngagementForPosts(withIds: unseen.map(\.id)) }
            return
        }

        let newer = unseen.filter { $0.timestamp > newestShown }
        if !newer.isEmpty {
            feedSource.addPendingPosts(newer)
        }

        let older = unseen.filter { $0.timestamp <= newestShown }
        if !older.isEmpty {
            let currentId = currentPost?.id
            posts = newestFirst(posts + older)
            if let currentId, let index = posts.firstIndex(where: { $0.id == currentId }) {
                currentIndex = index
            }
            oldestTimestamp = oldestLoaded()
            Task { await loadProfilesForPosts(older) }
            Task { await loadEngagementForPosts(withIds: older.map(\.id)) }
        }
        feedSource.saveCachedPosts(Self.publicOnly(posts), selection: selection)
    }

    @MainActor
    private func silentRefresh() async {
        let fetched = await fetchPostsForSelection(limit: 20)
        guard !fetched.isEmpty else { return }
        feedSource.saveCachedPosts(fetched, selection: selection)
    }

    @MainActor
    private func applyFreshPosts(_ loadedPosts: [AudioPost], context: String, saveCache: Bool, autoplay: Bool = true) {
        let sorted = loadedPosts.sorted { $0.timestamp > $1.timestamp }
        posts = sorted
        startFromTheTop()
        oldestTimestamp = sorted.last?.timestamp
        status = .loaded
        hasMore = true
        pendingNewPostsCount = 0
        consecutiveEmptyPages = 0
        if saveCache {
            feedSource.saveCachedPosts(sorted, selection: selection)
        }
        Task { await feedSource.startPendingUpdates(selection: selection, since: sorted.first?.timestamp) }
        if autoplay { autoStart() }
        Task { await loadProfilesForPosts(sorted) }
        Task { await loadEngagementForPosts(withIds: sorted.map(\.id)) }
    }

    // MARK: - Starting by itself

    /// Whether a clip may play without being tapped: not one already heard, and not a hidden one.
    private func startsByItself(_ post: AudioPost) -> Bool {
        !(post.isFriendsOnly && post.isMine(keyManager.publicKeyHex)) && isVisible(post) && !failedPostIDs.contains(post.id) && !silentPostIDs.contains(post.id)
            && !miniPicksListenHistory.contains(post)
    }

    /// Starts the newest clip that hasn't been heard. Opening the app starts MiniPicks and Follow
    /// only: Global is whatever strangers post, so it waits for a tap. It also waits when another
    /// app is already playing. Choosing a feed from the menu is a tap, so that always starts.
    @MainActor
    private func autoStart() {
        let atLaunch = isLaunchLoad
        isLaunchLoad = false
        if atLaunch, selection.isActive(.global) || AudioSession.shared.isOtherAudioPlaying { waitsForTap = true }
        // Another clip is playing (someone's profile, a reply, a chat): the feed doesn't talk over it.
        if !mayStartByItself() || AudioPlayer.othersActive(audioPlayer) { waitsForTap = true }
        let mayPlay = !waitsForTap

        if startFromTheTop() {
            if mayPlay { playCurrentPost() }
            return
        }
        // MiniPicks already looked back for unheard clips when it loaded.
        guard mayPlay, selection.activeFilters != [.miniPicks] else { return }
        Task { await startOlderUnheard() }
    }

    /// Everything loaded has been heard: looks a few pages back for a clip that hasn't.
    @MainActor
    private func startOlderUnheard() async {
        let generation = loadGeneration
        for _ in 0..<4 where hasMore {
            await loadNextPage()
            // The listener changed feed or started something meanwhile.
            guard generation == loadGeneration, currentPlaybackPostId == nil else { return }
            guard mayStartByItself(), !AudioPlayer.othersActive(audioPlayer) else { waitsForTap = true; return }
            if posts.contains(where: startsByItself) {
                startFromTheTop()
                playCurrentPost()
                return
            }
        }
        feedCaughtUp = !posts.isEmpty
    }

    /// Someone was followed or unfollowed. Updates the feed in place: reloading it would stop the
    /// clip being listened to and jump back to the top.
    @MainActor
    private func followsChanged() async {
        guard !posts.isEmpty else { await retryLoad(); return }
        if !selection.isActive(.global) {
            let followed = contactList.followedPubkeys
            let currentId = currentPost?.id
            let kept = posts.filter { post in
                post.id == currentId || post.isFriendsOnly || post.replyToId != nil || followed.contains(post.pubkey)
                    || (selection.isActive(.miniPicks) && post.pubkey == MiniPicksConfig.ownerPubkey)
            }
            if kept.count != posts.count {
                posts = kept
                currentIndex = kept.firstIndex { $0.id == currentId } ?? 0
            }
        }
        let generation = loadGeneration
        let fetched = await fetchPostsForSelection(limit: 20)
        guard generation == loadGeneration else { return }
        mergeFetchedIntoShown(fetched)
    }

    private static let feedsKey = "mp2.feeds"

    /// design: opens the feed (or mix) used last; MiniPicks the first time.
    @MainActor
    func openLastFeeds(signedIn: Bool) async {
        guard !restoredFeeds else { return }
        restoredFeeds = true
        let saved = (UserDefaults.standard.stringArray(forKey: Self.feedsKey) ?? []).compactMap(FeedFilter.init(rawValue:))
        let usable = Set(saved).subtracting(signedIn ? [.custom] : [.custom, .following])
        guard !usable.isEmpty, usable != selection.activeFilters else { return }
        selection.activeFilters = usable
        if case .idle = status, posts.isEmpty { return }
        await resetAndReload()
    }

    private func rememberFeeds() {
        UserDefaults.standard.set(selection.activeFilters.map(\.rawValue).sorted(), forKey: Self.feedsKey)
    }

    @MainActor
    func retryLoad() async {
        loadGeneration += 1
        feedCaughtUp = false
        status = .idle
        posts = []
        currentIndex = 0
        hasMore = true
        oldestTimestamp = nil
        pendingPlaybackContinuationAfterPageLoad = false
        pendingRelayRefresh = false
        pendingNewPostsCount = 0
        failedPostIDs.removeAll()
        placed.removeAll()
        onTop.removeAll()
        dug.removeAll()
        resetDig()
        playbackTask?.cancel()
        currentPlaybackPostId = nil
        feedSource.stopPendingUpdates()
        await loadInitialFeed()
    }

    @MainActor
    func loadNextPage() async {
        if clipFilter != MPClipFilters() { await dig(); return }
        guard hasMore, !isLoadingMore, let until = oldestTimestamp else { return }
        isLoadingMore = true
        status = .loadingMore
        let generation = loadGeneration

        let more = await fetchPostsForSelection(limit: 20, until: until - 1)
        isLoadingMore = false
        // Superseded by a tab switch / reset — don't append the old tab's page here.
        guard generation == loadGeneration else { return }

        if more.isEmpty {
            // Relay queries also return nothing when offline or timed out. Only treat this
            // as the end of the feed after repeated empty pages from a working connection.
            if relayPool.connectedCount > 0 {
                consecutiveEmptyPages += 1
                if consecutiveEmptyPages >= 2 {
                    hasMore = false
                    pendingPlaybackContinuationAfterPageLoad = false
                } else if pendingPlaybackContinuationAfterPageLoad {
                    Task { await loadNextPage() }
                }
            }
        } else {
            consecutiveEmptyPages = 0
            let existing = Set(posts.map { $0.id })
            let newPosts = more.filter { !existing.contains($0.id) }
            posts.append(contentsOf: newPosts)
            if !dug.isEmpty {
                dug.subtract(more.map(\.id))
                reorderPosts()
            }
            oldestTimestamp = oldestLoaded()
            if pendingPlaybackContinuationAfterPageLoad {
                if isPlayerOnCurrentFeedPost(), let next = nextPlayableIndex(after: currentIndex) {
                    currentIndex = next
                    playCurrentPost()
                } else if isPlayerOnCurrentFeedPost(), hasMore, continuationPages < 8 {
                    // A whole page of heard clips: keep looking further back.
                    continuationPages += 1
                    Task { await loadNextPage() }
                } else {
                    pendingPlaybackContinuationAfterPageLoad = false
                }
            }
            Task { await loadProfilesForPosts(newPosts) }
            Task { await loadEngagementForPosts(withIds: newPosts.map(\.id)) }
        }
        status = .loaded
        placeFriendClips()
    }

    // MARK: - Finding clips that match the filters
    // The clips on screen are only the newest few, and a topic may have none among them. So with a
    // filter on, the chosen feeds are read further back, heard clips included, and what matches is added.

    private static let enoughMatches = 10
    /// Clips found this way. They can be much older than the feed's pages, so paging ignores them.
    private var dug: Set<String> = []
    private var digs = 0
    private var digCursor: Int?
    private var digDone = false

    @MainActor
    private func resetDig() {
        digs += 1
        digCursor = nil
        digDone = false
        if isLooking { isLooking = false }
    }

    @MainActor
    private func digIfFew() {
        guard clipFilter != MPClipFilters(), posts.filter(isVisible).count < Self.enoughMatches else { return }
        Task { await dig() }
    }

    @MainActor
    private func dig() async {
        if digDone || isLooking { return }
        // The feed itself is still on its way; it looks for more when it's there.
        switch status { case .idle, .loading: return; default: break }
        let mine = digs
        isLooking = true
        var added = 0, empty = 0
        for _ in 0..<6 where added < Self.enoughMatches && !digDone {
            let blocked = blockList.blockedPubkeys
            let got = await feedSource.fetchPosts(selection: selection, limit: 100, until: digCursor)
            guard mine == digs else { return }
            guard let oldest = got.map(\.timestamp).min() else {
                // One empty page can be a timeout.
                empty += 1
                if empty < 2 { continue }
                digDone = relayPool.connectedCount > 0
                break
            }
            empty = 0
            digCursor = oldest - 1
            if let window = clipFilter.range.seconds, oldest < Int(Date().timeIntervalSince1970) - window { digDone = true }
            let known = Set(posts.map(\.id))
            var seen = Set<String>()
            let fresh = got.filter { !known.contains($0.id) && !blocked.contains($0.pubkey) && isVisible($0) && seen.insert($0.id).inserted }
            guard !fresh.isEmpty else { continue }
            added += fresh.count
            dug.formUnion(fresh.map(\.id))
            posts.append(contentsOf: fresh)
            reorderPosts()
            // The filters had hidden the current clip and left nothing: the first match takes its place.
            if let current = currentPost, !isVisible(current), let index = posts.firstIndex(where: isVisible) {
                if audioPlayer.isFeedPlayback, audioPlayer.state == .playing {
                    play(at: index)
                } else {
                    // The old clip's position doesn't show on the new card.
                    if audioPlayer.isFeedPlayback { audioPlayer.stop() }
                    currentIndex = index
                }
            }
            Task { await loadProfilesForPosts(fresh) }
            Task { await loadEngagementForPosts(withIds: fresh.map(\.id)) }
        }
        isLooking = false
        guard pendingPlaybackContinuationAfterPageLoad else { return }
        if isPlayerOnCurrentFeedPost(), let next = nextPlayableIndex(after: currentIndex) {
            currentIndex = next
            playCurrentPost()
        } else if isPlayerOnCurrentFeedPost(), !digDone, continuationPages < 8 {
            continuationPages += 1
            Task { await dig() }
        } else {
            pendingPlaybackContinuationAfterPageLoad = false
        }
    }

    // MARK: - Selection Management

    /// Toggle a filter on/off. Triggers a full reload.
    @MainActor
    func toggleFilter(_ filter: FeedFilter) async {
        selection.toggle(filter)
        isLaunchLoad = false
        waitsForTap = false
        rememberFeeds()
        await resetAndReload()
    }

    /// design: add or remove a feed from the mix. Triggers a full reload.
    @MainActor
    func toggleFilterCombined(_ filter: FeedFilter) async {
        let before = selection.activeFilters
        selection.toggleCombined(filter)
        guard selection.activeFilters != before else { return }
        isLaunchLoad = false
        waitsForTap = false
        rememberFeeds()
        await resetAndReload()
    }

    /// design: replies on or off for every active feed. Triggers a full reload.
    @MainActor
    func setRepliesForAll(_ on: Bool) async {
        selection.setRepliesForAll(on)
        await resetAndReload()
    }

    /// Toggle the replies sub-toggle for a given filter. Triggers a full reload.
    @MainActor
    func toggleReplies(for filter: FeedFilter) async {
        selection.toggleReplies(for: filter)
        await resetAndReload()
    }

    @MainActor
    private func resetAndReload() async {
        loadGeneration += 1
        feedCaughtUp = false
        posts = []
        currentIndex = 0
        status = .idle
        hasMore = true
        oldestTimestamp = nil
        pendingPlaybackContinuationAfterPageLoad = false
        pendingRelayRefresh = false
        pendingNewPostsCount = 0
        failedPostIDs.removeAll()
        placed.removeAll()
        onTop.removeAll()
        dug.removeAll()
        resetDig()
        playbackTask?.cancel()
        currentPlaybackPostId = nil
        feedSource.stopPendingUpdates()
        await loadInitialFeed()
    }

    // MARK: - Filter Routing

    private var isIntentionallyEmpty: Bool {
        let active = selection.activeFilters
        if active.isEmpty { return true }
        if active == [.custom] { return CustomFeedConfig.authorPubkeys.isEmpty }
        if active == [.following] { return !keyManager.isLoggedIn }
        return false
    }

    /// Fetches posts through the FeedSource boundary. The view model never queries
    /// relays directly for feed data.
    private func fetchPostsForSelection(limit: Int, until: Int? = nil) async -> [AudioPost] {
        guard selection.activeFilters == [.miniPicks] else {
            await MainActor.run { self.miniPicksCaughtUp = false }
            let fetched = await feedSource.fetchPosts(selection: selection, limit: limit, until: until)
            let blocked = await MainActor.run { self.blockList.blockedPubkeys }
            guard !blocked.isEmpty else { return fetched }
            return fetched.filter { !blocked.contains($0.pubkey) }
        }

        var unlistened: [AudioPost] = []
        var heardTape: [AudioPost] = []
        var heardAll: [AudioPost] = []
        let caughtUpBefore = await MainActor.run { until == nil ? false : self.miniPicksCaughtUp }
        var seenIds = Set<String>()
        var cursor = until
        let maxPages = 5
        // Initial page keeps a short tape of recently-heard clips so the user can swipe
        // back into them. Older pages stay unheard-only.
        let isInitialPage = until == nil
        let tapeLimit = 10

        for _ in 0..<maxPages {
            let fetched = await feedSource.fetchPosts(selection: selection, limit: limit, until: cursor)
            let blocked = await MainActor.run { self.blockList.blockedPubkeys }
            let visible = blocked.isEmpty ? fetched : fetched.filter { !blocked.contains($0.pubkey) }
            guard !visible.isEmpty else { break }

            for post in visible.sorted(by: { $0.timestamp > $1.timestamp }) {
                guard seenIds.insert(post.id).inserted else { continue }
                guard !miniPicksListenHistory.contains(post) else {
                    if isInitialPage, heardTape.count < tapeLimit { heardTape.append(post) }
                    if heardAll.count < limit { heardAll.append(post) }
                    continue
                }
                unlistened.append(post)
                if unlistened.count >= limit { return mergedMiniPicksPage(unlistened, heardTape) }
            }

            // Caught up and paging back through heard clips: one page of them is enough.
            if caughtUpBefore, unlistened.isEmpty, heardAll.count >= limit { break }
            guard let oldest = visible.map(\.timestamp).min() else { break }
            cursor = oldest - 1
        }

        // Everything has been heard: show the heard clips rather than an empty feed, so the
        // listener can scroll back through them.
        if unlistened.isEmpty, isInitialPage || caughtUpBefore {
            let anyHeard = !heardAll.isEmpty
            await MainActor.run { self.miniPicksCaughtUp = anyHeard }
            return heardAll
        }
        if isInitialPage { await MainActor.run { self.miniPicksCaughtUp = false } }
        return mergedMiniPicksPage(unlistened, heardTape)
    }

    /// Whether this clip has been listened to, in any feed.
    func isHeard(_ post: AudioPost) -> Bool { miniPicksListenHistory.contains(post) }

    /// Merge the unheard page with the replay tape, sorted newest-first. When nothing
    /// unheard exists the tape is dropped too — the feed keeps its intentional
    /// "all caught up" empty state instead of auto-playing old clips.
    private func mergedMiniPicksPage(_ unlistened: [AudioPost], _ heardTape: [AudioPost]) -> [AudioPost] {
        guard !unlistened.isEmpty else { return [] }
        guard !heardTape.isEmpty else { return unlistened }
        return (unlistened + heardTape).sorted { $0.timestamp > $1.timestamp }
    }

    /// Removes posts by now-blocked authors from the live feed and keeps playback coherent.
    @MainActor
    private func applyBlockFilter(_ blocked: Set<String>) {
        guard !blocked.isEmpty else { return }
        let filtered = posts.filter { !blocked.contains($0.pubkey) }
        guard filtered.count != posts.count else { return }

        let currentId = currentPost?.id
        posts = filtered
        oldestTimestamp = oldestLoaded()

        if let currentId, let idx = filtered.firstIndex(where: { $0.id == currentId }) {
            currentIndex = idx
        } else {
            currentIndex = min(currentIndex, max(0, filtered.count - 1))
            if filtered.isEmpty {
                audioPlayer.stop()
                status = .empty
            } else {
                playCurrentPost()
            }
        }
    }

    @MainActor
    func applyPendingNewPosts(play: Bool = true) {
        let existingIds = Set(posts.map(\.id))
        let blocked = blockList.blockedPubkeys
        var pending = feedSource.consumePendingPosts(existingIds: existingIds)
            .filter { !blocked.contains($0.pubkey) }
        pending = pending.filter { !miniPicksListenHistory.contains($0) } + newFriendClips
        guard !pending.isEmpty else { return }
        feedCaughtUp = false

        var seen = Set<String>()
        var merged: [AudioPost] = []
        for post in newestFirst(pending + posts) {
            guard seen.insert(post.id).inserted else { continue }
            merged.append(post)
        }

        posts = merged
        startFromTheTop()
        oldestTimestamp = oldestLoaded()
        pendingNewPostsCount = 0
        feedSource.saveCachedPosts(Self.publicOnly(merged), selection: selection)
        Task { await feedSource.startPendingUpdates(selection: selection, since: Self.publicOnly(merged).map(\.timestamp).max()) }
        if play { playCurrentPost() }
        Task { await loadProfilesForPosts(pending) }
        Task { await loadEngagementForPosts(withIds: pending.map(\.id)) }
    }

    // MARK: - Clips for Friends

    /// Clips friends shared, from the private inbox. Part of Follow, but kept apart from public
    /// clips: never saved with the feed and never asked about on relays.
    private(set) var friendClips: [AudioPost] = []

    @MainActor
    func showFriendClips(_ clips: [AudioPost]) {
        guard clips != friendClips else { return }
        // Your own clip leaves the list only when you delete it, here or on another device. Sent again to
        // a friend who missed it, it's still there: the new copy has the same second.
        let gone = Set((friendClips + posts.filter(\.isFriendsOnly)).filter { $0.isMine(keyManager.publicKeyHex) && !$0.stays(in: clips) }.map(\.id))
        friendClips = clips
        if !gone.isEmpty { dropClips(gone) }
        placeFriendClips()
    }

    /// A newer copy of the Friends clip that's current: one card is enough.
    private func isCurrentCopy(_ post: AudioPost) -> Bool {
        guard let current = currentPost, current.isFriendsOnly else { return false }
        return post.stays(in: [current])
    }

    /// Deleted clips leave at once, even the playing one: the next clip takes its place.
    @MainActor
    private func dropClips(_ gone: Set<String>) {
        guard posts.contains(where: { gone.contains($0.id) }) else { return }
        let current = currentPost, wasCurrent = current.map { gone.contains($0.id) } ?? false
        let stays = { (post: AudioPost) in !gone.contains(post.id) && self.isVisible(post) }
        let next = wasCurrent ? posts.dropFirst(currentIndex + 1).first(where: stays) ?? posts.prefix(currentIndex).last(where: stays) : current
        let wasPlaying = wasCurrent && audioPlayer.state == .playing
        if wasCurrent {
            playbackTask?.cancel()
            playbackGeneration += 1
            currentPlaybackPostId = nil
            audioPlayer.stop()
        }
        posts.removeAll { gone.contains($0.id) }
        currentIndex = posts.firstIndex { $0.id == next?.id } ?? 0
        if posts.isEmpty { status = .empty } else if wasPlaying, next != nil { play(at: currentIndex) }
    }

    /// Opens a friend's clip on this phone, downloading it first if needed.
    var friendAudio: ((String) async throws -> URL)?

    private static func publicOnly(_ posts: [AudioPost]) -> [AudioPost] { posts.filter { !$0.isFriendsOnly } }

    /// Another account took over: nothing of the last one stays on screen or in the player.
    @MainActor
    private func forgetFriendClips() {
        friendClips = []
        playFirst = nil
        let kept = Self.publicOnly(posts)
        guard kept.count != posts.count else { return }
        let current = currentPost
        if current?.isFriendsOnly == true {
            playbackTask?.cancel()
            playbackGeneration += 1
            currentPlaybackPostId = nil
            audioPlayer.stop()
        }
        posts = kept
        currentIndex = kept.firstIndex { $0.id == current?.id } ?? 0
        countNewPosts()
    }

    /// Unheard friends' clips newer than everything shown: they wait behind "1 new", like public ones.
    private var newFriendClips: [AudioPost] {
        guard selection.isActive(.following), !posts.isEmpty else { return [] }
        let shown = Set(posts.map(\.id)), top = posts.map(\.timestamp).max() ?? 0
        return friendClips.filter { $0.timestamp > top && !shown.contains($0.id) && !miniPicksListenHistory.contains($0) && !$0.isMine(keyManager.publicKeyHex) }
    }

    /// Puts friends' clips among the public ones by time, keeping the playing clip where it is.
    @MainActor
    func placeFriendClips() {
        let wanted = selection.isActive(.following) && keyManager.isLoggedIn ? friendClips : []
        let known = Dictionary(wanted.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        let untouched = currentPlaybackPostId == nil
        // Still loading: they're placed once the public clips are there.
        if posts.isEmpty {
            switch status {
            case .empty, .failed: break
            case .loaded where !wanted.isEmpty: break
            default: return
            }
            guard !wanted.isEmpty else { return }
            posts = wanted.sorted { $0.timestamp > $1.timestamp }
            currentIndex = 0
            hasMore = false
            status = .loaded
            autoStart()
            return
        }
        let shown = Set(posts.map(\.id))
        let waiting = untouched ? [] : Set(newFriendClips.map(\.id))
        // Older than the public clips loaded so far: they come with those pages.
        let oldest = hasMore ? oldestTimestamp ?? 0 : 0
        let added = wanted.filter { !shown.contains($0.id) && !waiting.contains($0.id) && $0.timestamp >= oldest && !isCurrentCopy($0) }
        let currentId = currentPost?.id
        var merged = posts.compactMap { post -> AudioPost? in
            guard post.isFriendsOnly else { return post }
            return known[post.id] ?? (post.id == currentId ? post : nil)
        }
        merged = newestFirst(merged + added)
        if merged != posts {
            posts = merged
            currentIndex = posts.firstIndex { $0.id == currentId } ?? 0
            // While the newest public clips are still on their way, they start the feed.
            if untouched, !added.isEmpty, !waitsForTap, firstFetch == nil { autoStart() }
        }
        countNewPosts()
    }

    /// Goes to a friend's clip in Follow and plays it.
    @MainActor
    func playFriendClip(_ id: String) async {
        guard friendClips.contains(where: { $0.id == id }) else { return }
        if selection.isActive(.following) {
            putAndPlay(id)
        } else {
            playFirst = id
            await toggleFilter(.following)
        }
    }

    /// The friend's clip to play as soon as Follow opens, before its public clips have loaded.
    private var playFirst: String?

    /// The first load has finished, so a clip put on top now won't be replaced by it.
    var firstLoadDone: Bool {
        guard firstFetch == nil else { return false }
        switch status { case .idle, .loading: return false; default: return true }
    }
    /// The load whose public clips haven't arrived yet.
    private var firstFetch: Int?

    @MainActor
    private func putAndPlay(_ id: String) {
        if !posts.contains(where: { $0.id == id }), let clip = friendClips.first(where: { $0.id == id }) {
            let currentId = currentPost?.id
            posts = newestFirst(posts + [clip])
            currentIndex = posts.firstIndex { $0.id == currentId } ?? 0
            status = .loaded
        }
        countNewPosts()
        guard let index = posts.firstIndex(where: { $0.id == id }) else { return }
        if isPlayerOnCurrentFeedPost(), currentPost?.id == id, audioPlayer.state == .playing { return }
        play(at: index)
    }

    // MARK: - Navigation

    @MainActor
    func navigateNext() {
        // The next clip that's on screen, heard or not: pressing Next is the listener's choice.
        guard let next = posts.indices.first(where: { $0 > currentIndex && isVisible(posts[$0]) }) else { return }
        currentIndex = next
        playCurrentPost()
        if currentIndex >= posts.count - 5 {
            Task { await loadNextPage() }
        }
    }

    /// Plays the clip at `index`, as when the play button on a card is tapped. Tapping the
    /// clip that's already loaded pauses or resumes it instead of restarting.
    @MainActor
    func play(at index: Int) {
        guard posts.indices.contains(index) else { return }
        if index == currentIndex, isPlayerOnCurrentFeedPost() {
            switch audioPlayer.state {
            case .playing, .paused, .loading:
                audioPlayer.togglePlayPause()
                return
            case .idle, .failed:
                break
            }
        }
        currentIndex = index
        playCurrentPost()
        if currentIndex >= posts.count - 5 {
            Task { await loadNextPage() }
        }
    }

    /// The question that held the feed back at launch is answered. A feed that has already started,
    /// or is still loading and will start by itself, is left alone.
    @MainActor
    func startIfWaiting() {
        guard waitsForTap, !posts.isEmpty, currentPlaybackPostId == nil, !AudioSession.shared.isOtherAudioPlaying else { return }
        play(at: currentIndex)
    }

    @MainActor
    func navigatePrevious() {
        guard let previous = posts.indices.last(where: { $0 < currentIndex && isVisible(posts[$0]) }) else {
            // No previous card — behave like a music player's back button and rewind the
            // current clip instead, so the swipe is never a dead gesture.
            if currentPost != nil { audioPlayer.restartCurrent() }
            return
        }
        currentIndex = previous
        playCurrentPost()
    }

    // MARK: - Playback

    /// Another page takes over: the feed goes quiet, also when its clip is only just starting.
    @MainActor
    func goQuiet() {
        if currentPlaybackPostId == nil {
            waitsForTap = true
        } else if audioPlayer.currentURL == nil, audioPlayer.state == .loading {
            // Still finding the clip's address: drop the start, so it can't begin a moment later.
            playbackGeneration += 1
            playbackTask?.cancel()
            currentPlaybackPostId = nil
            waitsForTap = true
            audioPlayer.stop()
        } else if audioPlayer.isFeedPlayback {
            audioPlayer.pause()
        }
    }

    @MainActor
    func playCurrentPost() {
        pendingPlaybackContinuationAfterPageLoad = false
        continuationPages = 0
        isLaunchLoad = false
        waitsForTap = false
        guard let post = currentPost else { return }

        playbackGeneration += 1
        let generation = playbackGeneration
        currentPlaybackPostId = post.id
        // Fresh counts for the clip being listened to.
        Task { await loadEngagementForPosts(withIds: [post.id]) }
        playbackTask?.cancel()
        audioPlayer.prepareForLoad()
        updateNowPlaying()

        let playbackWindow = Array(posts.dropFirst(currentIndex).prefix(3))
        playbackTask = Task { [weak self] in
            guard let self else { return }
            await self.feedSource.pinPlaybackWindow(Self.publicOnly(playbackWindow))

            do {
                let url = try await self.audioURL(for: post)
                guard !Task.isCancelled else { return }

                // Start straight away with the main link. Mirror links (which can need a
                // relay lookup) follow for failover, instead of holding up every clip's start.
                await MainActor.run {
                    guard self.playbackGeneration == generation,
                          self.currentPlaybackPostId == post.id else { return }
                    self.audioPlayer.load(urls: [url], autoplay: true, isFeedPlayback: true, fallbacksComing: !post.isFriendsOnly)
                    self.updateNowPlaying()
                }
                if !post.isFriendsOnly {
                    let mirrors = await self.feedSource.streamCandidates(for: post)
                    await MainActor.run {
                        guard self.playbackGeneration == generation,
                              self.currentPlaybackPostId == post.id else { return }
                        self.audioPlayer.addFallbacks(mirrors, for: url)
                    }
                }

                // Give the current clip a few seconds of bandwidth, then get the next one ready:
                // download it (audio) and buffer its start on the muted second player, so
                // auto-advance starts without a gap. A silent video is caught here, early.
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                guard !Task.isCancelled else { return }
                let next: AudioPost? = await MainActor.run {
                    guard self.playbackGeneration == generation,
                          let index = self.nextPlayableIndex(after: self.currentIndex) else { return nil }
                    return self.posts[index]
                }
                if let next {
                    // (Resolving its URL also starts the background download for audio clips.)
                    if let nextURL = try? await self.audioURL(for: next) {
                        if !next.isFriendsOnly { _ = await self.feedSource.streamCandidates(for: next) }  // warms the mirror lookup
                        await MainActor.run {
                            guard self.playbackGeneration == generation else { return }
                            self.preloadedPostId = next.id
                            self.audioPlayer.preload(url: nextURL)
                        }
                    }
                }
            } catch {
                await MainActor.run {
                    guard self.playbackGeneration == generation,
                          self.currentPlaybackPostId == post.id else { return }
                    self.audioPlayer.markFailed(error.localizedDescription)
                }
            }
        }
    }

    /// A friend's clip is fetched and opened on this phone; public clips stream.
    private func audioURL(for post: AudioPost) async throws -> URL {
        guard post.isFriendsOnly else { return try await feedSource.playbackURL(for: post, pinned: true) }
        guard let friendAudio else { throw URLError(.fileDoesNotExist) }
        return try await friendAudio(post.id)
    }

    private func updateNowPlaying() {
        guard let post = currentPost else { return }
        lockScreen.update(
            title: post.title.isEmpty ? "MiniPod Audio" : post.title,
            artist: post.username,
            duration: post.duration > 0 ? TimeInterval(post.duration) : max(audioPlayer.duration, 0),
            elapsed: audioPlayer.currentTime
        )
    }

    @MainActor
    private func handlePlaybackEnd() {
        guard audioPlayer.isFeedPlayback, isPlayerOnCurrentFeedPost(), !suppressAutoAdvance else { return }
        markCurrentPostListened()

        if let nextIndex = nextPlayableIndex(after: currentIndex) {
            currentIndex = nextIndex
            playCurrentPost()
            if currentIndex >= posts.count - 5 {
                Task { await loadNextPage() }
            }
            return
        }

        guard clipFilter == MPClipFilters() ? hasMore : !digDone else { return }
        pendingPlaybackContinuationAfterPageLoad = true
        guard !isLoadingMore else { return }
        Task { @MainActor in
            await loadNextPage()
        }
    }

    @MainActor
    private func skipFailedPostIfPossible(silent: Bool = false) {
        // A failed search result or draft preview says nothing about the current feed post.
        guard audioPlayer.isFeedPlayback, let current = currentPost else { return }
        if silent { markSilent(current.id) }
        // A silent clip is always skipped, even one tapped again after it was marked.
        guard failedPostIDs.insert(current.id).inserted || silent else { return }

        if let nextIndex = nextPlayableIndex(after: currentIndex) {
            currentIndex = nextIndex
            playCurrentPost()
            if currentIndex >= posts.count - 5 {
                Task { await loadNextPage() }
            }
            return
        }

        guard clipFilter == MPClipFilters() ? hasMore : !digDone else { return }
        pendingPlaybackContinuationAfterPageLoad = true
        guard !isLoadingMore else { return }
        Task { @MainActor in
            await loadNextPage()
        }
    }

    @MainActor
    private func nextPlayableIndex(after index: Int) -> Int? {
        guard !posts.isEmpty else { return nil }
        for idx in posts.indices where idx > index {
            if startsByItself(posts[idx]) { return idx }
        }
        return nil
    }

    private func isPlayerOnCurrentFeedPost() -> Bool {
        currentPlaybackPostId == currentPost?.id
    }

    private func markListenedIfThresholdMet(elapsed: TimeInterval) {
        guard audioPlayer.isFeedPlayback,
              case .playing = audioPlayer.state,
              let post = currentPost,
              currentPlaybackPostId == post.id,
              !miniPicksMarkedThisSession.contains(post.id),
              !miniPicksListenHistory.contains(post) else { return }

        let knownDuration = post.duration > 0 ? TimeInterval(post.duration) : audioPlayer.duration
        let threshold: TimeInterval
        if knownDuration.isFinite, knownDuration > 0 {
            threshold = min(10, knownDuration * 0.8)
        } else {
            threshold = 10
        }

        guard elapsed >= threshold else { return }
        miniPicksListenHistory.markListened(post)
        miniPicksMarkedThisSession.insert(post.id)
    }

    @MainActor
    private func markCurrentPostListened() {
        guard let post = currentPost,
              currentPlaybackPostId == post.id else { return }
        miniPicksListenHistory.markListened(post)
        miniPicksMarkedThisSession.insert(post.id)
    }

    // MARK: - Preview Post (for profile saved/repost tabs)

    /// Puts a clip first without playing it.
    @MainActor
    func placeOnTop(_ post: AudioPost) {
        guard !posts.contains(where: { $0.id == post.id }) else { return }
        let playing = currentPost?.id
        onTop.insert(post.id)
        placed[post.id] = max(Date().timeIntervalSince1970, posts.map(placeOf).max() ?? 0) + 1
        posts.insert(post, at: 0)
        currentIndex = posts.firstIndex { $0.id == playing } ?? 0
        Task { await loadEngagementForPosts(withIds: [post.id]) }
    }

    @MainActor
    func insertPreviewPost(_ post: AudioPost) {
        if !posts.contains(where: { $0.id == post.id }) {
            // On top, and it stays there when more clips load.
            onTop.insert(post.id)
            placed[post.id] = max(Date().timeIntervalSince1970, posts.map(placeOf).max() ?? 0) + 1
            posts.insert(post, at: 0)
            currentIndex = posts.firstIndex { $0.id == post.id } ?? 0
        } else if let idx = posts.firstIndex(where: { $0.id == post.id }) {
            currentIndex = idx
        }
        playCurrentPost()
        Task { await loadEngagementForPosts(withIds: [post.id]) }
    }

    // MARK: - Social Actions (optimistic UI)

    /// Clips shown outside the feed (on Profile), so a like, repost, zap or save works there
    /// exactly as it does in the feed, and both places show the same counts.
    @Published private(set) var outsidePosts: [String: AudioPost] = [:]

    /// Lets the actions below work on a clip that isn't in the feed.
    @MainActor
    func track(_ post: AudioPost) {
        guard !posts.contains(where: { $0.id == post.id }) else { return }
        // Fresh counts replace the copy, except just after a tap here (relays may lag behind it).
        if outsidePosts[post.id] != nil, let touched = engagementTouched[post.id], Date().timeIntervalSince(touched) < 60 { return }
        outsidePosts[post.id] = post
    }

    /// The clip as it is now: from the feed, or from Profile.
    func livePost(_ id: String) -> AudioPost? {
        posts.first(where: { $0.id == id }) ?? outsidePosts[id]
    }

    /// Changes a clip wherever it's shown. Returns false if it isn't known here.
    @discardableResult
    private func edit(_ id: String, _ change: (inout AudioPost) -> Void) -> Bool {
        var found = false
        if let i = posts.firstIndex(where: { $0.id == id }) { change(&posts[i]); found = true }
        if var outside = outsidePosts[id] { change(&outside); outsidePosts[id] = outside; found = true }
        return found
    }

    @MainActor
    func toggleLike(postId: String) {
        guard let post = livePost(postId) else { return }
        let liked = !post.isLiked
        edit(postId) { $0.isLiked = liked; $0.likes = max(0, $0.likes + (liked ? 1 : -1)) }
        engagementTouched[postId] = Date()

        let author = post.pubkey
        Task { @MainActor in
            let done = await sendOrTakeBack(send: liked, postId: postId, kinds: [NostrKind.reaction]) { signer in
                try await NIP25.makeReaction(to: postId, authorPubkey: author, signer: signer)
            }
            guard !done, livePost(postId)?.isLiked == liked else { return }
            edit(postId) { $0.isLiked = !liked; $0.likes = max(0, $0.likes + (liked ? -1 : 1)) }
            actionError = liked ? "Couldn't send your like. Try again" : "Couldn't take back your like. Try again"
        }
    }

    /// A like, repost or save that didn't reach any relay, for the screen to show.
    @Published var actionError: String?

    /// When the listener last acted on a clip here. Counts read from relays just after that may
    /// not include it yet, so they're not used for a minute.
    private var engagementTouched: [String: Date] = [:]

    /// The like and repost events sent this session, so they can be taken back.
    private var sentActions: [String: String] = [:]

    /// Publishes an action (like, repost) and waits for a relay to accept it, or takes it back
    /// with a NIP-09 deletion. Returns false if it didn't happen.
    @MainActor
    private func sendOrTakeBack(send: Bool, postId: String, kinds: [Int],
                                make: @escaping (EventSigner) async throws -> NostrEvent) async -> Bool {
        guard let signer = try? keyManager.makeSigner() else { return false }
        let key = "\(kinds[0]):\(signer.publicKey):\(postId)"
        if send {
            guard let event = try? await make(signer), await relayPool.publishConfirmed(event: event) else { return false }
            sentActions[key] = event.id
            return true
        }
        // Every one this account sent for the clip, from any app, or it would stay liked.
        var filter = NostrFilter(authors: [signer.publicKey], kinds: kinds, limit: 20, e: [postId])
        filter.since = nil
        var targets = await relayPool.query(filters: [filter], timeout: 4.0, eoseQuorum: 0.8).map { (id: $0.id, kind: $0.kind) }
        if let sent = sentActions[key], !targets.contains(where: { $0.id == sent }) { targets.append((id: sent, kind: kinds[0])) }
        guard !targets.isEmpty else { return false }
        guard let deletion = try? await NIP09.makeDeletion(of: targets, signer: signer),
              await relayPool.publishConfirmed(event: deletion) else { return false }
        sentActions[key] = nil
        return true
    }

    @MainActor
    func toggleBookmark(postId: String) {
        guard let post = livePost(postId) else { return }
        let willBookmark = !post.isBookmarked
        let savesBefore = post.saves
        edit(postId) { $0.isBookmarked = willBookmark; $0.saves = max(0, (savesBefore ?? 0) + (willBookmark ? 1 : -1)) }
        engagementTouched[postId] = Date()

        Task { @MainActor in
            func undo() {
                edit(postId) { $0.isBookmarked = !willBookmark; $0.saves = savesBefore }
                actionError = "Couldn't update your saved clips. Try again"
            }
            guard let signer = try? keyManager.makeSigner() else { undo(); return }
            // Publishing replaces the whole list on relays, so it must never be built from a
            // list that didn't load. If it can't be confirmed, the tap is undone instead.
            guard await ensureBookmarksLoaded() else { undo(); return }
            let before = bookmarks.tags
            bookmarks.tags.removeAll { $0.first == "e" && $0[safe: 1] == postId }
            if willBookmark { bookmarks.tags.append(["e", postId]) }
            guard let event = try? await NIP51.makeBookmarkList(
                tags: bookmarks.tags,
                content: bookmarks.content,
                signer: signer
            ), await relayPool.publishConfirmed(event: event) else {
                bookmarks.tags = before
                undo()
                return
            }
        }
    }

    /// Loads the bookmark list once. Returns false if it couldn't be confirmed.
    @MainActor
    private func ensureBookmarksLoaded() async -> Bool {
        if bookmarksLoaded { return true }
        guard keyManager.isLoggedIn, !keyManager.publicKeyHex.isEmpty else { return false }
        if let bookmarkLoadTask { return await bookmarkLoadTask.value }

        let pubkey = keyManager.publicKeyHex
        let task = Task { @MainActor [weak self] () -> Bool in
            guard let self else { return false }
            defer { self.bookmarkLoadTask = nil }
            guard let snapshot = await self.feedSource.fetchBookmarks(pubkey: pubkey),
                  !Task.isCancelled, self.keyManager.publicKeyHex == pubkey else { return false }
            self.bookmarks = snapshot
            self.bookmarksLoaded = true
            let ids = snapshot.eventIds
            for idx in self.posts.indices where ids.contains(self.posts[idx].id) {
                self.posts[idx].isBookmarked = true
            }
            return true
        }
        bookmarkLoadTask = task
        return await task.value
    }

    @MainActor
    func toggleZap(postId: String, amountSats: Int, nwcClient: NWCClient?, toastStore: ToastStore) {
        guard let current = livePost(postId) else { return }

        guard let lnAddr = current.lightningAddress, !lnAddr.isEmpty else {
            toastStore.show("This creator hasn't set up a lightning address", type: .error)
            return
        }

        // No connected wallet: hand the invoice to a Lightning wallet app on this device.
        guard let nwcClient else {
            let post = current
            toastStore.show("Preparing your zap…", type: .info)
            Task { @MainActor in
                do {
                    let invoice = try await fetchZapInvoice(post: post, amountSats: amountSats)
                    guard let url = URL(string: "lightning:\(invoice)"),
                          UIApplication.shared.canOpenURL(url) else {
                        toastStore.show("Connect a wallet in Settings to zap", type: .info)
                        return
                    }
                    await UIApplication.shared.open(url)
                } catch {
                    toastStore.show(error.localizedDescription, type: .error)
                }
            }
            return
        }

        edit(postId) { $0.isZapped = true; $0.zaps += amountSats }
        engagementTouched[postId] = Date()
        let post = current

        Task { @MainActor in
            do {
                let invoice = try await fetchZapInvoice(post: post, amountSats: amountSats)
                _ = try await nwcClient.payInvoice(invoice)
                toastStore.show("⚡ Zapped \(post.username) \(amountSats) sats!", type: .success)
            } catch {
                self.edit(postId) { $0.isZapped = false; $0.zaps = max(0, $0.zaps - amountSats) }
                toastStore.show(error.localizedDescription, type: .error)
            }
        }
    }

    /// Asks the creator's Lightning server for an invoice, and confirms it charges exactly
    /// the amount the user chose. The server is run by a stranger, so it isn't trusted.
    private func fetchZapInvoice(post: AudioPost, amountSats: Int) async throws -> String {
        guard let lnAddr = post.lightningAddress, !lnAddr.isEmpty else {
            throw ZapError.noLightningAddress
        }
        let keyManager = self.keyManager
        return try await LNURLPay.invoice(lightningAddress: lnAddr, amountSats: amountSats) {
            guard let signer = try? keyManager.makeSigner(),
                  let zapReq = try? await NIP57.makeZapRequest(
                    NIP57.ZapRequest(
                        recipientPubkey: post.pubkey,
                        eventId: post.id,
                        amount: amountSats * 1_000,
                        relays: ["wss://relay.primal.net", "wss://nos.lol", "wss://relay.ditto.pub"],
                        comment: ""
                    ),
                    signer: signer),
                  let data = try? JSONEncoder().encode(zapReq) else { return nil }
            return String(data: data, encoding: .utf8)
        }
    }

    @MainActor
    func toggleRepost(postId: String) {
        guard let post = livePost(postId) else { return }
        let reposted = !post.isReposted
        edit(postId) { $0.isReposted = reposted; $0.reposts = max(0, $0.reposts + (reposted ? 1 : -1)) }
        engagementTouched[postId] = Date()

        let nostrEvent = post.nostrEvent
        Task { @MainActor in
            let done = await sendOrTakeBack(send: reposted, postId: postId,
                                            kinds: [NostrKind.repost, NostrKind.genericRepost]) { signer in
                guard let nostrEvent else { throw CancellationError() }
                return try await NIP18.makeRepost(event: nostrEvent, relayUrl: "wss://relay.primal.net", signer: signer)
            }
            guard !done, livePost(postId)?.isReposted == reposted else { return }
            edit(postId) { $0.isReposted = !reposted; $0.reposts = max(0, $0.reposts + (reposted ? -1 : 1)) }
            actionError = reposted ? "Couldn't repost. Try again" : "Couldn't take back your repost. Try again"
        }
    }

    @MainActor
    func updateProfile(pubkey: String, username: String, avatarUrl: String?, lightningAddress: String? = nil) {
        // One change to the list, and only when something differs: changing clips one at a
        // time redrew the whole feed once per clip (100+ times for MiniPicks), which froze
        // playback and the move to the next clip.
        var copy = posts
        var changed = false
        for idx in copy.indices where copy[idx].pubkey == pubkey {
            if copy[idx].username != username { copy[idx].username = username; changed = true }
            if copy[idx].avatarUrl != avatarUrl { copy[idx].avatarUrl = avatarUrl; changed = true }
            if let lnAddr = lightningAddress, copy[idx].lightningAddress != lnAddr {
                copy[idx].lightningAddress = lnAddr; changed = true
            }
        }
        if changed { posts = copy }
    }

    func loadEngagementForPosts(withIds postIds: [String]) async {
        // Asking relays about a private clip would tell them it exists.
        let privateIds = await MainActor.run { Set(friendClips.map(\.id)) }
        let uniqueIds = Array(Set(postIds).subtracting(privateIds))
        guard !uniqueIds.isEmpty else { return }

        let viewerPubkey: String? = {
            guard keyManager.isLoggedIn, !keyManager.publicKeyHex.isEmpty else { return nil }
            return keyManager.publicKeyHex
        }()

        async let statsFetch = reactionsService.fetchEngagementStats(
            eventIds: uniqueIds,
            viewerPubkey: viewerPubkey
        )

        if viewerPubkey != nil {
            _ = await ensureBookmarksLoaded()
        }

        let statsById = await statsFetch

        await MainActor.run {
            let savedIds = bookmarks.eventIds
            // All counts in one change to the list (not one redraw per clip).
            var copy = posts
            for idx in copy.indices {
                let postId = copy[idx].id
                if savedIds.contains(postId) {
                    copy[idx].isBookmarked = true
                }
                guard let stats = statsById[postId] else { continue }
                if let touched = engagementTouched[postId], Date().timeIntervalSince(touched) < 60 { continue }
                copy[idx].likes = stats.likes
                copy[idx].zaps = stats.zapSats
                copy[idx].saves = stats.saves
                if stats.viewerZapped { copy[idx].isZapped = true }
                copy[idx].reposts = stats.reposts
                copy[idx].commentsCount = stats.comments
                copy[idx].isLiked = stats.viewerLiked
                copy[idx].isReposted = stats.viewerReposted
            }
            if copy != posts { posts = copy }
        }
    }

    // MARK: - Profile Enrichment

    /// Names and pictures already found, so clips loaded later by the same people show them at once.
    @MainActor private var knownProfiles: [String: FeedSourceProfileUpdate] = [:]

    private func loadProfilesForPosts(_ loadedPosts: [AudioPost]) async {
        let uniquePubkeys = Array(Set(Self.publicOnly(loadedPosts).map { $0.pubkey }))
        guard !uniquePubkeys.isEmpty else { return }

        let missing: [String] = await MainActor.run {
            for pubkey in uniquePubkeys {
                if let known = knownProfiles[pubkey] { apply(known) }
            }
            return uniquePubkeys.filter { knownProfiles[$0] == nil }
        }
        guard !missing.isEmpty else { return }

        let quick = await feedSource.fetchProfileUpdates(pubkeys: missing)
        await MainActor.run { quick.forEach(remember) }

        // The quick batch waits only 2 seconds, and some people's profiles answer slower, which
        // left their clips showing an npub and no picture. Those get one slower lookup each.
        let found = Set(quick.map(\.pubkey))
        let slow = missing.filter { !found.contains($0) }.prefix(12)
        guard !slow.isEmpty else { return }
        let service = ProfileService(relayPool: relayPool)
        let slower = await withTaskGroup(of: FeedSourceProfileUpdate?.self) { group in
            for pubkey in slow {
                group.addTask {
                    // A profile with neither a real name nor a picture isn't worth remembering.
                    guard let profile = await service.fetchProfile(pubkey: pubkey),
                          profile.avatarUrl != nil || profile.displayUsername != NostrName.shortNpub(pubkey) else { return nil }
                    return FeedSourceProfileUpdate(pubkey: pubkey, name: profile.displayUsername,
                                                   avatarURL: profile.avatarUrl, lightningAddress: profile.lud16)
                }
            }
            var result: [FeedSourceProfileUpdate] = []
            for await update in group { if let update { result.append(update) } }
            return result
        }
        await MainActor.run { slower.forEach(remember) }
    }

    @MainActor
    private func remember(_ update: FeedSourceProfileUpdate) {
        knownProfiles[update.pubkey] = update
        apply(update)
    }

    @MainActor
    private func apply(_ update: FeedSourceProfileUpdate) {
        updateProfile(pubkey: update.pubkey, username: update.name,
                      avatarUrl: update.avatarURL, lightningAddress: update.lightningAddress)
        var outside = outsidePosts
        var changed = false
        for (id, post) in outside where post.pubkey == update.pubkey {
            if post.username != update.name { outside[id]?.username = update.name; changed = true }
            if let avatar = update.avatarURL, post.avatarUrl != avatar { outside[id]?.avatarUrl = avatar; changed = true }
        }
        if changed { outsidePosts = outside }
    }
}

// MARK: - Zap Errors

enum ZapError: LocalizedError {
    case noLightningAddress
    case lnurlFetchFailed
    case invoiceFetchFailed
    case amountBelowMinimum(Int)
    case amountAboveMaximum(Int)
    case invoiceAmountMismatch

    var errorDescription: String? {
        switch self {
        case .noLightningAddress: return "Creator hasn't set up a lightning address"
        case .lnurlFetchFailed:   return "Could not reach creator's wallet"
        case .invoiceFetchFailed: return "Could not get a payment invoice"
        case .amountBelowMinimum(let s): return "This creator's minimum zap is \(s) sats — pick a higher amount"
        case .amountAboveMaximum(let s): return "This creator's maximum zap is \(s) sats — pick a lower amount"
        case .invoiceAmountMismatch: return "This creator's wallet asked for a different amount, so nothing was paid."
        }
    }
}
