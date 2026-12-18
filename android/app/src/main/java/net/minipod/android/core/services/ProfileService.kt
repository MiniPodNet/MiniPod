package net.minipod.android.core.services

import android.content.SharedPreferences
import com.google.gson.Gson
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.PrimalConfig
import net.minipod.android.core.nostr.PrimalUserStats
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.domain.models.ZapRecord

class ProfileService(
    private val relayPool: RelayPool,
    private val prefs: SharedPreferences,
    private val gson: Gson
) {
    private companion object {
        // Profile metadata is enrichment, not source-of-truth: 80% of relays EOSEing is
        // enough, and it stops one slow relay from pinning these queries to full timeout.
        const val EOSE_QUORUM = 0.8f
        const val MAX_CACHED = 1_500
    }

    private val memCache = mutableMapOf<String, UserProfile>()

    suspend fun fetchProfile(pubkeyHex: String): UserProfile =
        fetchProfiles(listOf(pubkeyHex))[pubkeyHex] ?: fallback(pubkeyHex)

    /** Profiles saved on this phone, to show names at once while fresh ones load. */
    fun cachedProfiles(pubkeys: Collection<String>): Map<String, UserProfile> =
        pubkeys.distinct().mapNotNull { pk -> cached(pk)?.let { pk to it } }.toMap()

    private fun cached(pubkey: String): UserProfile? =
        synchronized(memCache) { memCache[pubkey] } ?: loadCached(pubkey)

    /** Forgets this session's copy, so the next fetch asks the relays (after an edit). */
    fun invalidate(pubkey: String) { synchronized(memCache) { memCache.remove(pubkey) } }

    suspend fun fetchProfiles(pubkeys: List<String>): Map<String, UserProfile> {
        val result = mutableMapOf<String, UserProfile>()
        val missing = mutableListOf<String>()
        for (pk in pubkeys.distinct()) {
            val known = synchronized(memCache) { memCache[pk] }
            if (known != null) result[pk] = known else missing.add(pk)
        }
        missing.chunked(80).forEach { chunk ->
            val filter = NostrFilter(authors = chunk, kinds = listOf(NostrKind.METADATA), limit = chunk.size * 2)
            val events = relayPool.query(listOf(filter), timeoutMs = 4_000, eoseQuorumFraction = EOSE_QUORUM)
            val latest = events.groupBy { it.pubkey }.mapValues { (_, list) -> list.maxBy { it.created_at } }
            val fresh = mutableMapOf<String, UserProfile>()
            for (pk in chunk) {
                val event = latest[pk]
                if (event != null) {
                    val profile = parseProfile(pk, event.content)
                    synchronized(memCache) { memCache[pk] = profile }
                    fresh[pk] = profile
                    result[pk] = profile
                } else {
                    // Not found this time: use the last copy, but ask again next time.
                    result[pk] = loadCached(pk) ?: fallback(pk)
                }
            }
            saveCache(fresh)
        }
        return result
    }

    /**
     * People by name in the order the relay sends them. Use with a pool of one relay that orders
     * results by reputation (Vertex), so a well-known name comes before look-alikes.
     */
    suspend fun searchProfilesInRelayOrder(query: String, limit: Int = 20): List<UserProfile> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val events = relayPool.query(listOf(NostrFilter(kinds = listOf(NostrKind.METADATA), limit = limit, search = q)), timeoutMs = 2_500)
        val seen = mutableSetOf<String>()
        return events.filter { seen.add(it.pubkey) }.map { parseProfile(it.pubkey, it.content) }
    }

    suspend fun searchProfiles(query: String, limit: Int = 20): List<UserProfile> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()

        val filter = NostrFilter(kinds = listOf(NostrKind.METADATA), limit = 100, search = q)
        // Search is exploratory: 2 of 3 search relays answering is plenty — don't let one
        // dead relay pin results to the full timeout.
        val events = relayPool.query(listOf(filter), timeoutMs = 8_000, eoseQuorumFraction = 0.67f)

        val latestByPubkey = mutableMapOf<String, NostrEvent>()
        for (event in events) {
            val existing = latestByPubkey[event.pubkey]
            if (existing == null || event.created_at > existing.created_at) {
                latestByPubkey[event.pubkey] = event
            }
        }

        return latestByPubkey.values
            .sortedByDescending { it.created_at }
            .take(limit)
            .map { parseProfile(it.pubkey, it.content) }
    }

    /** A new account's first profile: just the name. */
    suspend fun publishNewProfile(name: String, signer: net.minipod.android.core.nostr.EventSigner, picture: String? = null): Boolean {
        val json = com.google.gson.JsonObject().apply {
            if (name.isNotEmpty()) { addProperty("name", name); addProperty("display_name", name) }
            if (picture != null) addProperty("picture", picture)
        }
        val event = signer.sign(
            net.minipod.android.core.nostr.UnsignedEvent(signer.publicKeyHex, System.currentTimeMillis() / 1000, NostrKind.METADATA, emptyList(), json.toString())
        )
        invalidate(signer.publicKeyHex)
        return relayPool.publishConfirmed(event)
    }

    /**
     * Puts the Lightning address on the public profile (kind 0), keeping every other field. Fails
     * rather than publishing from scratch when relays don't answer.
     */
    suspend fun publishLightningAddress(address: String, signer: net.minipod.android.core.nostr.EventSigner): Boolean {
        val result = relayPool.queryWithStatus(
            listOf(NostrFilter(authors = listOf(signer.publicKeyHex), kinds = listOf(NostrKind.METADATA), limit = 1)), 6_000, EOSE_QUORUM
        )
        val existing = result.events.maxByOrNull { it.created_at }
        if (existing == null && !result.isComplete) return false
        val json = existing?.content?.let { runCatching { com.google.gson.JsonParser.parseString(it).asJsonObject }.getOrNull() } ?: com.google.gson.JsonObject()
        if (address.isEmpty()) json.remove("lud16") else json.addProperty("lud16", address)
        val event = signer.sign(
            net.minipod.android.core.nostr.UnsignedEvent(signer.publicKeyHex, System.currentTimeMillis() / 1000, NostrKind.METADATA, emptyList(), json.toString())
        )
        if (!relayPool.publishConfirmed(event)) return false
        invalidate(signer.publicKeyHex)
        return true
    }

    /** The person's public saved clips, newest save first; null when relays didn't answer. */
    suspend fun fetchSavedIds(pubkeyHex: String): List<String>? {
        val result = relayPool.queryWithStatus(
            listOf(NostrFilter(authors = listOf(pubkeyHex), kinds = listOf(NostrKind.BOOKMARK_LIST), limit = 1)), 6_000, EOSE_QUORUM
        )
        val latest = result.events.maxByOrNull { it.created_at } ?: return if (result.isComplete) emptyList() else null
        return latest.tags.filter { it.size >= 2 && it[0] == "e" }.map { it[1] }.reversed().distinct()
    }

    suspend fun fetchFollowList(pubkeyHex: String): List<String> {
        val filter = NostrFilter(authors = listOf(pubkeyHex), kinds = listOf(NostrKind.CONTACT_LIST), limit = 1)
        val event = relayPool.query(listOf(filter), timeoutMs = 6000, eoseQuorumFraction = EOSE_QUORUM)
            .maxByOrNull { it.created_at }
            ?: return emptyList()
        return event.tags
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1] }
            .distinct()
    }

    suspend fun fetchFollowers(pubkeyHex: String, limit: Int = 200): List<String> {
        val filter = NostrFilter(kinds = listOf(NostrKind.CONTACT_LIST), limit = limit, p = listOf(pubkeyHex))
        return relayPool.query(listOf(filter), timeoutMs = 7000)
            .map { it.pubkey }
            .filter { it != pubkeyHex }
            .distinct()
    }

    suspend fun fetchUserStats(pubkeyHex: String): PrimalUserStats? {
        val filter = NostrFilter(
            authors = listOf(PrimalConfig.STATS_PUBKEY),
            kinds = listOf(NostrKind.PRIMAL_USER_STATS),
            limit = 1,
            d = listOf(pubkeyHex)
        )
        val event = relayPool.query(listOf(filter), timeoutMs = 5000)
            .maxByOrNull { it.created_at }
            ?: return null

        fun tagInt(name: String): Int {
            return event.tags.firstOrNull { it.firstOrNull() == name }?.getOrNull(1)?.toIntOrNull() ?: 0
        }

        val followers = tagInt("followers_count")
        val following = tagInt("following_count")
        val notes = tagInt("note_count")
        if (followers == 0 && following == 0 && notes == 0) return null
        return PrimalUserStats(
            followersCount = followers,
            followingCount = following,
            noteCount = notes
        )
    }

    suspend fun fetchRepostEventIds(pubkeyHex: String, limit: Int = 100): List<String> {
        val filter = NostrFilter(authors = listOf(pubkeyHex), kinds = listOf(NostrKind.REPOST, NostrKind.GENERIC_REPOST), limit = limit)
        return relayPool.query(listOf(filter), timeoutMs = 6000)
            .sortedByDescending { it.created_at }
            .mapNotNull { event -> event.tags.firstOrNull { it.firstOrNull() == "e" }?.getOrNull(1) }
            .distinct()
    }

    suspend fun fetchZapRecords(recipientPubkey: String, limit: Int = 100): List<ZapRecord> {
        val filter = NostrFilter(kinds = listOf(NostrKind.ZAP_RECEIPT), limit = limit, p = listOf(recipientPubkey))
        return relayPool.query(listOf(filter), timeoutMs = 7000)
            .mapNotNull { event ->
                val amount = (event.tags.firstOrNull { it.firstOrNull() == "amount" }?.getOrNull(1)?.toIntOrNull() ?: 0) / 1000
                if (amount <= 0) return@mapNotNull null
                ZapRecord(
                    id = event.id,
                    senderPubkey = event.pubkey,
                    amount = amount,
                    timestamp = event.created_at,
                    comment = event.content.ifBlank { null }
                )
            }
            .sortedByDescending { it.timestamp }
    }

    private fun parseProfile(pubkey: String, content: String): UserProfile {
        return try {
            @Suppress("UNCHECKED_CAST")
            val json = gson.fromJson(content, Map::class.java) as Map<String, Any?>
            val name = (json["name"] as? String).orEmpty()
            val displayName = ((json["display_name"] ?: json["displayName"]) as? String).orEmpty()
            val picture = (json["picture"] as? String).orEmpty()
            val about = (json["about"] as? String).orEmpty()
            val nip05 = (json["nip05"] as? String).orEmpty()
            val lud16 = (json["lud16"] as? String).orEmpty()
            val banner = (json["banner"] as? String).orEmpty()
            UserProfile(
                pubkeyHex = pubkey,
                name = name,
                displayName = displayName,
                about = about,
                picture = picture,
                banner = banner,
                nip05 = nip05,
                lud16 = lud16
            )
        } catch (_: Exception) {
            fallback(pubkey)
        }
    }

    private fun fallback(pubkey: String) = UserProfile(pubkeyHex = pubkey)

    /** In one write: each write saves the whole file. */
    private fun saveCache(profiles: Map<String, UserProfile>) {
        if (profiles.isEmpty()) return
        val edit = prefs.edit()
        // Only names seen lately are worth keeping; the rest load again when needed.
        if (prefs.all.size > MAX_CACHED) edit.clear()
        profiles.forEach { (pubkey, profile) -> edit.putString("profile.$pubkey", gson.toJson(profile)) }
        edit.apply()
    }

    private fun loadCached(pubkey: String): UserProfile? {
        val json = prefs.getString("profile.$pubkey", null) ?: return null
        return try { gson.fromJson(json, UserProfile::class.java) } catch (_: Exception) { null }
    }
}
