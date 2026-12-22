package net.minipod.android.core.nostr

import com.google.gson.annotations.SerializedName
import net.minipod.android.core.nostr.nips.Nip19

// MARK: - Core Nostr Event

data class NostrEvent(
    val id: String = "",
    val pubkey: String = "",
    val created_at: Long = 0L,
    val kind: Int = 0,
    val tags: List<List<String>> = emptyList(),
    val content: String = "",
    val sig: String = ""
)

// MARK: - Unsigned Event (before signing)

data class UnsignedEvent(
    val pubkey: String,
    val created_at: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String
) {
    fun serialized(): String {
        val tagsJson = tags.joinToString(",") { tag ->
            "[${tag.joinToString(",") { "\"${it.escape()}\"" }}]"
        }
        return "[0,\"$pubkey\",$created_at,$kind,[$tagsJson],\"${content.escape()}\"]"
    }

    /**
     * NIP-01 canonical JSON escape. Must match what relays use to recompute the event id
     * (and therefore verify the signature) byte-for-byte. Missing escapes for backspace
     * (U+0008), form feed (U+000C), and other U+0000–U+001F control chars produced
     * different bytes locally vs. on the relay → invalid-signature rejections for any
     * content containing those chars.
     */
    private fun String.escape(): String {
        val sb = StringBuilder(length)
        for (c in this) {
            when {
                c == '\\'     -> sb.append("\\\\")
                c == '"'      -> sb.append("\\\"")
                c == '\n'     -> sb.append("\\n")
                c == '\r'     -> sb.append("\\r")
                c == '\t'     -> sb.append("\\t")
                c == '\b'     -> sb.append("\\b")
                c == '\u000C' -> sb.append("\\f")
                c.code < 0x20 -> sb.append("\\u%04x".format(c.code))
                else          -> sb.append(c)
            }
        }
        return sb.toString()
    }
}

// MARK: - Nostr Filter (for REQ subscriptions)

data class NostrFilter(
    val ids: List<String>? = null,
    val authors: List<String>? = null,
    val kinds: List<Int>? = null,
    val since: Long? = null,
    val until: Long? = null,
    val limit: Int? = null,
    @SerializedName("#e") val e: List<String>? = null,
    @SerializedName("#p") val p: List<String>? = null,
    @SerializedName("#d") val d: List<String>? = null,
    @SerializedName("#t") val t: List<String>? = null,
    val search: String? = null
) {
    /**
     * Whether [event] is what this filter asked for. Relays are untrusted: one can answer with
     * someone else's event or another kind, whose signature is just as valid.
     */
    fun matches(event: NostrEvent): Boolean {
        if (ids != null && event.id !in ids) return false
        if (authors != null && event.pubkey !in authors) return false
        if (kinds != null && event.kind !in kinds) return false
        if (since != null && event.created_at < since) return false
        if (until != null && event.created_at > until) return false
        fun tagged(name: String, wanted: List<String>?, ignoreCase: Boolean = false) =
            wanted == null || event.tags.any { tag -> tag.size > 1 && tag[0] == name && wanted.any { it.equals(tag[1], ignoreCase) } }
        return tagged("e", e) && tagged("p", p) && tagged("d", d) && tagged("t", t, ignoreCase = true)
    }
}

fun List<NostrFilter>.match(event: NostrEvent): Boolean = any { it.matches(event) }

// MARK: - Relay Message Types

sealed class RelayMessage {
    data class Event(val subscriptionId: String, val event: NostrEvent) : RelayMessage()
    data class Closed(val subscriptionId: String, val message: String) : RelayMessage()
}

// MARK: - Event Kind Constants

object NostrKind {
    const val METADATA = 0
    const val TEXT_NOTE = 1
    const val CONTACT_LIST = 3
    /** NIP-51 follow set (parameterized); MiniPod keeps private follows in one. */
    const val FOLLOW_SET = 30000
    const val REPOST = 6
    const val REACTION = 7
    const val DELETION = 5
    /** Reposts of anything but a text note (NIP-18), such as voice clips. */
    const val GENERIC_REPOST = 16
    const val REPORT = 1984
    const val ZAP_REQUEST = 9734
    const val ZAP_RECEIPT = 9735
    const val AUDIO_POST = 1222
    const val VOICE_COMMENT = 31338
    const val BOOKMARK_LIST = 10003
    const val BOOKMARK_SET = 30003
    const val PRIMAL_USER_STATS = 30382
    const val BLOSSOM_SERVER_LIST = 10063
    const val BLOSSOM_AUTH = 24242
}

