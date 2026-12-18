package net.minipod.android.core.services

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.MiniPicksConfig
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.domain.models.AudioPost
import java.net.URI

class FeedService(
    private val relayPool: RelayPool,
    /** Audio found in Global, kept on this phone. Null for the search pool's service. */
    private val archive: net.minipod.android.core.feed.GlobalArchive? = null
) {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    private val urlRegex = Regex("https?://[^\\s\"'<>]+")
    private val audioExtensions = setOf("mp3", "m4a", "aac", "wav", "aif", "aiff", "caf", "mpga", "ogg", "oga", "opus", "flac", "weba", "webm")
    // ExoPlayer also plays Ogg, Opus, FLAC and WebM audio, which iPhones can't; live TV (.m3u8)
    // never ends, so it stays out.
    private val unsupportedExtensions = setOf("m3u8")
    private val nonAudioExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "heic", "heif",
        "pdf", "txt", "json", "html", "htm", "css", "js", "md",
        "mov", "mkv", "avi"
    )

    private companion object {
        /**
         * Relays to scan for audio shared as ordinary notes (kind 1). On the busiest relays 500
         * notes cover about one minute; these two are quieter, and carried every audio note found
         * in a day. Measured on iOS, 2026-11-09.
         */
        val AUDIO_NOTE_HOSTS = setOf("nos.lol", "nostr.mom")
        /** The default relay that supports text search (NIP-50). */
        val SEARCHABLE_HOSTS = setOf("relay.ditto.pub")
        val AUDIO_HASHTAGS = listOf(
            "podcast", "podcasting", "audio", "audiobook", "radio", "music",
            "voice", "voicenote", "interview", "minipod", "minipicks"
        )
        val AUDIO_TAGS = setOf("imeta", "url", "audio", "r", "u")
        const val SCAN_WINDOW = 24 * 3600L
        const val SCAN_PAGE = 500
        const val SCAN_MAX_PAGES = 16
        val MENTIONS = Regex("nostr:[a-z0-9]+", RegexOption.IGNORE_CASE)
        val SPACES = Regex("[ \\t]{2,}")
    }

    /** The quiet relays that are configured, or null (every relay) when none of them are. */
    fun audioNoteHosts(): Set<String>? = relayPool.configuredHosts.intersect(AUDIO_NOTE_HOSTS).ifEmpty { null }

    /** Called with audio posts a scan found after the feed stopped waiting for it. */
    var onLateAudioPosts: ((List<AudioPost>) -> Unit)? = null

    suspend fun fetchGlobalFeed(limit: Int = 20, until: Long? = null): List<AudioPost> = coroutineScope {
        // Voice clips come from every relay: there are few, so the query is small.
        val audioFilter = NostrFilter(kinds = listOf(NostrKind.AUDIO_POST), limit = maxOf(limit * 15, 300), until = until)
        val textFilter = NostrFilter(kinds = listOf(NostrKind.TEXT_NOTE), limit = 500, until = until)

        val audio = async { relayPool.query(listOf(audioFilter), 3_000, 0.6f) }
        // Small, targeted queries that answer in about a second, where scanning takes many: notes
        // by people who posted audio lately, and a search on the relay that supports it.
        val known = async { fetchKnownAudioAuthorNotes(until) }
        val searched = async { searchAudioNotes(until) }
        val noteHosts = audioNoteHosts()
        val text = async {
            if (until != null || noteHosts == null) relayPool.query(listOf(textFilter), 4_000, 0.8f, noteHosts, ::hasAudio) else emptyList()
        }
        // On the first page the cursor scan covers the hours not yet scanned. It's only waited for
        // while there's little saved audio to show, or what's saved is hours old (the feed would start
        // on an old clip with the new ones behind "N new"); otherwise its finds arrive as new posts.
        val saved = archive?.newest(null, 10).orEmpty()
        val stale = saved.size < 10 || (saved.maxOfOrNull { it.timestamp } ?: 0L) < System.currentTimeMillis() / 1000 - 6 * 3600
        val scanned = async { if (until == null) scanWaiting(if (stale) 2_500L else 50L) else emptyList() }

        val combined = audio.await() + (text.await() + scanned.await() + known.await() + searched.await())
            .filter { extractAudioUrl(it) != null }
        val fresh = filterPlayablePosts(
            deduplicated(combined).sortedByDescending { it.created_at }.mapNotNull { makeAudioPost(it) }, Int.MAX_VALUE
        )
        // Merged with audio found earlier, so a clip outside this scan's reach keeps its place.
        archive?.add(fresh)
        val archived = archive?.newest(until, limit * 3).orEmpty()
            .mapNotNull { post -> post.nostrEvent?.let { makeAudioPost(it) } }
            .filter { isLikelyPlayable(it) }
        (fresh + archived).sortedByDescending { it.timestamp }.distinctBy { it.id }.take(limit)
    }

    private suspend fun fetchKnownAudioAuthorNotes(until: Long?): List<NostrEvent> {
        val authors = archive?.noteAuthors(150).orEmpty()
        if (authors.isEmpty()) return emptyList()
        val now = System.currentTimeMillis() / 1000
        return relayPool.query(
            listOf(NostrFilter(authors = authors, kinds = listOf(NostrKind.TEXT_NOTE), limit = 300, until = until, since = (until ?: now) - 3 * 24 * 3600)),
            2_500, 0.6f, wants = ::hasAudio
        )
    }

    private suspend fun searchAudioNotes(until: Long?): List<NostrEvent> = coroutineScope {
        val hosts = relayPool.configuredHosts.intersect(SEARCHABLE_HOSTS)
        if (hosts.isEmpty()) return@coroutineScope emptyList()
        val since = (until ?: (System.currentTimeMillis() / 1000)) - 3 * 24 * 3600
        val kinds = listOf(NostrKind.TEXT_NOTE)
        // Separate queries: not every relay accepts a text search next to another filter.
        val found = async { relayPool.query(listOf(NostrFilter(kinds = kinds, limit = 100, since = since, until = until, search = "mp3")), 2_500, 1f, hosts, ::hasAudio) }
        val tagged = async { relayPool.query(listOf(NostrFilter(kinds = kinds, limit = 300, since = since, until = until, t = AUDIO_HASHTAGS)), 2_500, 1f, hosts, ::hasAudio) }
        found.await() + tagged.await()
    }

    /**
     * Runs the scan but returns what it has after [waitMs]; the scan keeps going so its cursor
     * still advances, and reports the rest through [onLateAudioPosts].
     */
    private suspend fun scanWaiting(waitMs: Long): List<NostrEvent> {
        archive ?: return emptyList()
        val scan = scope.async { scanRecentAudioNotes() }
        kotlinx.coroutines.withTimeoutOrNull(waitMs) { scan.await() }?.let { return it }
        scope.launch {
            val posts = filterPlayablePosts(scan.await().mapNotNull { makeAudioPost(it) }, Int.MAX_VALUE)
            if (posts.isNotEmpty()) {
                archive.add(posts)
                onLateAudioPosts?.invoke(posts)
            }
        }
        return emptyList()
    }

    /** Audio notes from the stretch of each quiet relay not yet scanned (like Damus's cursors). */
    private suspend fun scanRecentAudioNotes(): List<NostrEvent> = coroutineScope {
        val archive = archive ?: return@coroutineScope emptyList()
        val hosts = audioNoteHosts() ?: return@coroutineScope emptyList()
        archive.prepare()
        val now = System.currentTimeMillis() / 1000
        hosts.map { host ->
            async {
                // Overlap the last scan by 10 minutes: relays receive notes late too.
                val floor = maxOf(archive.cursor(host) - 600, now - SCAN_WINDOW)
                var until = now
                val audio = mutableListOf<NostrEvent>()
                for (page in 0 until SCAN_MAX_PAGES) {
                    val result = relayPool.queryWithStatus(
                        listOf(NostrFilter(kinds = listOf(NostrKind.TEXT_NOTE), limit = SCAN_PAGE, since = floor, until = until)),
                        4_000, 1f, setOf(host), ::hasAudio
                    )
                    audio += result.events
                    val oldest = result.oldest
                    if (oldest == null) {
                        // Nothing back for a long stretch means a timeout or a rate limit, not "no
                        // notes": leave the cursor, and the next scan tries again.
                        if (until - floor < 900) archive.setCursor(host, now)
                        return@async audio
                    }
                    if (oldest <= floor) break
                    until = oldest - 1
                }
                archive.setCursor(host, now)
                audio
            }
        }.flatMap { it.await() }
    }

    /** A quick look at whether a note could carry audio, before anything costlier. */
    fun hasAudio(event: NostrEvent): Boolean =
        (event.content.contains("https://") || event.tags.any { it.size > 1 && it[0] in AUDIO_TAGS }) && extractAudioUrl(event) != null

    /** Whether the player is likely to play this post, under the current rules. */
    fun isLikelyPlayable(post: AudioPost): Boolean {
        if (post.nostrEvent != null && extractAudioUrl(post.nostrEvent) == null) return false
        return isLikelyPlayableAudioUrl(post.audioUrl)
    }

    suspend fun fetchMiniPicksFeed(
        limit: Int = 20,
        until: Long? = null,
        timeoutMs: Long = 10_000,
        eoseQuorumFraction: Float = 1.0f
    ): List<AudioPost> {
        // MiniPicks = the configured curator's own audio. We show that npub's audio posts
        // (kind 1222 + kind 1 notes carrying an audio URL), newest first — the same
        // author-filtered fetch the Following/Custom feeds use. The curator publishes audio
        // posts directly; there is no separate NIP-51 list to resolve. (iOS/PWA do the same.)
        if (MiniPicksConfig.OWNER_PUBKEY.isNotBlank()) {
            return fetchFollowingFeed(
                pubkeys = listOf(MiniPicksConfig.OWNER_PUBKEY),
                limit = limit,
                until = until,
                timeoutMs = timeoutMs,
                eoseQuorumFraction = eoseQuorumFraction
            )
        }

        // No curator configured → algorithmic fallback (kind 1222 audio posts).
        val filter = NostrFilter(
            kinds = listOf(NostrKind.AUDIO_POST),
            limit = maxOf(limit * 6, 60),
            until = until
        )
        val events = relayPool.query(listOf(filter), timeoutMs, eoseQuorumFraction)
        val posts = deduplicated(events)
            .sortedByDescending { it.created_at }
            .mapNotNull { makeAudioPost(it) }
        return filterPlayablePosts(posts, limit)
    }

    suspend fun fetchFollowingFeed(
        pubkeys: List<String>,
        limit: Int = 20,
        until: Long? = null,
        timeoutMs: Long = 8_000,
        eoseQuorumFraction: Float = 1.0f
    ): List<AudioPost> = coroutineScope {
        if (pubkeys.isEmpty()) return@coroutineScope emptyList()
        val audioFilter = NostrFilter(
            kinds = listOf(NostrKind.AUDIO_POST),
            authors = pubkeys,
            limit = maxOf(limit * 3, 60),
            until = until
        )
        val textFilter = NostrFilter(
            kinds = listOf(NostrKind.TEXT_NOTE),
            authors = pubkeys,
            limit = maxOf(limit * 8, 120),
            until = until
        )

        val audioEvents = async { relayPool.query(listOf(audioFilter), timeoutMs, eoseQuorumFraction) }
        val textEvents = async {
            relayPool.query(listOf(textFilter), timeoutMs, eoseQuorumFraction, wants = ::hasAudio)
        }

        val combined = deduplicated(audioEvents.await() + textEvents.await())
            .sortedByDescending { it.created_at }
        filterPlayablePosts(combined.mapNotNull { makeAudioPost(it) }, limit)
    }

    suspend fun fetchReplies(parentIds: List<String>, limit: Int = 40): List<AudioPost> {
        if (parentIds.isEmpty()) return emptyList()

        val events = mutableListOf<NostrEvent>()
        parentIds.chunked(80).forEach { chunk ->
            val filter = NostrFilter(kinds = listOf(NostrKind.VOICE_COMMENT), limit = limit, e = chunk)
            // Replies are enrichment — same 80% EOSE quorum the authored feeds use, so one
            // slow relay doesn't hold the page for the full timeout.
            events += relayPool.query(listOf(filter), 8_000, eoseQuorumFraction = 0.8f)
        }

        val posts = deduplicated(events)
            .sortedByDescending { it.created_at }
            .mapNotNull { event ->
                makeAudioPost(event)?.copy(
                    replyToId = event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
                )
            }
        return filterPlayablePosts(posts, limit)
    }

    suspend fun fetchUserPosts(pubkey: String, limit: Int = 30): List<AudioPost> =
        fetchFollowingFeed(listOf(pubkey), limit, timeoutMs = 4_000, eoseQuorumFraction = 0.8f)

    /** Audio posts with a hashtag. Every relay supports this, so it reaches the main relays. */
    suspend fun searchAudioPostsByHashtag(tag: String, limit: Int = 40): List<AudioPost> {
        val t = tag.trim('#', ' ').lowercase()
        if (t.isEmpty()) return emptyList()
        val filter = NostrFilter(kinds = listOf(NostrKind.AUDIO_POST, NostrKind.TEXT_NOTE), limit = 300, t = listOf(t))
        val posts = deduplicated(relayPool.query(listOf(filter), 5_000, 0.8f))
            .sortedByDescending { it.created_at }.mapNotNull { makeAudioPost(it) }
        return filterPlayablePosts(posts, limit)
    }

    suspend fun searchAudioPosts(query: String, limit: Int = 30): List<AudioPost> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val filter = NostrFilter(kinds = listOf(NostrKind.AUDIO_POST, NostrKind.TEXT_NOTE), limit = 300, search = q)
        // Search is exploratory: 2 of 3 search relays answering is plenty, and the healthy
        // ones EOSE in ~1s — don't let one dead relay pin results to the full timeout.
        val events = relayPool.query(listOf(filter), 8_000, eoseQuorumFraction = 0.67f)
        return deduplicated(events)
            .sortedByDescending { it.created_at }
            .mapNotNull { makeAudioPost(it) }
            .take(limit)
    }

    /**
     * Client-side audio search against this service's relays. The main app relays don't
     * support NIP-50 — and the dedicated search relays don't reliably index kind-1222
     * audio at all — so pull recent audio and match locally on title/description/author/
     * tags. Mirrors the PWA's search fallback and iOS searchAudioPostsClientSide.
     */
    suspend fun searchAudioPostsClientSide(query: String, limit: Int = 30): List<AudioPost> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return emptyList()
        val filter = NostrFilter(kinds = listOf(NostrKind.AUDIO_POST), limit = 200)
        val events = relayPool.query(listOf(filter), 5_000, eoseQuorumFraction = 0.5f)
        return deduplicated(events)
            .sortedByDescending { it.created_at }
            .mapNotNull { makeAudioPost(it) }
            .filter { post ->
                post.title.lowercase().contains(q) ||
                    post.description.lowercase().contains(q) ||
                    post.username.lowercase().contains(q) ||
                    post.tags.any { it.lowercase().contains(q) }
            }
            .take(limit)
    }

    suspend fun fetchPostsByIds(ids: List<String>): List<AudioPost> {
        val orderedIds = ids.distinct()
        if (orderedIds.isEmpty()) return emptyList()

        val eventsById = mutableMapOf<String, NostrEvent>()
        orderedIds.chunked(80).forEach { chunk ->
            val filter = NostrFilter(
                ids = chunk,
                kinds = listOf(NostrKind.AUDIO_POST, NostrKind.TEXT_NOTE),
                limit = chunk.size
            )
            relayPool.query(listOf(filter), 6_000).forEach { event ->
                eventsById[event.id] = event
            }
        }

        return orderedIds.mapNotNull { id -> eventsById[id]?.let { makeAudioPost(it) } }
    }

    fun makeAudioPost(event: NostrEvent): AudioPost? {
        val audioUrl = extractAudioUrl(event) ?: return null
        return AudioPost(
            id = event.id,
            pubkey = event.pubkey,
            username = net.minipod.android.core.nostr.NostrName.shortNpub(event.pubkey),
            avatarPattern = event.pubkey.take(6),
            title = extractTitle(event).orEmpty(),
            description = extractDescription(event).orEmpty(),
            tags = extractTopicTags(event),
            audioUrl = audioUrl,
            duration = extractDuration(event),
            timestamp = event.created_at,
            nostrEvent = event
        )
    }

    fun extractAudioUrl(event: NostrEvent): String? {
        val media = MediaInfo(event)
        // A voice clip (kind 1222) or voice reply is audio by definition. Any other note only
        // counts when it shows its link is audio: an audio type, or an audio file extension.
        val isVoiceClip = event.kind == NostrKind.AUDIO_POST || event.kind == NostrKind.VOICE_COMMENT

        val candidates = mutableListOf<String>()
        for (tag in event.tags) {
            if (tag.size < 2) continue
            when (tag[0].trim().lowercase()) {
                "url", "audio", "r", "u" -> candidates += tag[1]
                "imeta" -> tag.drop(1).forEach { value -> firstUrl(value)?.let { candidates += it } }
            }
        }
        candidates += extractUrls(event.content)

        for (raw in candidates) {
            val candidate = cleanUrlCandidate(raw)
            if (candidate.isBlank()) continue
            // Event URLs come from strangers: only play public HTTPS addresses.
            if (!net.minipod.android.core.nostr.URLSafety.isPublicHttps(candidate)) continue
            when (media.kind(raw.trim(), candidate)) {
                MediaKind.Audio -> return candidate
                // A picture or video (declared type, or width × height).
                MediaKind.Visual -> continue
                MediaKind.Unknown -> {
                    if (extension(candidate) in audioExtensions && (isVoiceClip || extension(candidate) != "webm")) return candidate
                    // NIP-A0: a voice clip's content is its audio link.
                    if (isVoiceClip && !isKnownUnsupported(candidate) && !isClearlyNonAudio(candidate)) return candidate
                }
            }
        }
        return null
    }

    private enum class MediaKind { Audio, Visual, Unknown }

    /** What a note's metadata says about each of its links (`imeta`, and the note-wide `m`). */
    private class MediaInfo(event: NostrEvent) {
        private val perUrl = mutableMapOf<String, MediaKind>()
        private var noteWide = MediaKind.Unknown

        init {
            val imetaKinds = mutableListOf<MediaKind>()
            for (tag in event.tags) {
                if (tag.size < 2) continue
                when (tag[0].lowercase()) {
                    "m", "mime" -> noteWide = kindOf(tag[1], false)
                    "imeta" -> {
                        val entries = tag.drop(1)
                        val url = entries.firstOrNull { it.startsWith("url ") }?.drop(4)?.trim()
                        val mime = entries.firstOrNull { it.startsWith("m ") }?.drop(2)
                        val kind = kindOf(mime, entries.any { it.startsWith("dim ") })
                        imetaKinds += kind
                        if (url != null) perUrl[url] = kind
                    }
                }
            }
            // One imeta and no per-link match still describes the note's single file.
            if (noteWide == MediaKind.Unknown && imetaKinds.size == 1) noteWide = imetaKinds[0]
        }

        fun kind(vararg urls: String): MediaKind =
            urls.firstNotNullOfOrNull { u -> perUrl[u]?.takeIf { it != MediaKind.Unknown } } ?: noteWide

        private fun kindOf(mime: String?, hasDimensions: Boolean): MediaKind {
            val type = mime?.lowercase()?.trim().orEmpty()
            return when {
                type.startsWith("video/") || type.startsWith("image/") || hasDimensions -> MediaKind.Visual
                type.startsWith("audio/") || type == "application/ogg" -> MediaKind.Audio
                else -> MediaKind.Unknown
            }
        }
    }

    private fun filterPlayablePosts(posts: List<AudioPost>, limit: Int): List<AudioPost> {
        // Match the native Swift app: feed loading uses URL heuristics only and does not
        // issue HEAD / ranged GET probes for every candidate. Slow DNS or blocked media
        // hosts should not turn valid relay events into "No audio posts found"; playback
        // failures are handled by AudioPlayer when the user reaches that post.
        val scanLimit = if (limit == Int.MAX_VALUE) posts.size else minOf(posts.size, maxOf(limit * 12, 200))
        return posts.take(scanLimit)
            .filter { isLikelyPlayableAudioUrl(it.audioUrl) }
            .take(limit)
    }

    private fun isLikelyPlayableAudioUrl(rawUrl: String): Boolean {
        val url = cleanUrlCandidate(rawUrl)
        if (!net.minipod.android.core.nostr.URLSafety.isPublicHttps(url)) return false
        if (isKnownUnsupported(url) || isClearlyNonAudio(url)) return false
        if (isAudioLike(url)) return true
        return !isClearlyNonAudio(url)
    }

    private fun isAudioLike(url: String): Boolean {
        val ext = extension(url)
        if (audioExtensions.contains(ext)) return true
        val host = host(url)
        return host.contains("blossom") && !isKnownUnsupported(url)
    }

    private fun isKnownUnsupported(url: String): Boolean = unsupportedExtensions.contains(extension(url))

    private fun isClearlyNonAudio(url: String): Boolean {
        val ext = extension(url)
        return ext.isNotBlank() && nonAudioExtensions.contains(ext)
    }

    private fun extractDuration(event: NostrEvent): Int {
        for (tag in event.tags) {
            if (tag.size < 2 || !tag[0].trim().equals("duration", true)) continue
            tag[1].toIntOrNull()?.takeIf { it > 0 }?.let { return it }
            tag[1].toDoubleOrNull()?.takeIf { it > 0 }?.let { return it.toInt() }
        }
        return 0
    }

    private fun extractTitle(event: NostrEvent): String? {
        extractFirstTagValue(event, setOf("title", "name", "subject"))?.let { return it }
        extractFirstImetaValue(event, setOf("title", "name"))?.let { return it }
        return extractContentMetadata(event).title
    }

    private fun extractDescription(event: NostrEvent): String? {
        extractFirstTagValue(event, setOf("summary", "description", "desc", "alt"))?.let { return it }
        extractFirstImetaValue(event, setOf("summary", "description", "desc", "alt"))?.let { return it }

        val content = extractContentMetadata(event)
        content.description?.let { return it }

        val taggedTitle = extractFirstTagValue(event, setOf("title", "name", "subject"))
        val contentTitle = content.title
        if (!taggedTitle.isNullOrBlank() && !contentTitle.isNullOrBlank() && !taggedTitle.equals(contentTitle, true)) {
            return contentTitle
        }
        return null
    }

    private fun extractTopicTags(event: NostrEvent): List<String> {
        val seen = mutableSetOf<String>()
        return event.tags.mapNotNull { tag ->
            if (tag.size < 2 || !tag[0].trim().equals("t", true)) return@mapNotNull null
            val value = tag[1].trim()
            if (value.isBlank()) return@mapNotNull null
            if (seen.add(value.lowercase())) value else null
        }
    }

    private fun extractFirstTagValue(event: NostrEvent, keys: Set<String>): String? {
        for (tag in event.tags) {
            if (tag.size < 2) continue
            if (!keys.contains(tag[0].trim().lowercase())) continue
            val value = tag[1].trim()
            if (value.isNotBlank()) return value
        }
        return null
    }

    private fun extractFirstImetaValue(event: NostrEvent, keys: Set<String>): String? {
        for (tag in event.tags) {
            if (!tag.firstOrNull().orEmpty().equals("imeta", true)) continue
            for (rawEntry in tag.drop(1)) {
                val entry = rawEntry.trim()
                val lower = entry.lowercase()
                for (key in keys) {
                    val prefix = "$key "
                    if (lower.startsWith(prefix)) {
                        val value = entry.drop(prefix.length).trim()
                        if (value.isNotBlank()) return value
                    }
                }
            }
        }
        return null
    }

    private data class ContentMetadata(val title: String?, val description: String?)

    private fun extractContentMetadata(event: NostrEvent): ContentMetadata {
        val trimmed = event.content.trim()
        if (trimmed.isBlank()) return ContentMetadata(null, null)

        runCatching {
            val json = JsonParser.parseString(trimmed) as? JsonObject
            if (json != null) {
                val title = extractString(json, listOf("title", "name", "subject"))
                val description = extractString(json, listOf("summary", "description", "desc", "alt", "text", "content", "body", "caption"))
                if (title != null || description != null) return ContentMetadata(title, description)
            }
        }

        // Mentions (nostr:npub…) are long codes: a title made of one is unreadable.
        val textOnly = SPACES.replace(MENTIONS.replace(urlRegex.replace(trimmed, ""), ""), " ").trim()
        if (textOnly.isBlank()) return ContentMetadata(null, null)
        val lines = textOnly.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return ContentMetadata(null, null)
        if (lines.size == 1) return ContentMetadata(lines[0], null)
        return ContentMetadata(lines[0], lines.drop(1).joinToString(" ").ifBlank { null })
    }

    private fun extractString(json: JsonObject, keys: List<String>): String? {
        val allowed = keys.map { it.lowercase() }.toSet()
        for ((key, value) in json.entrySet()) {
            if (!allowed.contains(key.lowercase()) || !value.isJsonPrimitive) continue
            val str = value.asString.trim()
            if (str.isNotBlank()) return str
        }
        return null
    }

    private fun extractUrls(text: String): List<String> = urlRegex.findAll(text).map { it.value }.toList()
    private fun firstUrl(text: String): String? = urlRegex.find(text)?.value

    private fun cleanUrlCandidate(raw: String): String {
        var value = raw.trim().trim('"', '\'')
        if (value.startsWith("<") && value.endsWith(">") && value.length > 2) {
            value = value.drop(1).dropLast(1)
        }
        while (value.isNotEmpty() && value.last() in ".,;:!?)])}\"'") {
            value = value.dropLast(1)
        }
        return value
    }

    private fun extension(rawUrl: String): String {
        val path = runCatching { URI(cleanUrlCandidate(rawUrl)).path.orEmpty() }
            .getOrElse { cleanUrlCandidate(rawUrl).substringBefore('?').substringBefore('#') }
        return path.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    }

    private fun host(rawUrl: String): String = runCatching {
        URI(cleanUrlCandidate(rawUrl)).host.orEmpty().lowercase()
    }.getOrDefault("")

    private fun deduplicated(events: List<NostrEvent>): List<NostrEvent> {
        val seen = mutableSetOf<String>()
        return events.filter { seen.add(it.id) }
    }
}
