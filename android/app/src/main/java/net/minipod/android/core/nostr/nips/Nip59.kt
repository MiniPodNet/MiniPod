package net.minipod.android.core.nostr.nips

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.LocalEventSigner
import net.minipod.android.core.nostr.NostrCipher
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.PrivateSigner
import net.minipod.android.core.nostr.Secp256k1Keys
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.isValid
import java.security.MessageDigest
import kotlin.random.Random

// NIP-59: Gift Wrap. A private note travels in three layers:
//   rumor (kind 14/15, never signed) → seal (kind 13, signed by the sender, NIP-44 to the receiver)
//   → gift wrap (kind 1059, signed by a throwaway key, NIP-44 to the receiver, one `p` tag).
// Relays see only the throwaway key, the receiver and a blurred time. Mirrors iOS NIP59.swift.

/**
 * An event that is never signed, so it can't be proven if it leaks. Its id is still the NIP-01
 * hash, which replies and reactions point to. The id is always recomputed, never trusted.
 */
data class Rumor(
    val pubkey: String,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val created_at: Long = System.currentTimeMillis() / 1000L
) {
    val id: String = hash(pubkey, created_at, kind, tags, content)
    /** Set when the sender's time is in the future, so the note can't pin itself to the top of the chats. */
    var arrivedAt: Long? = null
    /** The time to show and sort by. */
    val sentAt: Long get() = arrivedAt ?: created_at

    fun values(name: String): List<String> = tags.filter { it.size > 1 && it[0] == name }.map { it[1] }
    fun value(name: String): String? = values(name).firstOrNull()

    fun toJson(): String {
        val obj = JsonObject()
        obj.addProperty("id", id)
        obj.addProperty("pubkey", pubkey)
        obj.addProperty("created_at", created_at)
        obj.addProperty("kind", kind)
        obj.add("tags", plainGson.toJsonTree(tags))
        obj.addProperty("content", content)
        return plainGson.toJson(obj)
    }

    companion object {
        private val plainGson: Gson = GsonBuilder().disableHtmlEscaping().create()

        fun hash(pubkey: String, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): String {
            val serialized = UnsignedEvent(pubkey, createdAt, kind, tags, content).serialized()
            return MessageDigest.getInstance("SHA-256").digest(serialized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        fun fromJson(text: String): Rumor? = runCatching {
            val o = JsonParser.parseString(text).asJsonObject
            val tags = o.getAsJsonArray("tags")?.map { t -> t.asJsonArray.map { it.asString } } ?: emptyList()
            Rumor(
                pubkey = o.get("pubkey").asString,
                kind = o.get("kind").asInt,
                tags = tags,
                content = o.get("content")?.takeIf { !it.isJsonNull }?.asString ?: "",
                created_at = o.get("created_at").asLong
            )
        }.getOrNull()
    }
}

object Nip59 {
    const val SEAL_KIND = 13
    const val GIFT_WRAP_KIND = 1059

    class Nip59Error(message: String) : Exception(message)

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    /** Seals and wraps carry a random time up to two days back, so relays can't line copies up by time. */
    fun blurredTimestamp(now: Long = System.currentTimeMillis() / 1000L): Long = now - Random.nextLong(0, 2L * 24 * 60 * 60 + 1)

    /** Kind 13: the rumor encrypted by the sender to one receiver and signed by the sender. */
    suspend fun seal(rumor: Rumor, recipient: String, signer: PrivateSigner): NostrEvent {
        val content = signer.nip44Encrypt(rumor.toJson(), recipient)
        return signer.sign(UnsignedEvent(signer.publicKeyHex, blurredTimestamp(), SEAL_KIND, emptyList(), content))
    }

    /** Kind 1059: the seal encrypted with a fresh throwaway key that is used once and forgotten. */
    suspend fun wrap(seal: NostrEvent, recipient: String): NostrEvent {
        val priv = Secp256k1Keys.randomPrivkey()
        val pub = Nip19.bytesToHex(Secp256k1Keys.xonlyPubkey(priv))
        val content = Nip44.encrypt(gson.toJson(seal), priv, recipient)
        val unsigned = UnsignedEvent(pub, blurredTimestamp(), GIFT_WRAP_KIND, listOf(listOf("p", recipient)), content)
        return LocalEventSigner(priv, pub).sign(unsigned)
    }

    suspend fun giftWrap(rumor: Rumor, recipient: String, signer: PrivateSigner): NostrEvent =
        wrap(seal(rumor, recipient, signer), recipient)

    /**
     * Opens a gift wrap addressed to the user. Checks both signatures and that the rumor's author
     * is the one who signed the seal, so nobody can send a note in someone else's name.
     */
    suspend fun unwrap(wrap: NostrEvent, cipher: NostrCipher): Rumor {
        if (wrap.kind != GIFT_WRAP_KIND || !wrap.isValid()) throw Nip59Error("Not a valid gift wrap")
        val sealJson = cipher.nip44Decrypt(wrap.content, wrap.pubkey)
        val seal = runCatching { gson.fromJson(sealJson, NostrEvent::class.java) }.getOrNull()
        if (seal == null || seal.kind != SEAL_KIND || !seal.isValid()) throw Nip59Error("The sealed note inside is broken or unsigned")
        val rumorJson = cipher.nip44Decrypt(seal.content, seal.pubkey)
        val rumor = Rumor.fromJson(rumorJson) ?: throw Nip59Error("The note inside could not be read")
        if (rumor.pubkey != seal.pubkey) throw Nip59Error("The note claims a different sender than the one who sealed it")
        // A clock a little ahead is fine. Otherwise the wrap's time is used, which relays and the app check.
        val now = System.currentTimeMillis() / 1000L
        if (rumor.created_at > now + 900) rumor.arrivedAt = minOf(wrap.created_at, now)
        return rumor
    }

    /** A throwaway key for logging in to relays without saying who we are. */
    fun throwawaySigner(): EventSigner {
        val priv = Secp256k1Keys.randomPrivkey()
        return LocalEventSigner(priv, Nip19.bytesToHex(Secp256k1Keys.xonlyPubkey(priv)))
    }
}
