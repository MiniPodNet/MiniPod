package net.minipod.android.core.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.domain.models.AudioPost
import org.json.JSONArray
import org.json.JSONObject

// Ask: finding and playing clips. Ask can do two things in the app, and only these: look for public
// clips, and play one it found. The app does the looking on this phone and tells Gemini the titles;
// it never sees private chats or Friends clips. Mirrors iOS TalkClips.swift.

class TalkClips(private val feed: FeedService, private val profiles: ProfileService) {
    /** The clips found last, numbered from 1 as Ask reads them out. */
    private var found: List<AudioPost> = emptyList()
    /** The same clips while they're on screen. The next question hides them, but "play it" still works. */
    var shown by mutableStateOf<List<AudioPost>>(emptyList()); private set
    /** Plays a clip and closes the conversation. */
    var onPlay: (AudioPost) -> Unit = {}

    fun clear() { found = emptyList(); shown = emptyList() }
    fun hide() { shown = emptyList() }

    /** Answers one request from Gemini. */
    suspend fun run(name: String, args: JSONObject, follows: Set<String>, blocked: Set<String>): JSONObject = when (name) {
        "find_clips" -> {
            val query = args.optString("query").trim().take(80)
            val following = args.optString("from") == "following"
            val posts = find(query, following, follows, blocked)
            found = posts
            shown = posts
            if (posts.isEmpty()) JSONObject().put("clips", JSONArray())
                .put("note", if (following && follows.isEmpty()) "The person doesn't follow anyone yet." else "Nothing found.")
            else JSONObject().put("clips", JSONArray().apply {
                posts.forEachIndexed { i, post ->
                    put(JSONObject().put("number", i + 1).put("title", title(post)).put("by", post.username)
                        .put("seconds", post.duration).put("posted", post.relativeTimestamp))
                }
            })
        }
        "play_clip" -> {
            val number = args.optInt("number", 0)
            val post = found.getOrNull(number - 1)
            if (post == null) JSONObject().put("error", "No clip with that number. Find clips first.")
            else { onPlay(post); JSONObject().put("ok", true) }
        }
        else -> JSONObject().put("error", "Unknown")
    }

    // Reading and sorting hundreds of clips happens off the screen's thread, so Ask never stutters.
    private suspend fun find(query: String, following: Boolean, follows: Set<String>, blocked: Set<String>): List<AudioPost> = withContext(Dispatchers.Default) {
        val words = words(query)
        var posts: List<AudioPost> = if (following) {
            if (follows.isEmpty()) emptyList()
            else runCatching { feed.fetchFollowingFeed(follows.toList(), limit = if (words.isEmpty()) 20 else 100) }.getOrDefault(emptyList())
        } else {
            val picks = async { runCatching { feed.fetchMiniPicksFeed(limit = if (words.isEmpty()) 20 else 200) }.getOrDefault(emptyList()) }
            val others = words.take(3).flatMap { w ->
                listOf(async { runCatching { feed.searchAudioPostsClientSide(w) }.getOrDefault(emptyList()) },
                    async { runCatching { feed.searchAudioPostsByHashtag(w) }.getOrDefault(emptyList()) })
            }
            picks.await() + others.awaitAll().flatten()
        }
        posts = posts.distinctBy { it.id }.filter { it.pubkey !in blocked && feed.isLikelyPlayable(it) }
        posts = if (words.isEmpty()) posts.sortedByDescending { it.timestamp }
        else posts.map { it to score(it, words) }.filter { it.second > 0 }
            // The clips that match most of what was asked for, the newest first among equals.
            .sortedWith(compareByDescending<Pair<AudioPost, Int>> { it.second }.thenByDescending { it.first.timestamp }).map { it.first }
        posts = posts.take(LIMIT)
        val names = runCatching { profiles.fetchProfiles(posts.map { it.pubkey }.distinct()) }.getOrDefault(emptyMap())
        posts.map { post ->
            val p = names[post.pubkey] ?: return@map post
            post.copy(username = p.displayNameOrName, avatarUrl = p.picture.ifBlank { null } ?: post.avatarUrl,
                lightningAddress = p.lud16.ifBlank { null } ?: post.lightningAddress)
        }
    }

    companion object {
        private const val LIMIT = 5
        private val smallWords = setOf("the", "and", "for", "about", "with", "from", "some", "any", "clip", "clips", "audio", "new", "latest")

        fun title(post: AudioPost): String {
            val t = post.title.trim()
            if (t.isNotEmpty()) return t.take(140)
            val text = post.description.trim()
            return if (text.isEmpty()) "Untitled clip" else text.take(140)
        }

        private fun tokens(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        private fun words(query: String) = tokens(query).filter { it.length > 1 && it !in smallWords }

        /** Whole words count, and so do word beginnings ("ferment" finds "fermentation"). */
        private fun score(post: AudioPost, words: List<String>): Int {
            val title = tokens(post.title)
            val rest = tokens(post.description) + post.tags.flatMap(::tokens)
            return words.sumOf { word ->
                val starts = { token: String -> token == word || (word.length > 3 && token.startsWith(word)) }
                when { title.any(starts) -> 3; rest.any(starts) -> 1; else -> 0 }.toInt()
            }
        }
    }
}

/** How this version of the app works, sent with each conversation so Ask's help matches what's on screen. */
object TalkGuide {
    const val TEXT = """This is the MiniPod Android app. The bar at the bottom has four tabs: Home, Chats, Ask, Profile.
Home: public clips play one after another. Tap the feed's name at the top to switch between MiniPicks (clips picked by MiniPod), Follow (people you follow, and clips friends shared with you) and Global (everyone), or to choose topics and time. The magnifying glass at the top left searches people, clips and topics.
Record a clip: on Home, tap the orange plus at the top right. Hold the mic to talk, or tap to start and tap to stop, up to 2 minutes, or upload an audio file. Listen back, add a title if you like, then choose who hears it: Everyone (public) or Friends (private, only people you picked). Then tap post or send.
On a clip: heart to like, speech bubble for replies, arrows to repost, lightning to zap (send sats to the maker from a Lightning wallet), bookmark to save, and the share button. Reply answers with your voice. 1.0x changes the speed.
Chats: private voice notes with one person or a group. Only the people in the chat can hear them. On the list of chats, hold the small mic and talk, then choose who gets it in Send to: a chat, someone else, a new group, or a link for someone not on MiniPod. Inside a chat, hold the small mic and talk, let go to send. When you add people to a group you can share earlier notes with them. Notes from people you don't follow wait in Requests.
Profile: your clips, saved clips and drafts. Edit profile, Share and Friends are buttons there. Friends is the list of people who hear your Friends clips. Tap your name to switch or add an account. The bell shows notifications, the gear opens Settings.
Settings: themes, account and key backup, notifications, what Ask remembers, blocked people, relays, and delete account.
Public clips can't be fully taken back once posted. Your account is a Nostr key: back it up in Settings, because nobody can recover it for you."""
}
