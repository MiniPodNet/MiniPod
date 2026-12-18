package net.minipod.android.core.feed

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.ContactListManager
import net.minipod.android.core.nostr.CustomFeedConfig
import net.minipod.android.core.nostr.MPDeletedClips
import net.minipod.android.core.nostr.MiniPicksConfig
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.services.FeedDiskCache
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.presentation.feed.FeedFilter
import java.util.UUID

/** Which feeds are on, and whether their replies are included. Mirrors iOS FeedSelection. */
data class FeedSelection(
    val active: Set<FeedFilter> = setOf(FeedFilter.MiniPicks),
    val replies: Set<FeedFilter> = emptySet()
) {
    fun isActive(filter: FeedFilter) = filter in active

    /** Switches to just this feed. */
    fun only(filter: FeedFilter) =
        if (active == setOf(filter)) this else FeedSelection(setOf(filter), replies.intersect(setOf(filter)))

    /** Feeds can be combined: adds or removes one; at least one stays on. */
    fun mixed(filter: FeedFilter): FeedSelection = when {
        filter !in active -> copy(active = active + filter)
        active.size > 1 -> FeedSelection(active - filter, replies - filter)
        else -> this
    }

    fun repliesForAll(on: Boolean) = copy(replies = if (on) active else emptySet())

    fun toggleReplies(filter: FeedFilter) = when {
        filter !in active -> this
        filter in replies -> copy(replies = replies - filter)
        else -> copy(replies = replies + filter)
    }
}

/**
 * A kind-10003 list. All tags and the content are kept, because other clients store links, topics
 * and encrypted private bookmarks here, and publishing replaces the whole list.
 */
data class BookmarkSnapshot(val tags: List<List<String>> = emptyList(), val content: String = "") {
    val eventIds: Set<String> get() = tags.mapNotNull { if (it.firstOrNull() == "e") it.getOrNull(1) else null }.toSet()
}

/**
 * Everything the feed reads from relays and the phone's storage. The view model talks to this,
 * never to relays directly. Mirrors iOS NostrFeedSource.
 */
