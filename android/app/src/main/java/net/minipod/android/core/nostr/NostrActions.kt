package net.minipod.android.core.nostr

import com.google.gson.Gson
import net.minipod.android.presentation.mp.MPStore

// Small events the app signs: likes, reposts, deletions, reports. Mirrors iOS NIP25, NIP18,
// NIP09 and NIP56.

object NostrActions {
    private fun now() = System.currentTimeMillis() / 1000L

    /** NIP-25 like. */
    suspend fun reaction(eventId: String, author: String, signer: EventSigner, content: String = "+"): NostrEvent =
        signer.sign(
            UnsignedEvent(signer.publicKeyHex, now(), NostrKind.REACTION, listOf(listOf("e", eventId), listOf("p", author)), content)
        )

    /** NIP-18 repost: kind 6 for text notes, kind 16 for everything else, such as voice clips. */
    suspend fun repost(event: NostrEvent, relayUrl: String, signer: EventSigner, gson: Gson): NostrEvent {
        val isNote = event.kind == NostrKind.TEXT_NOTE
        val tags = listOf(listOf("e", event.id, relayUrl), listOf("p", event.pubkey)) +
            if (isNote) emptyList() else listOf(listOf("k", event.kind.toString()))
        return signer.sign(
            UnsignedEvent(signer.publicKeyHex, now(), if (isNote) NostrKind.REPOST else NostrKind.GENERIC_REPOST, tags, gson.toJson(event))
        )
    }

    /** NIP-09: asks relays to delete events this account published. */
    suspend fun deletion(events: List<Pair<String, Int>>, signer: EventSigner): NostrEvent =
        signer.sign(
            UnsignedEvent(
                signer.publicKeyHex, now(), NostrKind.DELETION,
                events.map { listOf("e", it.first) } + events.map { it.second }.distinct().sorted().map { listOf("k", it.toString()) },
                ""
            )
        )

    enum class ReportReason(val title: String) {
        spam("Spam"),
        profanity("Hate or harassment"),
        nudity("Sexual content"),
        illegal("Illegal or dangerous"),
        impersonation("Pretending to be someone"),
        other("Something else")
    }

    /** NIP-56: reports a clip, or the person when [eventId] is null. */
    suspend fun report(pubkey: String, eventId: String?, reason: ReportReason, signer: EventSigner): NostrEvent {
        val tags = if (eventId != null) listOf(listOf("e", eventId, reason.name), listOf("p", pubkey))
        else listOf(listOf("p", pubkey, reason.name))
        return signer.sign(UnsignedEvent(signer.publicKeyHex, now(), NostrKind.REPORT, tags, ""))
    }
}

/** A set of event ids kept on this phone and mirrored in memory, since lists check it per row. */
class MPIdStore(private val key: String) {
    private var cache: MutableSet<String>? = null

    private fun loaded(): MutableSet<String> =
        cache ?: MPStore.ids(key).toMutableSet().also { cache = it }

    @Synchronized fun contains(id: String): Boolean = loaded().contains(id)

    @Synchronized fun add(id: String) {
        if (loaded().add(id)) MPStore.saveIds(key, loaded())
    }

    @Synchronized fun clear() {
        cache = mutableSetOf()
        MPStore.saveIds(key, emptyList())
    }
}

/** Clips deleted on this phone: gone at once, even on relays that don't honour deletions. */
val MPDeletedClips = MPIdStore("deleted")

/** Clips reported on this phone, hidden from every list. */
val MPReportedClips = MPIdStore("reported")
