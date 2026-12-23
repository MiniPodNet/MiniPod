package net.minipod.android.presentation.feed

import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.core.audio.PlaybackState
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.feed.BookmarkSnapshot
import net.minipod.android.core.feed.FeedSelection
import net.minipod.android.core.feed.FeedSource
import net.minipod.android.core.nostr.ContactListManager
import net.minipod.android.core.nostr.CustomFeedConfig
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.MPDeletedClips
import net.minipod.android.core.nostr.MPReportedClips
import net.minipod.android.core.nostr.MiniPicksConfig
import net.minipod.android.core.nostr.NWCManager
import net.minipod.android.core.nostr.NostrActions
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.textUpTo
import net.minipod.android.core.services.BlockList
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.MiniPicksListenHistory
import net.minipod.android.core.services.ProfileService
import net.minipod.android.core.services.ReactionsService
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.presentation.mp.MPClipFilters
import net.minipod.android.presentation.mp.MPStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

enum class FeedFilter { MiniPicks, Following, Global, Custom }
enum class FeedStatus { Idle, Loading, Loaded, LoadingMore, Empty, Failed }
enum class ClipSort(val title: String) { Newest("Newest"), Oldest("Oldest"), MostLiked("Most liked") }

data class FeedUiState(
    val posts: List<AudioPost> = emptyList(),
    val currentIndex: Int = 0,
    val status: FeedStatus = FeedStatus.Idle,
    val error: String? = null,
    // MiniPicks is the launch feed: the curator npub's audio posts, newest first.
    val selection: FeedSelection = FeedSelection(),
    val hasMore: Boolean = true,
    val pendingCount: Int = 0,
    val clipSort: ClipSort = ClipSort.Newest,
    /** MiniPicks only: every clip has been heard. The heard clips show, and nothing starts. */
    val miniPicksCaughtUp: Boolean = false,
    /** The same for the other feeds and mixes. */
    val feedCaughtUp: Boolean = false,
    /** Bumped when something outside the list (a hidden clip, the filters) changes what shows. */
    val revision: Int = 0,
    /** Looking further back for clips that match the filters. */
    val looking: Boolean = false
) {
    val currentPost: AudioPost? get() = posts.getOrNull(currentIndex)
    val isLoading: Boolean get() = status == FeedStatus.Loading
    val activeFilter: FeedFilter get() = FeedFilter.entries.firstOrNull { it in selection.active } ?: FeedFilter.MiniPicks
    val repliesEnabled: Set<FeedFilter> get() = selection.replies
}