class FeedSource(
    private val feedService: FeedService,
    private val relayPool: RelayPool,
    private val keyManager: KeyManager,
    private val contactList: ContactListManager,
    private val diskCache: FeedDiskCache,
    private val archive: GlobalArchive,
    private val profileService: ProfileService
) {
    /** Called (on any thread) when the clips waiting behind the "new" pill change. */
    var onPendingChanged: (() -> Unit)? = null

    private val pending = LinkedHashMap<String, AudioPost>()
    private var subscriptions = listOf<String>()
    private var pendingSince: Long? = null
    private var pendingIncludesGlobal = false

    init {
        feedService.onLateAudioPosts = { posts ->
            // Only offered while Global is the feed on screen.
            if (pendingIncludesGlobal) addPending(posts.filter { it.timestamp > (pendingSince ?: 0) })
        }
    }

    // region Loading

    suspend fun fetchPosts(selection: FeedSelection, limit: Int, until: Long?): List<AudioPost> = withContext(Dispatchers.Default) {
        val filters = selection.active.sortedBy { it.ordinal }
        if (filters.isEmpty()) return@withContext emptyList()
        if (filters.size == 1) return@withContext withReplies(fetch(filters[0], limit, until), filters[0], selection)

        // Each feed's page reaches back a different distance. A mix only goes as far as the
        // shallowest: the next page starts from the oldest clip shown, so showing the deepest
        // feed's oldest clips now would skip the other feeds' clips in between.
        val collected = mutableListOf<AudioPost>()
        var cursor = until
        for (round in 0 until 3) {
            val buckets = coroutineScope {
                filters.map { f -> async { withReplies(fetch(f, limit, cursor), f, selection) } }.map { it.await() }
            }
            val cutoff = buckets.mapNotNull { b -> b.minOfOrNull { it.timestamp } }.maxOrNull() ?: break
            collected += buckets.flatten().filter { it.timestamp >= cutoff }
            if (collected.size >= limit / 2) break
            cursor = cutoff - 1
        }
        newestFirst(collected)
    }

    private suspend fun fetch(filter: FeedFilter, limit: Int, until: Long?): List<AudioPost> = when (filter) {
        FeedFilter.Global -> feedService.fetchGlobalFeed(limit, until)
        FeedFilter.MiniPicks -> feedService.fetchMiniPicksFeed(limit, until, 4_000, 0.8f)
        FeedFilter.Following -> feedService.fetchFollowingFeed(followed(), limit, until, 4_000, 0.8f)
        FeedFilter.Custom -> feedService.fetchFollowingFeed(CustomFeedConfig.AUTHOR_PUBKEYS, limit, until, 4_000, 0.8f)
    }

    private suspend fun followed(): List<String> {
        if (!keyManager.isLoggedIn.value) return emptyList()
        return contactList.followedPubkeys.value.toList()
            .ifEmpty { profileService.fetchFollowList(keyManager.publicKeyHex.value) }
    }

    private suspend fun withReplies(posts: List<AudioPost>, filter: FeedFilter, selection: FeedSelection): List<AudioPost> {
        if (filter !in selection.replies || posts.isEmpty()) return posts
        val replies = feedService.fetchReplies(posts.map { it.id }, posts.size * 2).filterNot { MPDeletedClips.contains(it.id) }
        return (posts + replies).sortedByDescending { it.timestamp }
    }

    private fun newestFirst(posts: List<AudioPost>) = posts.sortedByDescending { it.timestamp }.distinctBy { it.id }

    suspend fun loadCachedPosts(selection: FeedSelection): List<AudioPost> = withContext(Dispatchers.IO) {
        newestFirst(selection.active.flatMap { savedPosts(it) })
    }

    private fun savedPosts(filter: FeedFilter): List<AudioPost> {
        // MiniPicks is always read fresh from its curator.
        if (filter == FeedFilter.MiniPicks) return emptyList()
        var posts = diskCache.load(filter)
        if (filter == FeedFilter.Global) posts = newestFirst(posts + archive.newest(null, 40))
        return posts.map { refreshed(it) }.filter { feedService.isLikelyPlayable(it) }
    }

    /** A saved post rebuilt from its note under the current rules, keeping its name and picture. */
    private fun refreshed(post: AudioPost): AudioPost {
        val rebuilt = post.nostrEvent?.let { feedService.makeAudioPost(it) } ?: return post
        return rebuilt.copy(
            username = post.username, avatarUrl = post.avatarUrl,
            lightningAddress = post.lightningAddress, replyToId = post.replyToId
        )
    }

    suspend fun saveCachedPosts(posts: List<AudioPost>, selection: FeedSelection) {
        // A mix belongs to none of its feeds: saving it under each put old MiniPicks in Global.
        val filter = selection.active.singleOrNull() ?: return
        withContext(Dispatchers.IO) { diskCache.save(filter, posts.filter { it.replyToId == null }) }
    }

    // endregion

    // region Clips waiting behind the "new" pill

    suspend fun startPendingUpdates(selection: FeedSelection, since: Long?) {
        stopPendingUpdates()
        pendingSince = since
        pendingIncludesGlobal = selection.isActive(FeedFilter.Global)

        val filters = selection.active.flatMap { filter ->
            when (filter) {
                FeedFilter.Global -> listOf(NostrFilter(kinds = listOf(NostrKind.AUDIO_POST), since = since, limit = 100))
                FeedFilter.Following -> authored(followed(), since)
                FeedFilter.MiniPicks -> authored(listOf(MiniPicksConfig.OWNER_PUBKEY), since)
                FeedFilter.Custom -> authored(CustomFeedConfig.AUTHOR_PUBKEYS, since)
            }
        }
        val ids = mutableListOf<String>()
        if (filters.isNotEmpty()) {
            val id = "feed-live-${UUID.randomUUID().toString().take(8)}"
            ids += id
            relayPool.subscribe(id, filters) { onLiveEvent(it) }
        }
        // Global also listens for audio shared as ordinary notes, on the quieter relays only (on
        // the busiest it would be hundreds of notes a minute). Catches up at most 6 hours.
        val hosts = feedService.audioNoteHosts()
        if (pendingIncludesGlobal && hosts != null) {
            val now = System.currentTimeMillis() / 1000
            val id = "feed-notes-${UUID.randomUUID().toString().take(8)}"
            ids += id
            relayPool.subscribe(
                id, listOf(NostrFilter(kinds = listOf(NostrKind.TEXT_NOTE), since = maxOf(since ?: now, now - 6 * 3600), limit = 500)), hosts, feedService::hasAudio
            ) { onLiveEvent(it) }
        }
        subscriptions = ids
    }

    private fun authored(authors: List<String>, since: Long?): List<NostrFilter> =
        if (authors.isEmpty()) emptyList() else listOf(
            NostrFilter(authors = authors, kinds = listOf(NostrKind.AUDIO_POST), since = since, limit = 100),
            NostrFilter(authors = authors, kinds = listOf(NostrKind.TEXT_NOTE), since = since, limit = 150)
        )

    fun stopPendingUpdates() {
        subscriptions.forEach { relayPool.unsubscribe(it) }
        subscriptions = emptyList()
        pendingIncludesGlobal = false
        synchronized(pending) { pending.clear() }
        onPendingChanged?.invoke()
    }

    fun consumePending(existing: Set<String>): List<AudioPost> {
        val taken = synchronized(pending) { pending.values.filter { it.id !in existing }.also { pending.clear() } }
        onPendingChanged?.invoke()
        return taken.sortedByDescending { it.timestamp }
    }

    fun peekPending(): List<AudioPost> = synchronized(pending) { pending.values.toList() }

    fun addPending(posts: List<AudioPost>) {
        if (posts.isEmpty()) return
        synchronized(pending) { posts.forEach { pending[it.id] = it } }
        onPendingChanged?.invoke()
    }

    private fun onLiveEvent(event: NostrEvent) {
        val post = feedService.makeAudioPost(event)?.takeIf { feedService.isLikelyPlayable(it) } ?: return
        if (pendingIncludesGlobal) archive.add(listOf(post))
        pendingSince?.let { if (post.timestamp <= it) return }
        addPending(listOf(post))
    }

    // endregion

    /** The user's current bookmark list, or null if it couldn't be confirmed. */
    suspend fun fetchBookmarks(pubkey: String): BookmarkSnapshot? {
        val result = relayPool.queryWithStatus(
            listOf(NostrFilter(authors = listOf(pubkey), kinds = listOf(NostrKind.BOOKMARK_LIST), limit = 1)), 5_000, 0.8f
        )
        val latest = result.events.maxByOrNull { it.created_at }
            ?: return if (result.isComplete) BookmarkSnapshot() else null
        return BookmarkSnapshot(latest.tags, latest.content)
    }
}
