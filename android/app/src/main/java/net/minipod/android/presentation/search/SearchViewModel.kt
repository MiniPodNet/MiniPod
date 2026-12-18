package net.minipod.android.presentation.search

import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.nips.Nip19
import net.minipod.android.core.nostr.textUpTo
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.domain.models.UserProfile
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

data class SearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val hasSearched: Boolean = false,
    val audioPosts: List<AudioPost> = emptyList(),
    val profiles: List<UserProfile> = emptyList(),
    val error: String? = null
)

/**
 * Search needs NIP-50–capable relays. The default app relays do not support the `search` filter,
 * so we maintain a dedicated pool pointed only at search-capable relays. Mirrors the iOS
 * SearchViewModel which keeps a private RelayPool for the same reason.
 */
class SearchViewModel(
    private val mainRelayPool: RelayPool,
    val audioPlayer: AudioPlayer,
    private val okHttpClient: OkHttpClient,
    private val gson: Gson,
    profileCachePrefs: SharedPreferences
) : ViewModel() {

    private companion object {
        // relay.snort.social was removed: it rejects NIP-50 search REQs with CLOSED, so it
        // only ever stalled the quorum without contributing results.
        val SEARCH_RELAYS = listOf(
            "wss://relay.ditto.pub",
            "wss://nostr.wine",
            "wss://search.nos.today"
        )
        /** Puts well-known people first (Vertex, by web of trust); the others list in no useful order. */
        const val RANKED_SEARCH_RELAY = "wss://relay.vertexlab.io"

        /** Each person once, those whose name matches before those found by other text (bio, domain). */
        fun bestFirst(people: List<UserProfile>, query: String): List<UserProfile> {
            val seen = mutableSetOf<String>()
            val unique = people.filter { seen.add(it.pubkeyHex) }
            val q = query.trim().lowercase()
            fun nameMatches(u: UserProfile) = listOf(u.name, u.displayName, u.nip05.substringBefore("@")).any { it.lowercase().contains(q) }
            return unique.filter(::nameMatches) + unique.filterNot(::nameMatches)
        }
    }

    private val searchPool: RelayPool = RelayPool(okHttpClient, gson).also {
        it.connect(SEARCH_RELAYS)
    }
    private val searchFeedService = FeedService(searchPool)
    private val searchProfileService = ProfileService(searchPool, profileCachePrefs, gson)
    private val rankedPool: RelayPool = RelayPool(okHttpClient, gson).also { it.connect(listOf(RANKED_SEARCH_RELAY)) }
    private val rankedProfileService = ProfileService(rankedPool, profileCachePrefs, gson)

    // For npub/hex direct lookups we hit the main relays — better profile coverage than
    // search-only relays.
    private val lookupProfileService = ProfileService(mainRelayPool, profileCachePrefs, gson)

    // Client-side audio search against the main relays: the search relays don't reliably
    // index kind-1222, so NIP-50 alone returns nothing for audio. Mirrors iOS/PWA.
    private val mainFeedService = FeedService(mainRelayPool)

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState

    private var searchJob: Job? = null

    fun updateQuery(value: String) {
        _uiState.value = _uiState.value.copy(query = value, error = null)
        searchJob?.cancel()
        val trimmed = value.trim()
        if (trimmed.length < 2) {
            if (trimmed.isEmpty()) clear() else _uiState.value = _uiState.value.copy(isSearching = false)
            return
        }

        searchJob = viewModelScope.launch {
            delay(500)
            runSearch(trimmed)
        }
    }

    fun submitSearch() {
        val trimmed = _uiState.value.query.trim()
        if (trimmed.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch { runSearch(trimmed) }
    }

    fun clear() {
        searchJob?.cancel()
        _uiState.value = SearchUiState()
    }

    fun togglePlayback(post: AudioPost) {
        val playback = audioPlayer.state.value
        if (playback.currentPostId == post.id) {
            if (playback.isPlaying || playback.isBuffering) audioPlayer.pause() else audioPlayer.resume()
        } else {
            audioPlayer.play(post.audioUrl, post.id)
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Free the dedicated search pool when the VM dies.
        searchPool.disconnectAll()
        rankedPool.disconnectAll()
    }

    /** Returns hex pubkey if `query` is an npub or 64-char hex, otherwise null. */
    private fun resolveHexPubkey(query: String): String? {
        val q = query.trim().removePrefix("nostr:")
        if (q.lowercase().startsWith("nprofile1")) {
            return runCatching {
                val (_, bytes) = Nip19.decode(q.lowercase())
                // TLV: type 0 is the 32-byte public key.
                var i = 0
                while (i + 1 < bytes.size) {
                    val type = bytes[i].toInt()
                    val length = bytes[i + 1].toInt() and 0xff
                    if (type == 0 && length == 32) return@runCatching Nip19.bytesToHex(bytes.copyOfRange(i + 2, i + 34))
                    i += 2 + length
                }
                null
            }.getOrNull()
        }
        if (q.lowercase().startsWith("npub1")) {
            return runCatching {
                val (hrp, bytes) = Nip19.decode(q)
                if (hrp == "npub" && bytes.size == 32) Nip19.bytesToHex(bytes) else null
            }.getOrNull()
        }
        if (q.length == 64 && q.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return q.lowercase()
        }
        return null
    }

    /**
     * NIP-05 resolution: `name@domain` → hex pubkey via
     * `https://<domain>/.well-known/nostr.json?name=<name>`.
     *
     * Why this matters: when the user pastes the NIP-05 they saw in another client (e.g.
     * `flash@primal.net`), full-text NIP-50 search on relays won't match it — the address
     * lives in HTTPS-published JSON, not in the kind-0 metadata event content. Without
     * this resolver, the user just sees "No people found" even though the account exists.
     *
     * For shorthand like `flash@primal` (no TLD), we try a couple of common completions
     * — `primal.net` first, then `primal.com` — before giving up.
     */
    private suspend fun resolveNip05(query: String): String? {
        val trimmed = query.trim()
        if (!trimmed.contains('@')) return null
        val parts = trimmed.split('@', limit = 2)
        if (parts.size != 2) return null
        val name = parts[0].trim().lowercase()
        val rawDomain = parts[1].trim().lowercase()
        if (name.isEmpty() || rawDomain.isEmpty()) return null
        // Bail on obviously-bad domains (whitespace, control chars).
        if (rawDomain.any { it.isWhitespace() }) return null

        val candidateDomains = if (rawDomain.contains('.')) {
            listOf(rawDomain)
        } else {
            // Shorthand: try common TLDs. The fetch fails fast for non-existent domains.
            listOf("$rawDomain.net", "$rawDomain.com", "$rawDomain.org")
        }

        for (domain in candidateDomains) {
            val hex = tryFetchNip05(name, domain)
            if (hex != null) return hex
        }
        return null
    }

    private suspend fun tryFetchNip05(name: String, domain: String): String? = withContext(Dispatchers.IO) {
        val url = "https://$domain/.well-known/nostr.json?name=$name"
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.textUpTo() ?: return@use null
                val json = runCatching { gson.fromJson(body, JsonObject::class.java) }.getOrNull()
                    ?: return@use null
                val names = json.getAsJsonObject("names") ?: return@use null
                val hex = names.get(name)?.takeIf { !it.isJsonNull }?.asString
                    ?: names.get(name.lowercase())?.takeIf { !it.isJsonNull }?.asString
                hex?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            }
        }
            .onFailure { Timber.d(it, "[SearchVM] NIP-05 lookup failed for %s@%s", name, domain) }
            .getOrNull()
    }

    /** Polls until the search pool has at least one connection, or the timeout elapses. */
    private suspend fun waitForSearchConnection(timeoutMs: Long = 6_000) {
        if (searchPool.connectedCount.value > 0) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(250)
            if (searchPool.connectedCount.value > 0) return
        }
    }

    private suspend fun runSearch(query: String) {
        _uiState.value = _uiState.value.copy(
            isSearching = true,
            hasSearched = true,
            audioPosts = emptyList(),
            profiles = emptyList(),
            error = null
        )

        // Direct npub/hex lookup — bypass NIP-50 for better coverage on general relays.
        resolveHexPubkey(query)?.let { hex ->
            val profile = runCatching { lookupProfileService.fetchProfile(hex) }.getOrNull()
            // A pasted npub always finds the person, even one with no profile yet, so they can
            // still be followed or sent a private note.
            _uiState.value = _uiState.value.copy(
                isSearching = false,
                profiles = listOf(profile ?: UserProfile(pubkeyHex = hex)),
                audioPosts = emptyList()
            )
            return
        }

        // NIP-05 identifier (name@domain) — resolve to hex, then fetch profile from the main
        // pool. We do this BEFORE relay search because NIP-50 won't match NIP-05 addresses.
        resolveNip05(query)?.let { hex ->
            val profile = runCatching { lookupProfileService.fetchProfile(hex) }.getOrNull()
            if (profile != null) {
                _uiState.value = _uiState.value.copy(
                    isSearching = false,
                    profiles = listOf(profile),
                    audioPosts = emptyList()
                )
                return
            }
        }

        // A hashtag: every relay supports it, so the main relays answer.
        if (query.startsWith("#")) {
            val posts = runCatching { mainFeedService.searchAudioPostsByHashtag(query) }.getOrElse { emptyList() }
            _uiState.value = _uiState.value.copy(isSearching = false, audioPosts = posts)
            return
        }

        val oneWord = !query.trim().contains(' ')
        coroutineScope {
            // People show as soon as the search relays answer, without waiting for clips.
            launch {
                waitForSearchConnection()
                val people = coroutineScope {
                    val ranked = async { runCatching { rankedProfileService.searchProfilesInRelayOrder(query) }.getOrElse { emptyList() } }
                    val others = async { runCatching { searchProfileService.searchProfiles(query, limit = 20) }.getOrElse { emptyList() } }
                    ranked.await() + others.await()
                }
                val ranked = bestFirst(people, query)
                _uiState.value = _uiState.value.copy(profiles = ranked)
            }
            fun add(found: List<AudioPost>) {
                _uiState.value = _uiState.value.copy(
                    audioPosts = (_uiState.value.audioPosts + found).distinctBy { it.id }.sortedByDescending { it.timestamp }
                )
            }
            launch {
                waitForSearchConnection()
                add(runCatching { searchFeedService.searchAudioPosts(query, limit = 30) }.getOrElse { emptyList() })
            }
            launch { add(runCatching { mainFeedService.searchAudioPostsClientSide(query, limit = 30) }.getOrElse { emptyList() }) }
            if (oneWord) launch { add(runCatching { mainFeedService.searchAudioPostsByHashtag(query) }.getOrElse { emptyList() }) }
        }
        _uiState.value = _uiState.value.copy(isSearching = false)
    }
}
