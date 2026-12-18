package net.minipod.android.core.services

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minipod.android.domain.models.AudioPost
import java.net.URI

/**
 * Device-local record of which MiniPicks audio the user has already heard, so the MiniPicks
 * feed can hide it. Faithful port of the iOS `MiniPicksListenHistory`:
 *
 *  - tracks both the nostr event id AND a normalized audio URL, so the same clip re-posted
 *    under a fresh event id is still treated as listened;
 *  - stamps each entry with a timestamp and prunes to the most-recent [MAX_ENTRIES].
 *
 * Used by every feed: a clip already heard never plays by itself again. (The name and stored
 * keys say "minipicks", which is where this started.)
 */
class MiniPicksListenHistory(
    private val prefs: SharedPreferences,
    private val gson: Gson
) {
    private companion object {
        const val IDS_KEY = "net.minipod.minipicks.listened.ids.v1"
        const val URLS_KEY = "net.minipod.minipicks.listened.urls.v1"
        const val MAX_ENTRIES = 5_000
    }

    private val mapType = object : TypeToken<MutableMap<String, Long>>() {}.type

    // In-memory mirror of the persisted maps. contains() runs in tight loops — the MiniPicks
    // page scan and every auto-advance — so deserializing the JSON out of SharedPreferences
    // per call was a real hot spot. The maps load once and write through on markListened.
    private val lock = Any()
    /** One at a time, so an older copy never lands over a newer one. */
    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var idsCache: MutableMap<String, Long>? = null
    private var urlsCache: MutableMap<String, Long>? = null

    /** Forgets everything listened to, e.g. when the account is deleted. */
    fun clear() = synchronized(lock) {
        idsCache = mutableMapOf()
        urlsCache = mutableMapOf()
        saver.execute { prefs.edit().remove(IDS_KEY).remove(URLS_KEY).apply() }
    }

    fun contains(post: AudioPost): Boolean = synchronized(lock) {
        if (ids().containsKey(post.id)) return true
        val key = normalizedAudioUrlKey(post.audioUrl) ?: return false
        urls().containsKey(key)
    }

    fun markListened(post: AudioPost) {
        val now = System.currentTimeMillis() / 1000L
        synchronized(lock) {
            val ids = ids()
            ids[post.id] = now
            idsCache = prune(ids)
            saveMap(IDS_KEY, idsCache!!)

            val key = normalizedAudioUrlKey(post.audioUrl) ?: return
            val urls = urls()
            urls[key] = now
            urlsCache = prune(urls)
            saveMap(URLS_KEY, urlsCache!!)
        }
    }

    /** Caller must hold [lock]. */
    private fun ids(): MutableMap<String, Long> =
        idsCache ?: loadMap(IDS_KEY).also { idsCache = it }

    /** Caller must hold [lock]. */
    private fun urls(): MutableMap<String, Long> =
        urlsCache ?: loadMap(URLS_KEY).also { urlsCache = it }

    private fun loadMap(key: String): MutableMap<String, Long> {
        val json = prefs.getString(key, null) ?: return mutableMapOf()
        return runCatching { gson.fromJson<MutableMap<String, Long>>(json, mapType) }
            .getOrNull() ?: mutableMapOf()
    }

    private fun saveMap(key: String, map: Map<String, Long>) {
        // Writing thousands of entries takes long enough to make a scroll stutter: off the main thread.
        val copy = HashMap(map)
        saver.execute { prefs.edit().putString(key, gson.toJson(copy)).apply() }
    }

    private fun prune(map: MutableMap<String, Long>): MutableMap<String, Long> {
        if (map.size <= MAX_ENTRIES) return map
        return map.entries
            .sortedByDescending { it.value }
            .take(MAX_ENTRIES)
            .associateTo(mutableMapOf()) { it.key to it.value }
    }

    /**
     * scheme + host + path + query, lowercasing scheme/host and keeping the percent-encoded
     * path/query. Matches the iOS URLComponents-based normalization (port and userinfo dropped).
     */
    private fun normalizedAudioUrlKey(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val path = uri.rawPath.orEmpty()
            val query = uri.rawQuery
            buildString {
                append(scheme).append("://").append(host).append(path)
                if (query != null) append('?').append(query)
            }
        }.getOrNull()
    }
}