object PrimalConfig {
    const val STATS_PUBKEY = "532d830dffe09c13e75e8b145c825718fc678a4f2a38eed97e1a07869de8e20f"
}

data class PrimalUserStats(
    val followersCount: Int,
    val followingCount: Int,
    val noteCount: Int
)

object MiniPicksConfig {
    // 64-char hex pubkey of the curator whose own audio posts make up MiniPicks.
    // Mirrors iOS MiniPicksConfig.
    // npub1mf3ht0g8z0utdu0wkk5wm9cxa8mj0hca20tvssfvs5sse6pvccps62vkep
    const val OWNER_PUBKEY = "da6375bd0713f8b6f1eeb5a8ed9706e9f727df1d53d6c8412c85210ce82cc603"

    // Relays that hold the curator's clips. Always connected, even when the user picks their
    // own relays, so the default feed can't silently go empty. NoorNode used to host them
    // but was emptied in 2026. They're kept on several relays so one relay going down (or
    // missing newer clips, as relay.nostr.net did) can't empty the feed.
    val RELAYS = listOf("wss://relay.nostr.net", "wss://relay.ditto.pub", "wss://relay.primal.net", "wss://nos.lol")
}

object CustomFeedConfig {
    // Pubkeys (64-char hex) whose audio posts make up the "Custom" feed tab.
    // Currently a single curated channel; extend to add more. Mirrors iOS CustomFeedConfig.
    // npub1f4uyypghstsd8l4sxng4ptwzk6awfm3mf9ux0yallfrgkm6mj6es50r407
    val AUTHOR_PUBKEYS = listOf(
        "4d7842051782e0d3feb034d150adc2b6bae4ee3b49786793bffa468b6f5b96b3"
    )
}

// MARK: - Shareable Clip Links

/**
 * Builds https://minipod.net/clip/<nevent> URLs — the shareable web player
 * page for a clip. The web player resolves the nevent's relay hints, so links
 * stay playable even for events outside the default relay set. Mirrors iOS ClipLink.
 */
object ClipLink {
    const val BASE = "https://minipod.net/clip/"

    fun url(
        eventIdHex: String,
        relayHints: List<String>,
        authorHex: String? = null,
        kind: Int? = null
    ): String {
        val identifier = runCatching {
            // The relays that hold the most audio first, so the web player finds the clip even
            // when it isn't on this listener's own relays.
            Nip19.encodeNevent(eventIdHex, (MiniPicksConfig.RELAYS + relayHints).distinct().take(4), authorHex, kind)
        }.recoverCatching {
            Nip19.encodeNote(eventIdHex)
        }.getOrDefault(eventIdHex)
        return BASE + identifier
    }

    /** The short link, or the long one when the website can't be asked. */
    suspend fun short(post: net.minipod.android.domain.models.AudioPost, relayHints: List<String>): String {
        val kind = post.nostrEvent?.kind ?: 1222
        return net.minipod.android.core.ShortLinks.clip(post.id, post.pubkey, kind, (MiniPicksConfig.RELAYS + relayHints).distinct().take(4),
            url(post.id, relayHints, post.pubkey, kind))
    }
}

// MARK: - Default Relays

object DefaultRelays {
    // Six relays run by six different operators, so no single relay holds everything a user
    // publishes or reads. relay.nostr.net holds the MiniPicks archive. Mirrors iOS.
    val urls = listOf(
        "wss://relay.nostr.net",
        "wss://relay.primal.net",
        "wss://relay.damus.io",
        "wss://nos.lol",
        "wss://relay.ditto.pub",
        "wss://nostr.mom"
    )

    /** Relays that no longer accept connections; removed from saved relay lists. */
    val dead = setOf("wss://relay.nostr.band", "wss://relay.snort.social", "wss://relay.twominutes.app")
}

// MARK: - Names

object NostrName {
    /** A short npub for people whose name hasn't loaded, instead of a string of hex. */
    fun shortNpub(pubkeyHex: String): String {
        val npub = runCatching { Nip19.encodeNpub(pubkeyHex) }.getOrNull() ?: return pubkeyHex.take(8)
        return npub.take(10) + "…" + npub.takeLast(4)
    }
}
