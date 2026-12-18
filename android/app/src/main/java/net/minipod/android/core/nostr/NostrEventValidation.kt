package net.minipod.android.core.nostr

import fr.acinq.secp256k1.Secp256k1
import net.minipod.android.core.nostr.nips.Nip19
import java.security.MessageDigest

/**
 * Bounded LRU of event ids whose Schnorr signature has already verified. Shared across the
 * relay pool's connections so the same event arriving from several relays is only
 * signature-checked once. Safe to share because [isValid] still recomputes the id from the
 * event content on every arrival — a cached id can never smuggle different content through.
 */
class EventVerificationCache(private val maxSize: Int = 4096) {
    private val ids = object : LinkedHashMap<String, Unit>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>): Boolean =
            size > maxSize
    }

    @Synchronized
    fun contains(id: String): Boolean = ids.containsKey(id)

    @Synchronized
    fun add(id: String) {
        ids[id] = Unit
    }
}

/**
 * Relay-supplied events are untrusted. [isValid] recomputes the event id from the canonical
 * NIP-01 serialization and verifies the Schnorr signature over it, mirroring iOS
 * `NostrEventValidation.isValid()`. [RelayConnection] uses it to drop forged/corrupt events
 * before they reach the feed.
 */
fun NostrEvent.isValid(verifiedIds: EventVerificationCache? = null): Boolean {
    // Field shapes: id/pubkey are 32-byte hex (64 chars), sig is 64-byte hex (128 chars).
    if (id.length != 64 || pubkey.length != 64 || sig.length != 128) return false
    // NIP-01 requires lowercase hex. Enforcing it stops one key being written two ways,
    // which would slip past the block list because blocked keys are compared as text.
    if (!isLowercaseHex(id) || !isLowercaseHex(pubkey) || !isLowercaseHex(sig)) return false

    return try {
        // 1. Recompute the id: it must equal SHA256 of the canonical serialization. This runs
        //    even on a cache hit — it binds the content to the id, so the cache only ever
        //    skips the signature check, never the content check.
        val serialized = UnsignedEvent(pubkey, created_at, kind, tags, content).serialized()
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(serialized.toByteArray(Charsets.UTF_8))
        if (Nip19.bytesToHex(hash) != id) return false

        // 2. Verify the Schnorr signature over the id bytes — skipped when this exact id
        //    already verified (the same event relayed by another connection in the pool).
        if (verifiedIds?.contains(id) == true) return true
        val idBytes = Nip19.hexToBytes(id)
        val pubBytes = Nip19.hexToBytes(pubkey)
        val sigBytes = Nip19.hexToBytes(sig)
        if (idBytes.size != 32 || pubBytes.size != 32 || sigBytes.size != 64) return false
        val ok = Secp256k1.verifySchnorr(sigBytes, idBytes, pubBytes)
        if (ok) verifiedIds?.add(id)
        ok
    } catch (e: Exception) {
        false
    }
}

private fun isLowercaseHex(value: String): Boolean = value.all { it in '0'..'9' || it in 'a'..'f' }
