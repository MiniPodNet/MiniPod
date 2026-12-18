package net.minipod.android.core.blossom

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import timber.log.Timber

/**
 * Resolves a Nostr author's preferred Blossom servers via their published BUD-03 list
 * (kind 10063 — `server` tags carry mirror URLs the author has uploaded their blobs to).
 *
 * Per-author results are memoized for the session — we don't refetch on every audio post
 * because the list barely changes and re-querying on each swipe would defeat the latency win.
 */
class BlossomServerList(
    private val relayPool: RelayPool
) {

    private data class Entry(val urls: List<String>, val fetchedAtMs: Long)

    private val cache = HashMap<String, Entry>()
    private val mutex = Mutex()

    suspend fun forAuthor(pubkeyHex: String): List<String> {
        if (pubkeyHex.isBlank()) return emptyList()
        val key = pubkeyHex.lowercase()
        mutex.withLock { cache[key] }?.let { return it.urls }

        val urls = runCatching { fetch(key) }
            .getOrElse {
                Timber.w(it, "[BlossomServerList] fetch failed for %s", key.take(8))
                emptyList()
            }
        mutex.withLock {
            cache[key] = Entry(urls = urls, fetchedAtMs = System.currentTimeMillis())
        }
        return urls
    }

    private suspend fun fetch(pubkeyHex: String): List<String> {
        val filter = NostrFilter(
            authors = listOf(pubkeyHex),
            kinds = listOf(NostrKind.BLOSSOM_SERVER_LIST),
            limit = 1
        )
        val events = relayPool.query(
            filters = listOf(filter),
            timeoutMs = QUERY_TIMEOUT_MS,
            eoseQuorumFraction = EOSE_QUORUM
        )
        val latest = events.maxByOrNull { it.created_at } ?: return emptyList()
        return latest.tags
            .filter { it.size >= 2 && it[0].equals("server", ignoreCase = true) }
            .map { normalize(it[1]) }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun normalize(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) return trimmed
        return "https://$trimmed"
    }

    /** Known-good public Blossom mirrors used as a backstop when an author has no kind:10063. */
    fun defaultFallbacks(): List<String> = DEFAULT_FALLBACKS

    companion object {
        const val QUERY_TIMEOUT_MS = 1500L
        const val EOSE_QUORUM = 0.6f

        // Conservative shortlist — these are public mirrors that have been broadly reliable
        // in the Nostr ecosystem. The race-and-verify logic in BlobResolver protects us from
        // a stale or tampered mirror because SHA-256 verification rejects bad bytes.
        val DEFAULT_FALLBACKS: List<String> = listOf(
            "https://blossom.primal.net",
            "https://cdn.satellite.earth",
            "https://blossom.band",
            "https://nostr.download",
            "https://blossom.nostr.build"
        )
    }
}
