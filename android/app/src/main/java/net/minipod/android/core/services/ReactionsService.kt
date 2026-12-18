package net.minipod.android.core.services

import com.google.gson.Gson
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import net.minipod.android.core.nostr.Bolt11
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool

/**
 * Counts for each clip, from what the connected relays hold. Nostr has no central counter:
 * another app on other relays can show slightly different numbers. Mirrors iOS.
 */
class ReactionsService(private val relayPool: RelayPool, private val gson: Gson) {

    data class EngagementStats(
        val likes: Int = 0,
        val reposts: Int = 0,
        /** Zapped in total, in sats. */
        val zapSats: Int = 0,
        val comments: Int = 0,
        val saves: Int = 0,
        val viewerLiked: Boolean = false,
        val viewerReposted: Boolean = false,
        val viewerZapped: Boolean = false
    )

    suspend fun fetchEngagementStats(eventIds: List<String>, viewerPubkey: String? = null): Map<String, EngagementStats> =
        coroutineScope {
            // In small groups, so one popular clip's likes can't use up the whole limit.
            eventIds.distinct().chunked(12).map { async { fetchGroup(it, viewerPubkey) } }
                .fold(emptyMap()) { all, part -> all + part.await() }
        }

    private suspend fun fetchGroup(ids: List<String>, viewer: String?): Map<String, EngagementStats> = coroutineScope {
        val targets = ids.toSet()
        suspend fun events(vararg kinds: Int) =
            // Opportunistic: 80% of relays answering is plenty.
            relayPool.query(listOf(NostrFilter(kinds = kinds.toList(), limit = 500, e = ids)), 6_000, 0.8f).distinctBy { it.id }

        val reactions = async { events(NostrKind.REACTION) }
        val reposts = async { events(NostrKind.REPOST, NostrKind.GENERIC_REPOST) }
        val zaps = async { events(NostrKind.ZAP_RECEIPT) }
        val comments = async { events(NostrKind.VOICE_COMMENT) }
        val saves = async { events(NostrKind.BOOKMARK_LIST, NostrKind.BOOKMARK_SET) }

        val stats = ids.associateWith { EngagementStats() }.toMutableMap()
        fun change(id: String, block: (EngagementStats) -> EngagementStats) { stats[id]?.let { stats[id] = block(it) } }

        // One like, repost or save per person, however many they sent.
        val counted = HashSet<String>()
        for (event in reactions.await()) {
            // Any reaction but "-" (a dislike) is a like, as in other Nostr apps.
            if (event.content.trim() == "-") continue
            // The reacted-to event is the last e tag (NIP-25).
            val id = event.tags.lastOrNull { it.firstOrNull() == "e" }?.getOrNull(1) ?: continue
            if (id !in targets || !counted.add("like${event.pubkey}$id")) continue
            change(id) { it.copy(likes = it.likes + 1, viewerLiked = it.viewerLiked || event.pubkey == viewer) }
        }
        for (event in reposts.await()) for (id in referenced(event, targets)) {
            if (!counted.add("repost${event.pubkey}$id")) continue
            change(id) { it.copy(reposts = it.reposts + 1, viewerReposted = it.viewerReposted || event.pubkey == viewer) }
        }
        for (event in saves.await()) for (id in referenced(event, targets)) {
            if (counted.add("save${event.pubkey}$id")) change(id) { it.copy(saves = it.saves + 1) }
        }
        for (event in comments.await()) for (id in referenced(event, targets)) {
            if (!net.minipod.android.core.nostr.MPDeletedClips.contains(event.id)) change(id) { it.copy(comments = it.comments + 1) }
        }
        for (event in zaps.await()) {
            val zap = zapFrom(event) ?: continue
            change(zap.eventId) { it.copy(zapSats = it.zapSats + zap.sats, viewerZapped = it.viewerZapped || zap.sender == viewer) }
        }
        stats
    }

    data class Zap(val eventId: String, val sats: Int, val sender: String)

    /**
     * The clip, amount and sender in a zap receipt (NIP-57). The amount comes from the paid
     * invoice; a receipt whose request names a different amount or clip isn't counted.
     */
    fun zapFrom(receipt: NostrEvent): Zap? {
        fun tag(name: String, tags: List<List<String>>) = tags.firstOrNull { it.firstOrNull() == name }?.getOrNull(1)
        val msats = tag("bolt11", receipt.tags)?.let { Bolt11.amountMsats(it) } ?: return null
        if (msats < 1000) return null
        val request = tag("description", receipt.tags)
            ?.let { runCatching { gson.fromJson(it, NostrEvent::class.java) }.getOrNull() } ?: return null
        if (request.kind != NostrKind.ZAP_REQUEST) return null
        val id = tag("e", request.tags) ?: return null
        tag("amount", request.tags)?.toLongOrNull()?.let { if (it != msats) return null }
        tag("e", receipt.tags)?.let { if (it != id) return null }
        return Zap(id, (msats / 1000).toInt(), request.pubkey)
    }

    private fun referenced(event: NostrEvent, targets: Set<String>): Set<String> =
        event.tags.filter { it.size >= 2 && it[0].equals("e", true) && it[1] in targets }.map { it[1] }.toSet()
}
