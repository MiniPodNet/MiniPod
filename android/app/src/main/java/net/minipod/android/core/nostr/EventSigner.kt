package net.minipod.android.core.nostr

import fr.acinq.secp256k1.Secp256k1
import net.minipod.android.core.nostr.nips.Nip19
import java.security.MessageDigest

interface EventSigner {
    val publicKeyHex: String
    suspend fun sign(event: UnsignedEvent): NostrEvent
}

/**
 * Encryption with the user's key. Private notes (NIP-17) need the key to encrypt and decrypt, not
 * only to sign. With a key on the phone this runs here; with a signer app the signer does it, so
 * MiniPod never sees the secret key. Mirrors iOS NostrCipher.swift.
 */
interface NostrCipher {
    /** NIP-44 v2, from the user to [pubkeyHex]. */
    suspend fun nip44Encrypt(plaintext: String, pubkeyHex: String): String
    /** NIP-44 v2, from [pubkeyHex] to the user. */
    suspend fun nip44Decrypt(payload: String, pubkeyHex: String): String
    /** Old NIP-04 direct messages: read only, MiniPod never sends NIP-04 any more. */
    suspend fun nip04Decrypt(payload: String, pubkeyHex: String): String
}

/** A key that can both sign and encrypt: what sending a private note needs. */
interface PrivateSigner : EventSigner, NostrCipher

class LocalEventSigner(
    private val privateKeyBytes: ByteArray,
    override val publicKeyHex: String
) : PrivateSigner {

    override suspend fun nip44Encrypt(plaintext: String, pubkeyHex: String): String =
        net.minipod.android.core.nostr.nips.Nip44.encrypt(plaintext, privateKeyBytes, pubkeyHex)

    override suspend fun nip44Decrypt(payload: String, pubkeyHex: String): String =
        net.minipod.android.core.nostr.nips.Nip44.decrypt(payload, privateKeyBytes, pubkeyHex)

    override suspend fun nip04Decrypt(payload: String, pubkeyHex: String): String =
        net.minipod.android.core.nostr.nips.Nip04.decrypt(payload, privateKeyBytes, pubkeyHex)

    override suspend fun sign(event: UnsignedEvent): NostrEvent {
        val serialized = event.serialized()
        val id = sha256Hex(serialized)
        val sig = Secp256k1.signSchnorr(
            Nip19.hexToBytes(id),
            privateKeyBytes,
            null
        )
        return NostrEvent(
            id = id,
            pubkey = event.pubkey,
            created_at = event.created_at,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
            sig = Nip19.bytesToHex(sig)
        )
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        return Nip19.bytesToHex(hash)
    }
}