/** The feed, its playback and its actions. Mirrors iOS FeedViewModel. */
class FeedViewModel(
    context: Context,
    private val feedSource: FeedSource,
    private val feedService: FeedService,
    val audioPlayer: AudioPlayer,
    private val relayPool: RelayPool,
    private val profileService: ProfileService,
    private val reactionsService: ReactionsService,
    private val keyManager: KeyManager,
    private val nwcManager: NWCManager,
    private val httpClient: OkHttpClient,
    private val gson: Gson,
    private val blockList: BlockList,
    private val listenHistory: MiniPicksListenHistory,
    private val contactList: ContactListManager
) : ViewModel() {

    private companion object {
        const val SILENT_KEY = "mp.silentClips"
        const val PAGE = 20
        const val ENOUGH_MATCHES = 10
        const val FEEDS_KEY = "feeds"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _uiState = MutableStateFlow(FeedUiState())
    val uiState: StateFlow<FeedUiState> = _uiState
    private val state get() = _uiState.value
    private fun update(block: (FeedUiState) -> FeedUiState) { _uiState.value = block(_uiState.value) }

    /** A like, repost or save that didn't reach any relay, for the screen to show. */
    private val _actionError = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val bookmarkError: SharedFlow<String> = _actionError

    /** Set while a reply is being recorded: the feed doesn't move on underneath it. */
    var suppressAutoAdvance = false

    /** Hides clips the listener filtered out (topic, language, time). They stay loaded. */
    private var filters = MPClipFilters()

    fun setFilters(value: MPClipFilters) {
        if (value == filters) return
        filters = value
        resetDig()
        update { it.copy(revision = it.revision + 1) }
        leaveHiddenClip()
        digIfFew()
    }

    private val hiddenIds = mutableSetOf<String>()

    fun isVisible(post: AudioPost): Boolean =
        // Topics and languages are for public clips; a friend's clip always shows.
        post.id !in hiddenIds && (post.isFriendsOnly || !MPDeletedClips.contains(post.id) && !MPReportedClips.contains(post.id) &&
            filters.matches(post))

    private var bookmarks = BookmarkSnapshot()
    private var bookmarksLoaded = false
    private var bookmarkJob: Deferred<Boolean>? = null
    private val failedIds = mutableSetOf<String>()
    private val markedThisSession = mutableSetOf<String>()

    /** Until the first feed has loaded after the app was opened. */
    private var isLaunchLoad = true
    /** The feed opened without starting; nothing starts until a tap. */
    private var waitsForTap = false
    /**
     * Set by the screen: false while another page is open (Speak, a private chat, Profile) or an
     * alert is opening the chats. A feed that loads then stays silent until the listener plays it.
     */
    var mayStartByItself: () -> Boolean = { true }
    private var continuationPages = 0
    private var continueAfterPage = false
        set(value) { field = value; audioPlayer.setFindingNext(value) }
    private var emptyPages = 0
    private var isLoadingMore = false
    private var oldestTimestamp: Long? = null
    /** Bumped on every reset, so a slow fetch for an old feed can't land in the new one. */
    private var generation = 0
    private var playingId: String? = null
    private var loadJob: Job? = null
    private var countingPending = false

    // MPStore is set up in MiniPodApp.onCreate, before any screen exists.
    private val silentPrefs = net.minipod.android.presentation.mp.MPStore.prefs
    private var silentIds: Set<String> = silentPrefs.getStringSet(SILENT_KEY, emptySet()).orEmpty().toSet()

    init {
        audioPlayer.onPlaybackEnded = { handlePlaybackEnd() }
        audioPlayer.onPlaybackFailed = { skipFailed() }
        audioPlayer.onNextCommand = { navigateNext() }
        audioPlayer.onPreviousCommand = { navigatePrevious() }
        audioPlayer.onSilentClip = { id -> viewModelScope.launch { markSilent(id) } }
        // New clips can arrive in bursts; counting them a few times a second is plenty.
        feedSource.onPendingChanged = {
            viewModelScope.launch {
                if (countingPending) return@launch
                countingPending = true
                delay(400)
                countingPending = false
                refreshPendingCount()
            }
        }

        viewModelScope.launch { audioPlayer.state.collect { markListenedIfThresholdMet(it) } }
        // Following or unfollowing updates the feed in place.
        viewModelScope.launch {
            contactList.followedPubkeys.drop(1).collect { if (state.selection.isActive(FeedFilter.Following)) followsChanged() }
        }
        // Blocking someone removes their posts from the feed at once.
        viewModelScope.launch { blockList.blocked.drop(1).collect { applyBlockFilter(it) } }
        // Saved posts belong to one account.
        viewModelScope.launch {
            keyManager.publicKeyHex.drop(1).collect {
                bookmarkJob?.cancel(); bookmarkJob = null
                bookmarks = BookmarkSnapshot(); bookmarksLoaded = false
                forgetFriendClips()
                update { s -> s.copy(posts = s.posts.map { it.copy(isBookmarked = false, isLiked = false, isReposted = false, isZapped = false) }) }
                loadEngagement(state.posts.map { it.id })
            }
        }
        viewModelScope.launch {
            restoreLastFeeds()
            relayPool.connectedCount.collect { count ->
                if (count <= 0) return@collect
                if (state.posts.isEmpty()) {
                    if (state.status != FeedStatus.Loading && state.status != FeedStatus.LoadingMore) loadInitialFeed()
                } else if (continueAfterPage) loadMore()
            }
        }
    }

    // region Loading

    /** Opens the feed (or mix) used last; MiniPicks the first time. */
    private suspend fun restoreLastFeeds() {
        val saved = MPStore.ids(FEEDS_KEY).mapNotNull { name -> FeedFilter.entries.firstOrNull { it.name == name } }.toSet()
        if (saved.isEmpty()) return
        // The saved key loads in the background at launch.
        val signedIn = FeedFilter.Following !in saved ||
            withTimeoutOrNull(1_500) { keyManager.isLoggedIn.first { it } } == true
        val usable = saved - if (signedIn) setOf(FeedFilter.Custom) else setOf(FeedFilter.Custom, FeedFilter.Following)
        if (usable.isNotEmpty()) update { it.copy(selection = FeedSelection(usable)) }
    }

    private fun rememberFeeds() = MPStore.saveIds(FEEDS_KEY, state.selection.active.map { it.name })

    fun loadInitialFeed() {
        when (state.status) { FeedStatus.Loading, FeedStatus.LoadingMore, FeedStatus.Loaded -> return; else -> Unit }
        val gen = generation
        update { it.copy(status = FeedStatus.Loading, error = null) }
        loadJob = viewModelScope.launch {
            // Cache first: the saved feed shows at once, then what the relays return is folded in.
            val blocked = blockList.blocked.value
            val cached = feedSource.loadCachedPosts(state.selection).filterNot { it.pubkey in blocked }
            if (gen != generation) return@launch
            firstFetch = gen
            if (cached.isNotEmpty()) { applyFresh(cached, save = false, autoplay = false); placeFriendClips() }
            playFirst?.let { playFirst = null; putAndPlay(it) }

            if (!waitForRelay()) {
                if (gen != generation) return@launch
                firstFetch = null
                if (state.posts.isEmpty()) update {
                    it.copy(status = FeedStatus.Failed, error = "No relays connected. Check your network and try again.")
                } else if (playingId == null) autoStart()
                placeFriendClips()
                return@launch
            }
            val fetched = fetchPage(null)
            if (gen != generation) return@launch
            firstFetch = null
            when {
                state.posts.isNotEmpty() -> mergeIntoShown(fetched)
                fetched.isEmpty() -> update { it.copy(status = FeedStatus.Empty, hasMore = false) }
                else -> applyFresh(fetched, save = true)
            }
            placeFriendClips()
            digIfFew()
            // Slow relays answer a moment later. While nobody has started a clip, what they found goes
            // straight in, once, rather than waiting behind "N new" above an older clip.
            delay(4_000)
            if (gen == generation && playingId == null && state.pendingCount > 0) applyPending(play = false)
        }
    }

    /** Folds a fetch into a feed already on screen without moving the listener. */
    private fun mergeIntoShown(fetched: List<AudioPost>) {
        val untouched = playingId == null
        if (fetched.isEmpty()) { if (untouched) autoStart(); return }
        val shown = state.posts.map { it.id }.toSet()
        // With only friends' clips on screen so far, nothing public is "new": it all goes in.
        val newest = publicOnly(state.posts).maxOfOrNull { it.timestamp } ?: Long.MAX_VALUE
        val unseen = fetched.filter { it.id !in shown }
        if (newest == Long.MAX_VALUE && unseen.isNotEmpty()) { update { it.copy(hasMore = true) }; emptyPages = 0 }

        if (untouched) {
            // Nobody has started a clip yet: put the newest first and start there.
            setPosts(state.posts + unseen)
            save()
            startLive()
            autoStart()
            enrich(unseen)
            return
        }
        feedSource.addPending(unseen.filter { it.timestamp > newest })
        val older = unseen.filter { it.timestamp <= newest }
        if (older.isNotEmpty()) {
            setPosts(state.posts + older)
            enrich(older)
        }
        save()
    }

    private fun applyFresh(loaded: List<AudioPost>, save: Boolean, autoplay: Boolean = true) {
        setPosts(loaded, keepCurrent = false)
        startFromTheTop()
        update { it.copy(status = FeedStatus.Loaded, hasMore = true, pendingCount = 0, error = null) }
        emptyPages = 0
        if (save) save()
        startLive()
        if (autoplay) autoStart()
        enrich(loaded)
    }

    private fun save() {
        val posts = publicOnly(state.posts)
        val selection = state.selection
        viewModelScope.launch { feedSource.saveCachedPosts(posts.sortedByDescending { it.timestamp }, selection) }
    }

    private fun startLive() {
        val since = publicOnly(state.posts).maxOfOrNull { it.timestamp }
        viewModelScope.launch { feedSource.startPendingUpdates(state.selection, since) }
    }

    /** Sets the list in the chosen order, keeping the playing clip as the current one. */
    private fun setPosts(posts: List<AudioPost>, keepCurrent: Boolean = true) {
        val currentId = if (keepCurrent) state.currentPost?.id else null
        val sorted = sorted(posts.distinctBy { it.id }, state.clipSort)
        // (A clip opened from search or a link can be old: paging ignores it.)
        val public = publicOnly(sorted).filter { it.id !in onTop && it.id !in dug }
        oldestTimestamp = public.filter { it.replyToId == null }.minOfOrNull { it.timestamp } ?: public.minOfOrNull { it.timestamp }
        val index = sorted.indexOfFirst { it.id == currentId }
        update { it.copy(posts = sorted, currentIndex = if (index >= 0) index else it.currentIndex.coerceIn(0, maxOf(sorted.size - 1, 0))) }
    }

    /** Where a clip stands in the newest-first list when that isn't its own time (see [startFromTheTop]). */
    private val placed = HashMap<String, Double>()
    /** Clips put on top from search, a link or Ask. */
    private val onTop = HashSet<String>()
    private fun placeOf(post: AudioPost) = placed[post.id] ?: post.timestamp.toDouble()

    /**
     * The feed starts on the newest clip not heard yet. Clips above it that won't play (heard, or no
     * longer working) move below this page, so what plays is always the first card. With nothing left
     * to hear, the first card is the current one. False when nothing can start by itself.
     */
    private fun startFromTheTop(): Boolean {
        val posts = state.posts
        val at = posts.indexOfFirst(::startsByItself)
        if (at < 0) {
            update { it.copy(currentIndex = it.posts.indexOfFirst(::isVisible).coerceAtLeast(0)) }
            return false
        }
        if (at == 0 || state.clipSort != ClipSort.Newest) {
            update { it.copy(currentIndex = at) }
            return true
        }
        val below = posts.filter { it.id !in onTop }.minOf(::placeOf) - 0.5
        posts.take(at).forEach { onTop.remove(it.id); placed[it.id] = below }
        val start = posts[at].id
        val list = sorted(posts, state.clipSort)
        update { it.copy(posts = list, currentIndex = list.indexOfFirst { p -> p.id == start }) }
        return true
    }

    private fun sorted(posts: List<AudioPost>, sort: ClipSort) = when (sort) {
        ClipSort.Newest -> posts.sortedWith(compareByDescending<AudioPost> { placeOf(it) }.thenByDescending { it.timestamp })
        ClipSort.Oldest -> posts.sortedBy { it.timestamp }
        ClipSort.MostLiked -> posts.sortedWith(compareByDescending<AudioPost> { it.likes }.thenByDescending { it.timestamp })
    }

    fun setClipSort(sort: ClipSort) {
        update { it.copy(clipSort = sort) }
        setPosts(state.posts)
    }

    fun retryLoad() = resetAndReload()

    private fun resetAndReload() {
        generation += 1
        loadJob?.cancel()
        isLoadingMore = false
        continueAfterPage = false
        failedIds.clear()
        placed.clear()
        onTop.clear()
        dug.clear()
        resetDig()
        playingId = null
        oldestTimestamp = null
        feedSource.stopPendingUpdates()
        update {
            it.copy(posts = emptyList(), currentIndex = 0, status = FeedStatus.Idle, hasMore = true, pendingCount = 0,
                feedCaughtUp = false, error = null)
        }
        loadInitialFeed()
    }

    fun loadMore() {
        if (filters != MPClipFilters()) { viewModelScope.launch { dig() }; return }
        val until = oldestTimestamp ?: return
        if (!state.hasMore || isLoadingMore) return
        viewModelScope.launch { loadPage(until) }
    }

    private suspend fun loadPage(until: Long) {
        isLoadingMore = true
        val gen = generation
        update { it.copy(status = FeedStatus.LoadingMore) }
        val more = fetchPage(until - 1)
        if (gen != generation) return
        isLoadingMore = false

        if (more.isEmpty()) {
            // Also empty when offline or timed out: only the end after repeated empty pages from a
            // working connection.
            if (relayPool.connectedCount.value > 0) {
                emptyPages += 1
                if (emptyPages >= 2) {
                    continueAfterPage = false
                    update { it.copy(hasMore = false) }
                } else if (continueAfterPage) loadMore()
            }
        } else {
            emptyPages = 0
            val shown = state.posts.map { it.id }.toSet()
            val fresh = more.filter { it.id !in shown }
            dug -= more.map { it.id }.toSet()
            setPosts(state.posts + fresh)
            // A page of clips already on screen still moves the cursor, so paging can't stick.
            oldestTimestamp = minOf(oldestTimestamp ?: until, more.minOf { it.timestamp })
            if (continueAfterPage) {
                val next = nextPlayable(state.currentIndex)
                when {
                    isOnCurrent() && next != null -> playIndex(next)
                    isOnCurrent() && state.hasMore && continuationPages < 8 -> {
                        // A whole page of heard clips: keep looking further back.
                        continuationPages += 1
                        loadMore()
                    }
                    else -> continueAfterPage = false
                }
            }
            enrich(fresh)
        }
        if (!isLoadingMore) update { it.copy(status = FeedStatus.Loaded) }
        placeFriendClips()
    }

    // Finding clips that match the filters. The clips on screen are only the newest few, and a topic
    // may have none among them. So with a filter on, the chosen feeds are read further back, heard
    // clips included, and what matches is added.

    /** Clips found this way. They can be much older than the feed's pages, so paging ignores them. */
    private val dug = HashSet<String>()
    private var digs = 0
    private var digCursor: Long? = null
    private var digDone = false

    private fun resetDig() {
        digs += 1
        digCursor = null
        digDone = false
        if (state.looking) update { it.copy(looking = false) }
    }

    private fun digIfFew() {
        if (filters != MPClipFilters() && state.posts.count(::isVisible) < ENOUGH_MATCHES) viewModelScope.launch { dig() }
    }

    private suspend fun dig() {
        // While the feed itself is still on its way, it looks for more when it's there.
        if (digDone || state.looking || state.status == FeedStatus.Idle || state.status == FeedStatus.Loading) return
        val mine = digs
        update { it.copy(looking = true) }
        var added = 0
        var empty = 0
        for (page in 0 until 6) {
            if (added >= ENOUGH_MATCHES || digDone) break
            val got = feedSource.fetchPosts(state.selection, 100, digCursor)
            if (mine != digs) return
            if (got.isEmpty()) {
                // One empty page can be a timeout.
                if (++empty < 2) continue
                digDone = relayPool.connectedCount.value > 0
                break
            }
            empty = 0
            val oldest = got.minOf { it.timestamp }
            digCursor = oldest - 1
            filters.range.seconds?.let { if (oldest < System.currentTimeMillis() / 1000 - it) digDone = true }
            val known = state.posts.map { it.id }.toSet()
            val blocked = blockList.blocked.value
            val fresh = got.filter { it.id !in known && it.pubkey !in blocked && isVisible(it) }.distinctBy { it.id }
            if (fresh.isEmpty()) continue
            added += fresh.size
            dug += fresh.map { it.id }
            setPosts(state.posts + fresh)
            // The filters had hidden the current clip and left nothing: the first match takes its place.
            if (state.currentPost?.let(::isVisible) != true) {
                val index = state.posts.indexOfFirst(::isVisible)
                if (audioPlayer.isFeedPlayback && audioPlayer.state.value.isPlaying) playIndex(index)
                else {
                    // The old clip's position doesn't show on the new card.
                    if (audioPlayer.isFeedPlayback) { audioPlayer.stop(); playingId = null }
                    update { it.copy(currentIndex = index) }
                }
            }
            enrich(fresh)
        }
        update { it.copy(looking = false) }
        if (!continueAfterPage) return
        val next = nextPlayable(state.currentIndex)
        when {
            isOnCurrent() && next != null -> playIndex(next)
            isOnCurrent() && !digDone && continuationPages < 8 -> { continuationPages += 1; viewModelScope.launch { dig() } }
            else -> continueAfterPage = false
        }
    }

    /** One page through the FeedSource; in MiniPicks, the unheard clips (see iOS). */
    private suspend fun fetchPage(until: Long?): List<AudioPost> {
        val selection = state.selection
        val blocked = blockList.blocked.value
        if (selection.active != setOf(FeedFilter.MiniPicks)) {
            update { it.copy(miniPicksCaughtUp = false) }
            return feedSource.fetchPosts(selection, PAGE, until).filterNot { it.pubkey in blocked }
        }
        val unheard = mutableListOf<AudioPost>()
        val tape = mutableListOf<AudioPost>()
        val heard = mutableListOf<AudioPost>()
        val seen = HashSet<String>()
        val isFirst = until == null
        val caughtUpBefore = !isFirst && state.miniPicksCaughtUp
        var cursor = until
        pages@ for (page in 0 until 5) {
            val posts = feedSource.fetchPosts(selection, PAGE, cursor).filterNot { it.pubkey in blocked }
            if (posts.isEmpty()) break
            for (post in posts.sortedByDescending { it.timestamp }) {
                if (!seen.add(post.id)) continue
                if (listenHistory.contains(post)) {
                    // The first page keeps a short tape of recently heard clips to go back to.
                    if (isFirst && tape.size < 10) tape += post
                    if (heard.size < PAGE) heard += post
                    continue
                }
                unheard += post
                if (unheard.size >= PAGE) break@pages
            }
            // Caught up and paging back through heard clips: one page of them is enough.
            if (caughtUpBefore && unheard.isEmpty() && heard.size >= PAGE) break
            cursor = posts.minOf { it.timestamp } - 1
        }
        if (unheard.isEmpty() && (isFirst || caughtUpBefore)) {
            update { it.copy(miniPicksCaughtUp = heard.isNotEmpty()) }
            return heard
        }
        if (isFirst) update { it.copy(miniPicksCaughtUp = false) }
        return if (unheard.isEmpty()) emptyList() else (unheard + tape).sortedByDescending { it.timestamp }
    }

    /** Someone was followed or unfollowed: updates in place, without restarting the clip. */
    private suspend fun followsChanged() {
        if (state.posts.isEmpty()) { resetAndReload(); return }
        if (!state.selection.isActive(FeedFilter.Global)) {
            val followed = contactList.followedPubkeys.value
            val currentId = state.currentPost?.id
            val kept = state.posts.filter {
                it.id == currentId || it.isFriendsOnly || it.replyToId != null || it.pubkey in followed ||
                    (state.selection.isActive(FeedFilter.MiniPicks) && it.pubkey == MiniPicksConfig.OWNER_PUBKEY) ||
                    (state.selection.isActive(FeedFilter.Custom) && it.pubkey in CustomFeedConfig.AUTHOR_PUBKEYS)
            }
            if (kept.size != state.posts.size) setPosts(kept)
        }
        val gen = generation
        val fetched = fetchPage(null)
        if (gen == generation) mergeIntoShown(fetched)
    }

    private fun applyBlockFilter(blocked: Set<String>) {
        val kept = state.posts.filterNot { it.pubkey in blocked }
        if (kept.size == state.posts.size) return
        val currentGone = state.currentPost?.pubkey in blocked
        val wasPlaying = audioPlayer.isActive
        setPosts(kept)
        if (!currentGone) return
        if (kept.isEmpty()) { audioPlayer.stop(); update { it.copy(status = FeedStatus.Empty) }; return }
        if (wasPlaying) playIndex(state.currentIndex) else { audioPlayer.stop(); playingId = null }
    }

    // endregion

    // region Feed selection

    fun setFilter(filter: FeedFilter) = changeSelection(state.selection.only(filter))

    /** Adds or removes a feed from the mix. */
    fun toggleMixed(filter: FeedFilter) = changeSelection(state.selection.mixed(filter))

    private fun changeSelection(next: FeedSelection) {
        if (next == state.selection) return
        update { it.copy(selection = next) }
        // Choosing a feed is a tap, so it always starts.
        isLaunchLoad = false
        waitsForTap = false
        rememberFeeds()
        resetAndReload()
    }

    fun toggleReplies(filter: FeedFilter) {
        update { it.copy(selection = it.selection.toggleReplies(filter)) }
        resetAndReload()
    }

    fun setRepliesForAll(on: Boolean) {
        update { it.copy(selection = it.selection.repliesForAll(on)) }
        resetAndReload()
    }

    // endregion

    // region New clips

    /** Counts only clips the listener would get: not on screen, blocked or already heard. */
    private fun refreshPendingCount() {
        val shown = state.posts.map { it.id }.toSet()
        val blocked = blockList.blocked.value
        val count = feedSource.peekPending().count {
            it.id !in shown && it.pubkey !in blocked && !listenHistory.contains(it) && isVisible(it)
        } + newFriendClips().size
        update { it.copy(pendingCount = count) }
    }

    fun applyPending(play: Boolean = true) {
        val blocked = blockList.blocked.value
        val fresh = feedSource.consumePending(state.posts.map { it.id }.toSet())
            .filter { it.pubkey !in blocked && !listenHistory.contains(it) } + newFriendClips()
        if (fresh.isEmpty()) return
        setPosts(state.posts + fresh)
        startFromTheTop()
        update { it.copy(feedCaughtUp = false, miniPicksCaughtUp = false, pendingCount = 0) }
        save()
        startLive()
        if (play) playIndex(state.currentIndex)
        enrich(fresh)
    }

    // endregion

    // region Clips for Friends

    /**
     * Clips friends shared, from the private inbox. Part of Follow, but kept apart from public
     * clips: never saved with the feed and never asked about on relays.
     */
    private var friendClips: List<AudioPost> = emptyList()
    /** The friend's clip to play as soon as Follow opens, before its public clips have loaded. */
    private var playFirst: String? = null
    /** The load whose public clips haven't arrived yet. */
    private var firstFetch: Int? = null

    private fun publicOnly(posts: List<AudioPost>) = posts.filter { !it.isFriendsOnly }
    private fun isMine(post: AudioPost) = post.pubkey == keyManager.publicKeyHex.value

    fun showFriendClips(clips: List<AudioPost>) {
        if (clips == friendClips) return
        // Your own clip leaves the list only when you delete it, here or on another device. Sent again to
        // a friend who missed it, it's still there: the new copy has the same second.
        val gone = (friendClips + state.posts.filter { it.isFriendsOnly }).filter { isMine(it) && !it.staysIn(clips) }.map { it.id }.toSet()
        friendClips = clips
        if (gone.isNotEmpty()) dropClips(gone)
        placeFriendClips()
    }

    /** A newer copy of the Friends clip that's current: one card is enough. */
    private fun isCurrentCopy(post: AudioPost) = state.currentPost?.let { it.isFriendsOnly && post.staysIn(listOf(it)) } == true

    /** Deleted clips leave at once, even the playing one: the next clip takes its place. */
    private fun dropClips(gone: Set<String>) {
        val posts = state.posts
        if (posts.none { it.id in gone }) return
        val wasCurrent = state.currentPost?.id in gone
        val index = state.currentIndex
        fun stays(p: AudioPost) = p.id !in gone && isVisible(p)
        val next = if (wasCurrent) posts.drop(index + 1).firstOrNull(::stays) ?: posts.take(index).lastOrNull(::stays) else state.currentPost
        val wasPlaying = wasCurrent && audioPlayer.isActive
        if (wasCurrent) { audioPlayer.stop(); playingId = null }
        setPosts(posts.filter { it.id !in gone })
        val at = state.posts.indexOfFirst { it.id == next?.id }
        update { it.copy(currentIndex = at.coerceAtLeast(0), status = if (it.posts.isEmpty() && it.status == FeedStatus.Loaded) FeedStatus.Empty else it.status) }
        if (wasPlaying && at >= 0) playIndex(at)
    }

    /** Another account took over: the last one's private clips leave the screen and the player. */
    private fun forgetFriendClips() {
        friendClips = emptyList()
        playFirst = null
        val kept = publicOnly(state.posts)
        if (kept.size == state.posts.size) return
        if (state.currentPost?.isFriendsOnly == true) { audioPlayer.stop(); playingId = null }
        setPosts(kept)
        refreshPendingCount()
    }

    /** Unheard friends' clips newer than everything shown: they wait behind "1 new", like public ones. */
    private fun newFriendClips(): List<AudioPost> {
        if (!state.selection.isActive(FeedFilter.Following) || state.posts.isEmpty()) return emptyList()
        val shown = state.posts.map { it.id }.toSet()
        val top = state.posts.maxOf { it.timestamp }
        return friendClips.filter { it.timestamp > top && it.id !in shown && !listenHistory.contains(it) && !isMine(it) }
    }

    /** Puts friends' clips among the public ones by time, keeping the playing clip where it is. */
    private fun placeFriendClips() {
        val wanted = if (state.selection.isActive(FeedFilter.Following) && keyManager.isLoggedIn.value) friendClips else emptyList()
        val untouched = playingId == null
        if (state.posts.isEmpty()) {
            // Still loading: they're placed once the public clips are there.
            if (wanted.isEmpty() || state.status !in setOf(FeedStatus.Empty, FeedStatus.Failed, FeedStatus.Loaded)) return
            setPosts(wanted, keepCurrent = false)
            update { it.copy(currentIndex = 0, status = FeedStatus.Loaded, hasMore = false, error = null) }
            autoStart()
            return
        }
        val known = wanted.associateBy { it.id }
        val shown = state.posts.map { it.id }.toSet()
        val waiting = if (untouched) emptySet() else newFriendClips().map { it.id }.toSet()
        // Older than the public clips loaded so far: they come with those pages.
        val oldest = if (state.hasMore) oldestTimestamp ?: 0 else 0
        val added = wanted.filter { it.id !in shown && it.id !in waiting && it.timestamp >= oldest && !isCurrentCopy(it) }
        val currentId = state.currentPost?.id
        val merged = state.posts.mapNotNull { if (!it.isFriendsOnly) it else known[it.id] ?: it.takeIf { p -> p.id == currentId } } + added
        if (merged != state.posts) {
            setPosts(merged)
            // While the newest public clips are still on their way, they start the feed.
            if (untouched && !waitsForTap && firstFetch == null && added.any(::startsByItself)) autoStart()
        }
        refreshPendingCount()
    }

    /** Goes to a friend's clip in Follow and plays it. */
    fun playFriendClip(id: String) {
        if (friendClips.none { it.id == id }) return
        if (state.selection.isActive(FeedFilter.Following)) putAndPlay(id)
        else { playFirst = id; setFilter(FeedFilter.Following) }
    }

    private fun putAndPlay(id: String) {
        if (state.posts.none { it.id == id }) {
            val clip = friendClips.firstOrNull { it.id == id } ?: return
            setPosts(state.posts + clip)
            update { it.copy(status = FeedStatus.Loaded) }
        }
        refreshPendingCount()
        val index = state.posts.indexOfFirst { it.id == id }
        if (isOnCurrent() && state.currentPost?.id == id && audioPlayer.isFeedPlayback && audioPlayer.state.value.isPlaying) return
        playIndex(index)
    }

    // endregion

    // region Starting by itself

    /** Whether a clip may play without a tap: not one already heard, failed or hidden. */
    private fun startsByItself(post: AudioPost) =
        !(post.isFriendsOnly && isMine(post)) && isVisible(post) && post.id !in failedIds && post.id !in silentIds && !listenHistory.contains(post)

    // Videos with no sound. Remembered on this phone, marked "No audio" on their card,
    // and skipped when the feed plays on by itself.

    fun isSilent(post: AudioPost): Boolean = post.id in silentIds

    private fun markSilent(id: String) {
        if (id in silentIds) return
        silentIds = silentIds + id
        silentPrefs.edit().putStringSet(SILENT_KEY, silentIds.toList().takeLast(500).toSet()).apply()
        update { it.copy(revision = it.revision + 1) }
        // The silent clip is playing now: move on, as with a clip that fails.
        if (audioPlayer.isFeedPlayback && state.currentPost?.id == id && !suppressAutoAdvance) {
            failedIds.add(id)
            advance()
        }
    }

    /**
     * Starts the newest clip that hasn't been heard. Opening the app starts MiniPicks and Follow
     * only: Global is whatever strangers post, so it waits for a tap. It also waits when another
     * app is already playing.
     */
    private fun autoStart() {
        val atLaunch = isLaunchLoad
        isLaunchLoad = false
        if (atLaunch && (state.selection.isActive(FeedFilter.Global) || (audioManager.isMusicActive && !audioPlayer.isActive))) waitsForTap = true
        // Another clip is playing (someone's profile, a reply): the feed doesn't talk over it.
        if (!mayStartByItself() || AudioPlayer.othersActive(audioPlayer)) waitsForTap = true
        if (startFromTheTop()) {
            if (!waitsForTap) playIndex(state.currentIndex)
            return
        }
        // MiniPicks already looked back for unheard clips when it loaded.
        if (waitsForTap || state.selection.active == setOf(FeedFilter.MiniPicks)) return
        viewModelScope.launch { startOlderUnheard() }
    }

    /** Everything loaded has been heard: looks a few pages back for a clip that hasn't. */
    private suspend fun startOlderUnheard() {
        val gen = generation
        for (i in 0 until 4) {
            val until = oldestTimestamp
            if (!state.hasMore || until == null || isLoadingMore) break
            loadPage(until)
            if (gen != generation || playingId != null) return
            if (!mayStartByItself() || AudioPlayer.othersActive(audioPlayer)) { waitsForTap = true; return }
            if (state.posts.any(::startsByItself)) { startFromTheTop(); playIndex(state.currentIndex); return }
        }
        update { it.copy(feedCaughtUp = it.posts.isNotEmpty()) }
    }

    // endregion

    // region Playback

    fun isHeard(post: AudioPost): Boolean = listenHistory.contains(post)

    /** Plays the clip, as when its play button is tapped; the loaded clip pauses or resumes. */
    fun play(postId: String) {
        val index = state.posts.indexOfFirst { it.id == postId }
        if (index < 0) return
        if (index == state.currentIndex && isOnCurrent() && audioPlayer.state.value.currentPostId == postId && audioPlayer.isFeedPlayback) {
            audioPlayer.togglePlayPause()
            return
        }
        playIndex(index)
    }

    private fun playIndex(index: Int) {
        val post = state.posts.getOrNull(index) ?: return
        continueAfterPage = false
        continuationPages = 0
        isLaunchLoad = false
        waitsForTap = false
        playingId = post.id
        update { it.copy(currentIndex = index) }
        val next = generateSequence(nextPlayable(index)) { nextPlayable(it) }.take(2).map { state.posts[it] }.toList()
        audioPlayer.playFeed(post, next)
        // Fresh counts for the clip being listened to.
        loadEngagement(listOf(post.id))
        if (index >= state.posts.size - 5) loadMore()
    }

    private fun isOnCurrent() = playingId != null && playingId == state.currentPost?.id

    private fun nextPlayable(after: Int): Int? =
        state.posts.indices.firstOrNull { it > after && startsByItself(state.posts[it]) }

    fun navigateNext() {
        // The next clip on screen, heard or not: pressing Next is the listener's choice.
        val next = state.posts.indices.firstOrNull { it > state.currentIndex && isVisible(state.posts[it]) }
        if (next != null) playIndex(next) else loadMore()
    }

    fun navigatePrevious() {
        val previous = state.posts.indices.lastOrNull { it < state.currentIndex && isVisible(state.posts[it]) }
        if (previous != null) playIndex(previous) else if (state.currentPost != null) audioPlayer.restartCurrent()
    }

    private fun handlePlaybackEnd() {
        if (!audioPlayer.isFeedPlayback || !isOnCurrent() || suppressAutoAdvance) return
        markCurrentListened()
        advance()
    }

    private fun skipFailed() {
        if (!audioPlayer.isFeedPlayback) return
        val current = state.currentPost ?: return
        if (failedIds.add(current.id)) advance()
    }

    private fun advance() {
        val next = nextPlayable(state.currentIndex)
        if (next != null) { playIndex(next); return }
        if (if (filters == MPClipFilters()) !state.hasMore else digDone) return
        continueAfterPage = true
        loadMore()
    }

    /** A clip counts as heard after 10 seconds, or 80% of a very short one. */
    private fun markListenedIfThresholdMet(playback: PlaybackState) {
        if (!playback.isPlaying || !audioPlayer.isFeedPlayback) return
        val post = state.currentPost ?: return
        if (playback.currentPostId != post.id || post.id in markedThisSession) return
        val duration = if (post.duration > 0) post.duration * 1000L else playback.durationMs
        val threshold = if (duration > 0) minOf(10_000L, (duration * 0.8).toLong()) else 10_000L
        if (playback.positionMs < threshold) return
        markedThisSession += post.id
        if (!listenHistory.contains(post)) listenHistory.markListened(post)
    }

    private fun markCurrentListened() {
        val post = state.currentPost ?: return
        if (audioPlayer.state.value.currentPostId != post.id) return
        listenHistory.markListened(post)
        markedThisSession += post.id
    }

    /** "Not interested": gone for this session. */
    fun hide(id: String) { hiddenIds += id; clipWasHidden(id) }

    /** A clip was just hidden: redraw, and if it was the current one move to the next. */
    fun clipWasHidden(id: String) {
        update { it.copy(revision = it.revision + 1) }
        if (state.currentPost?.id != id) return
        val index = state.currentIndex
        val next = state.posts.indices.firstOrNull { it > index && isVisible(state.posts[it]) }
            ?: state.posts.indices.lastOrNull { it < index && isVisible(state.posts[it]) }
        when {
            next == null -> audioPlayer.stop()
            audioPlayer.isActive -> playIndex(next)
            else -> { audioPlayer.stop(); playingId = null; update { it.copy(currentIndex = next) } }
        }
    }

    /** After a filter change, moves off a clip the filters now hide. */
    private fun leaveHiddenClip() {
        val current = state.currentPost ?: return
        if (isVisible(current)) return
        val index = state.posts.indexOfFirst(::isVisible)
        if (index >= 0) playIndex(index)
    }

    fun togglePlayback() {
        val post = state.currentPost ?: return
        // After a reply or search clip played on its own, this goes back to the feed's clip.
        if (audioPlayer.state.value.currentPostId != post.id || !audioPlayer.isFeedPlayback) playIndex(state.currentIndex)
        else audioPlayer.togglePlayPause()
    }

    fun togglePostPlayback(post: AudioPost) = audioPlayer.toggle(post.audioUrl, post.id)

    fun seekTo(fraction: Float) = audioPlayer.seekTo(fraction)
    fun toggleMute() = audioPlayer.setMuted(!audioPlayer.state.value.isMuted)

    // endregion

    // region Actions

    /**
     * When the listener last acted on a clip. Counts read from relays just after may not include
     * it yet, so they're not used for a minute.
     */
    private val touchedAt = mutableMapOf<String, Long>()
    private fun touch(id: String) { touchedAt[id] = System.currentTimeMillis() }

    /** Likes and reposts sent this session, so they can be taken back. */
    private val sentActions = mutableMapOf<String, String>()

    /** Publishes and waits for a relay to accept, or takes it back with a NIP-09 deletion. */
    private suspend fun sendOrTakeBack(send: Boolean, postId: String, kinds: List<Int>, make: suspend (EventSigner) -> NostrEvent): Boolean =
        runCatching {
            val signer = keyManager.makeSigner().getOrThrow()
            val key = "${kinds[0]}:${signer.publicKeyHex}:$postId"
            if (send) {
                val event = make(signer)
                if (!relayPool.publishConfirmed(event)) return false
                sentActions[key] = event.id
                return true
            }
            // Every one this account sent for the clip, from any app, or it would stay liked.
            val targets = relayPool.query(
                listOf(NostrFilter(authors = listOf(signer.publicKeyHex), kinds = kinds, limit = 20, e = listOf(postId))), 4_000, 0.8f
            ).map { it.id to it.kind }.toMutableList()
            sentActions[key]?.let { sent -> if (targets.none { it.first == sent }) targets += sent to (if (kinds.size > 1) kinds.last() else kinds[0]) }
            if (targets.isEmpty()) return false
            if (!relayPool.publishConfirmed(NostrActions.deletion(targets, signer))) return false
            sentActions.remove(key)
            true
        }.getOrDefault(false)

    private fun post(id: String) = state.posts.firstOrNull { it.id == id } ?: _outsidePosts.value[id]

    // Clips shown outside the feed (Profile, a person's page) act like feed clips: likes,
    // reposts, zaps and saves go through here, so the counts match everywhere.
    private val _outsidePosts = MutableStateFlow<Map<String, AudioPost>>(emptyMap())
    val outsidePosts: StateFlow<Map<String, AudioPost>> = _outsidePosts

    /** Lets the feed act on a clip it doesn't show. Fresh counts replace old ones unless just changed here. */
    /** A clip from search, a link or Ask: put on top of Home and played in the cassette card. */
    fun insertPreviewPost(post: AudioPost) {
        if (state.posts.none { it.id == post.id }) {
            // On top, and it stays there when more clips load.
            onTop += post.id
            placed[post.id] = maxOf(System.currentTimeMillis() / 1000.0, state.posts.maxOfOrNull(::placeOf) ?: 0.0) + 1
            update { it.copy(posts = listOf(post) + it.posts, currentIndex = 0, status = FeedStatus.Loaded) }
        }
        val index = state.posts.indexOfFirst { it.id == post.id }
        if (index >= 0) playIndex(index)
        loadEngagement(listOf(post.id))
    }

    /** Puts a clip first without playing it. */
    fun placeOnTop(post: AudioPost) {
        if (state.posts.any { it.id == post.id }) return
        val current = state.posts.getOrNull(state.currentIndex)?.id
        onTop += post.id
        placed[post.id] = maxOf(System.currentTimeMillis() / 1000.0, state.posts.maxOfOrNull(::placeOf) ?: 0.0) + 1
        update { s -> (listOf(post) + s.posts).let { l -> s.copy(posts = l, currentIndex = l.indexOfFirst { it.id == current }.coerceAtLeast(0), status = FeedStatus.Loaded) } }
        loadEngagement(listOf(post.id))
    }

    /** The first load has finished, so a clip put on top now won't be replaced by it. */
    val firstLoadDone: Boolean
        get() = firstFetch == null && state.status != FeedStatus.Idle && state.status != FeedStatus.Loading

    fun track(post: AudioPost) {
        if (state.posts.any { it.id == post.id }) return
        val recent = (touchedAt[post.id] ?: 0L) > System.currentTimeMillis() - 30_000
        if (recent && post.id in _outsidePosts.value) return
        _outsidePosts.value = _outsidePosts.value + (post.id to post)
    }

    /** The clip as the feed knows it now (after a like here or elsewhere). */
    fun livePost(id: String): AudioPost? = state.posts.firstOrNull { it.id == id } ?: _outsidePosts.value[id]

    fun toggleLike(postId: String) {
        val post = post(postId) ?: return
        val liked = !post.isLiked
        fun apply(on: Boolean) = updatePost(postId) { it.copy(isLiked = on, likes = maxOf(0, it.likes + if (on) 1 else -1)) }
        touch(postId)
        apply(liked)
        viewModelScope.launch {
            val done = sendOrTakeBack(liked, postId, listOf(NostrKind.REACTION)) { NostrActions.reaction(postId, post.pubkey, it) }
            touch(postId)
            if (done || post(postId)?.isLiked != liked) return@launch
            apply(!liked)
            _actionError.emit(if (liked) "Couldn't send your like. Try again" else "Couldn't take back your like. Try again")
        }
    }

    fun toggleRepost(postId: String) {
        val post = post(postId) ?: return
        val reposted = !post.isReposted
        fun apply(on: Boolean) = updatePost(postId) { it.copy(isReposted = on, reposts = maxOf(0, it.reposts + if (on) 1 else -1)) }
        touch(postId)
        apply(reposted)
        viewModelScope.launch {
            val done = sendOrTakeBack(reposted, postId, listOf(NostrKind.REPOST, NostrKind.GENERIC_REPOST)) {
                NostrActions.repost(requireNotNull(post.nostrEvent), "wss://relay.primal.net", it, gson)
            }
            touch(postId)
            if (done || post(postId)?.isReposted != reposted) return@launch
            apply(!reposted)
            _actionError.emit(if (reposted) "Couldn't repost. Try again" else "Couldn't take back your repost. Try again")
        }
    }

    fun toggleBookmark(postId: String) {
        val post = post(postId) ?: return
        val saved = !post.isBookmarked
        touch(postId)
        updatePost(postId) { it.copy(isBookmarked = saved, saves = maxOf(0, it.saves + if (saved) 1 else -1)) }
        viewModelScope.launch {
            suspend fun undo() {
                updatePost(postId) { it.copy(isBookmarked = !saved, saves = post.saves) }
                _actionError.emit("Couldn't update your saved clips. Try again")
            }
            // Publishing replaces the whole list, so it must never be built from one that didn't load.
            val signer = keyManager.makeSigner().getOrNull()
            if (signer == null || !ensureBookmarks()) { undo(); return@launch }
            val before = bookmarks
            val tags = bookmarks.tags.filterNot { it.firstOrNull() == "e" && it.getOrNull(1) == postId } +
                if (saved) listOf(listOf("e", postId)) else emptyList()
            bookmarks = bookmarks.copy(tags = tags)
            val done = runCatching {
                relayPool.publishConfirmed(
                    signer.sign(UnsignedEvent(signer.publicKeyHex, System.currentTimeMillis() / 1000, NostrKind.BOOKMARK_LIST, tags, before.content))
                )
            }.getOrDefault(false)
            touch(postId)
            if (!done) { bookmarks = before; undo() }
        }
    }

    /** Loads the bookmark list once. Returns false if it couldn't be confirmed. */
    private suspend fun ensureBookmarks(): Boolean {
        if (bookmarksLoaded) return true
        val pubkey = keyManager.publicKeyHex.value
        if (!keyManager.isLoggedIn.value || pubkey.isEmpty()) return false
        val job = bookmarkJob ?: viewModelScope.async {
            val snapshot = feedSource.fetchBookmarks(pubkey)
            if (snapshot == null || keyManager.publicKeyHex.value != pubkey) return@async false
            bookmarks = snapshot
            bookmarksLoaded = true
            val ids = snapshot.eventIds
            update { s -> s.copy(posts = s.posts.map { if (it.id in ids) it.copy(isBookmarked = true) else it }) }
            true
        }.also { bookmarkJob = it }
        val loaded = runCatching { job.await() }.getOrDefault(false)
        if (!loaded) bookmarkJob = null
        return loaded
    }

    /**
     * Tips the creator. With no wallet connected the invoice is handed to a Lightning wallet app
     * through [openWallet], which returns false when there's none on the phone.
     */
    fun toggleZap(
        postId: String,
        amountSats: Long,
        openWallet: ((String) -> Boolean)? = null,
        onResult: (message: String, success: Boolean) -> Unit = { _, _ -> }
    ) {
        val post = post(postId) ?: return
        if (post.lightningAddress.isNullOrBlank()) {
            onResult("This creator hasn't set up a lightning address", false)
            return
        }
        if (nwcManager.client.value == null) {
            if (openWallet == null) { onResult("Connect a wallet in Settings to zap", false); return }
            onResult("Preparing your zap…", true)
            val payer = keyManager.publicKeyHex.value
            viewModelScope.launch {
                runCatching { fetchZapInvoice(post.lightningAddress.orEmpty(), amountSats, post, payer).also { stillPayer(payer) } }
                    .onSuccess { if (!openWallet(it)) onResult("Connect a wallet in Settings to zap", false) }
                    .onFailure { onResult(it.message ?: "Zap failed", false) }
            }
            return
        }
        touch(postId)
        val wasZapped = post.isZapped
        updatePost(postId) { it.copy(isZapped = true, zaps = it.zaps + amountSats.toInt()) }
        viewModelScope.launch {
            runCatching { sendZap(post, amountSats) }
                .onSuccess { touch(postId); onResult("⚡ Zapped ${post.username} $amountSats sats!", true) }
                .onFailure { error ->
                    updatePost(postId) { it.copy(isZapped = wasZapped, zaps = maxOf(0, it.zaps - amountSats.toInt())) }
                    onResult(error.message ?: "Zap failed", false)
                }
        }
    }


    // endregion

    // region Names, pictures and counts

    private fun enrich(all: List<AudioPost>) {
        val posts = publicOnly(all)
        if (posts.isEmpty()) return
        loadProfiles(posts.map { it.pubkey }.distinct())
        loadEngagement(posts.map { it.id })
    }

    private fun loadProfiles(pubkeys: List<String>) {
        viewModelScope.launch {
            // Saved names at once, then fresh ones.
            applyProfiles(withContext(Dispatchers.IO) { profileService.cachedProfiles(pubkeys) })
            applyProfiles(runCatching { profileService.fetchProfiles(pubkeys) }.getOrElse { emptyMap() })
        }
    }

    private fun applyProfiles(profiles: Map<String, UserProfile>) {
        if (profiles.isEmpty()) return
        update { s ->
            s.copy(posts = s.posts.map { post ->
                val p = profiles[post.pubkey] ?: return@map post
                post.copy(
                    username = p.displayNameOrName,
                    avatarUrl = p.picture.ifBlank { post.avatarUrl },
                    lightningAddress = p.lud16.ifBlank { post.lightningAddress }
                )
            })
        }
    }

    private fun loadEngagement(postIds: List<String>) {
        // Asking relays about a private clip would tell them it exists.
        val private = (friendClips + state.posts.filter { it.isFriendsOnly }).map { it.id }.toSet()
        val ids = postIds.distinct() - private
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val viewer = keyManager.publicKeyHex.value.takeIf { keyManager.isLoggedIn.value && it.isNotBlank() }
            val started = System.currentTimeMillis()
            if (viewer != null) ensureBookmarks()
            val stats = runCatching { reactionsService.fetchEngagementStats(ids, viewer) }.getOrElse { emptyMap() }
            val saved = bookmarks.eventIds
            update { s ->
                s.copy(posts = s.posts.map { post ->
                    val st = stats[post.id]
                    val touched = (touchedAt[post.id] ?: 0) > started - 60_000
                    if (st == null || touched) return@map if (post.id in saved && !touched) post.copy(isBookmarked = true) else post
                    post.copy(
                        likes = st.likes, reposts = st.reposts, zaps = st.zapSats, saves = st.saves,
                        commentsCount = st.comments, isLiked = st.viewerLiked, isReposted = st.viewerReposted,
                        isZapped = post.isZapped || st.viewerZapped, isBookmarked = post.isBookmarked || post.id in saved
                    )
                })
            }
        }
    }

    /** A reply was sent or deleted: the count under the clip follows at once. */
    fun changeReplyCount(postId: String, by: Int) {
        touch(postId)
        updatePost(postId) { it.copy(commentsCount = maxOf(0, it.commentsCount + by)) }
    }

    private fun updatePost(postId: String, transform: (AudioPost) -> AudioPost) {
        update { s -> s.copy(posts = s.posts.map { if (it.id == postId) transform(it) else it }) }
        _outsidePosts.value[postId]?.let { _outsidePosts.value = _outsidePosts.value + (postId to transform(it)) }
    }

    // endregion

    // region Zap invoice

    private suspend fun sendZap(post: AudioPost, amountSats: Long) {
        // Signed and paid by the account that tapped zap: a switch while the invoice loads stops it.
        val payer = keyManager.publicKeyHex.value
        nwcManager.client.value ?: throw IllegalStateException("Connect a wallet in Settings to zap")
        val invoice = fetchZapInvoice(post.lightningAddress.orEmpty(), amountSats, post, payer)
        stillPayer(payer)
        nwcManager.payInvoice(invoice).getOrThrow()
        nwcManager.refreshBalance()
    }

    private fun stillPayer(payer: String) {
        if (payer.isEmpty() || keyManager.publicKeyHex.value != payer)
            throw IllegalStateException("You switched accounts while this was getting ready, so nothing was paid.")
    }

    /**
     * Pays a Lightning address from the connected wallet without a public zap receipt (zaps
     * inside private chats). Returns the paid invoice.
     */
    suspend fun payLightningAddress(address: String, amountSats: Long): String {
        val payer = keyManager.publicKeyHex.value
        nwcManager.client.value ?: throw IllegalStateException("Connect a wallet in Settings to zap")
        val invoice = fetchZapInvoice(address, amountSats, null, payer)
        stillPayer(payer)
        nwcManager.payInvoice(invoice).getOrThrow()
        nwcManager.refreshBalance()
        return invoice
    }

    /** `post` is the clip being zapped (adds a public zap request); null pays without one. */
    private suspend fun fetchZapInvoice(address: String, amountSats: Long, post: AudioPost?, payer: String): String = withContext(Dispatchers.IO) {
        val lnAddress = address.trim()
        val parts = lnAddress.split("@", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw IllegalStateException("Creator hasn't set up a lightning address")
        }

        val username = parts[0].trim()
        val domain = parts[1].trim()
        if (domain.any { it == '/' || it == '\\' || it == '#' || it == '?' || it == '@' }) {
            throw IllegalStateException("Creator hasn't set up a lightning address")
        }

        val lnurl = okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host(domain)
            .addPathSegment(".well-known")
            .addPathSegment("lnurlp")
            .addPathSegment(username)
            .build()

        val info = fetchJson(lnurl.toString())
        val callback = info.stringOrNull("callback")?.toHttpUrlOrNull()
            ?: throw IllegalStateException("Could not load zap invoice")
        // Many wallets answer from another host, so any public HTTPS address is fine; the amount is
        // checked below.
        if (!net.minipod.android.core.nostr.URLSafety.isPublicHttps(callback.toString())) {
            throw IllegalStateException("Could not load zap invoice")
        }

        // The amount is what the user explicitly picked in the zap dialog — no arbitrary cap.
        // Only enforce the creator's own LNURL min/max bounds (millisats).
        val minSendable = info.longOrNull("minSendable") ?: 1_000L
        val maxSendable = info.longOrNull("maxSendable") ?: 1_000_000_000L  // default 1M sats
        val amountMsats = amountSats * 1_000L
        if (amountMsats < minSendable) throw IllegalStateException("This creator's minimum zap is ${minSendable / 1000} sats — pick a higher amount")
        if (amountMsats > maxSendable) throw IllegalStateException("This creator's maximum zap is ${maxSendable / 1000} sats — pick a lower amount")
        val invoiceBuilder = callback.newBuilder()
            .addQueryParameter("amount", amountMsats.toString())
        if (post != null && info.booleanOrFalse("allowsNostr")) {
            makeZapRequest(post, amountMsats, lnurl.toString(), payer)?.let {
                invoiceBuilder.addQueryParameter("nostr", gson.toJson(it))
            }
        }
        val invoiceUrl = invoiceBuilder.build()

        val bolt11 = fetchJson(invoiceUrl.toString()).stringOrNull("pr")
            ?: throw IllegalStateException("Wallet service did not return an invoice")
        // The creator's server chooses the invoice, so make sure it charges exactly the
        // amount the user confirmed before the wallet pays it.
        if (net.minipod.android.core.nostr.Bolt11.amountMsats(bolt11) != amountMsats) {
            throw IllegalStateException("The zap invoice didn't match the amount you chose, so it wasn't paid")
        }
        bolt11
    }

    private suspend fun makeZapRequest(post: AudioPost, amountMsats: Long, lnurl: String, payer: String): net.minipod.android.core.nostr.NostrEvent? {
        stillPayer(payer)
        val signer = keyManager.makeSigner().getOrNull()?.takeIf { it.publicKeyHex == payer } ?: return null
        val unsigned = UnsignedEvent(
            pubkey = signer.publicKeyHex,
            created_at = System.currentTimeMillis() / 1000L,
            kind = 9734,
            tags = listOf(
                listOf("relays", "wss://relay.primal.net", "wss://nos.lol", "wss://relay.ditto.pub"),
                listOf("amount", amountMsats.toString()),
                listOf("lnurl", lnurl),
                listOf("p", post.pubkey),
                listOf("e", post.id)
            ),
            content = ""
        )
        return signer.sign(unsigned)
    }

    private fun fetchJson(url: String): JsonObject {
        val response = httpClient.newCall(Request.Builder().url(url).get().build()).execute()
        response.use {
            if (!it.isSuccessful) throw IllegalStateException("Could not load zap invoice")
            val body = it.body?.textUpTo() ?: throw IllegalStateException("Could not read zap invoice")
            val json = runCatching { gson.fromJson(body, JsonObject::class.java) }.getOrNull()
                ?: throw IllegalStateException("Could not read zap invoice")
            if (json.stringOrNull("status").equals("ERROR", ignoreCase = true)) {
                throw IllegalStateException(json.stringOrNull("reason") ?: "Could not load zap invoice")
            }
            return json
        }
    }

    private fun JsonObject.stringOrNull(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }?.takeIf { it.isNotBlank() }

    private fun JsonObject.longOrNull(name: String): Long? =
        get(name)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asLong }.getOrNull() }

    private fun JsonObject.booleanOrFalse(name: String): Boolean =
        get(name)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asBoolean }.getOrNull() } ?: false

    // endregion

    private suspend fun waitForRelay(): Boolean {
        // Cold-start: WebSocket handshakes to the default relays usually finish in 200–800ms,
        // but the emulator + slow networks can stretch this to several seconds. Wait up to
        // 10s here so the FeedSource query is fired *after* the first relay is actually
        // online — otherwise it'd hit the connect-wait backstop and return empty.
        relayPool.ensureConnected()
        var waited = 0
        while (relayPool.connectedCount.value == 0 && waited < 10_000) {
            delay(250)
            waited += 250
        }
        if (relayPool.connectedCount.value > 0) return true

        // Last-ditch: kick the pool once more and wait again. This avoids declaring an empty
        // feed while the only problem is that WebSocket handshakes are slow or retrying.
        relayPool.ensureConnected()
        waited = 0
        while (relayPool.connectedCount.value == 0 && waited < 10_000) {
            delay(250)
            waited += 250
        }
        return relayPool.connectedCount.value > 0
    }

    override fun onCleared() {
        audioPlayer.stop()
        feedSource.stopPendingUpdates()
    }
}
