package net.minipod.android.core.nostr.nips

import android.util.Base64
import org.bouncycastle.asn1.sec.SECNamedCurves
import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * NIP-04: Encrypted direct messages.
 *
 * Encryption: AES-256-CBC with PKCS7 padding.
 * Shared secret: x-coordinate of secp256k1 ECDH(sender_privkey, recipient_pubkey).
 * Wire format: base64(ciphertext) + "?iv=" + base64(iv)
 *
 * Mirrors iOS `NIP04.swift` byte-for-byte so messages encrypted on one platform
 * decrypt cleanly on the other.
 */
object Nip04 {

    class Nip04Error(message: String) : Exception(message)

    private val curveParams by lazy { SECNamedCurves.getByName("secp256k1") }

    /** Encrypt [message] from [senderPrivkey] (32 bytes) to [recipientPubkeyHex] (64-char x-only hex). */
    fun encrypt(message: String, senderPrivkey: ByteArray, recipientPubkeyHex: String): String {
        val sharedSecret = ecdhSharedSecret(senderPrivkey, recipientPubkeyHex)
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val ciphertext = aesCbc(Cipher.ENCRYPT_MODE, message.toByteArray(Charsets.UTF_8), sharedSecret, iv)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        return "$ctB64?iv=$ivB64"
    }

    /** Decrypt [encrypted] using [recipientPrivkey] and the [senderPubkeyHex] (64-char x-only hex). */
    fun decrypt(encrypted: String, recipientPrivkey: ByteArray, senderPubkeyHex: String): String {
        val parts = encrypted.split("?iv=")
        if (parts.size != 2) throw Nip04Error("Invalid NIP-04 ciphertext format (expected base64?iv=base64)")
        val cipherBytes = runCatching { Base64.decode(parts[0], Base64.DEFAULT) }
            .getOrElse { throw Nip04Error("Invalid base64 ciphertext") }
        val ivBytes = runCatching { Base64.decode(parts[1], Base64.DEFAULT) }
            .getOrElse { throw Nip04Error("Invalid base64 IV") }

        val sharedSecret = ecdhSharedSecret(recipientPrivkey, senderPubkeyHex)
        val plain = aesCbc(Cipher.DECRYPT_MODE, cipherBytes, sharedSecret, ivBytes)
        return String(plain, Charsets.UTF_8)
    }

    /**
     * 32-byte x-coordinate of ECDH(privkey, pubkey) on secp256k1.
     *
     * NIP-04 takes the raw x-coordinate of the shared point — NOT the SHA256-hashed
     * version that some ECDH primitives apply by default. That's why we go through
     * BouncyCastle's curve point math directly instead of using a higher-level KeyAgreement.
     */
    fun ecdhSharedSecret(privkey: ByteArray, pubkeyHex: String): ByteArray {
        if (privkey.size != 32) throw Nip04Error("Invalid private key length")
        val pubBytes = Nip19.hexToBytes(pubkeyHex)
        if (pubBytes.size != 32) throw Nip04Error("Invalid x-only public key length")

        // Nostr pubkeys are x-only (32 bytes). Add 0x02 prefix for an even-y compressed
        // pubkey — NIP-04 spec assumes even-y for the shared point's x-coord parity.
        val compressed = ByteArray(33).also {
            it[0] = 0x02
            System.arraycopy(pubBytes, 0, it, 1, 32)
        }
        val pubPoint = curveParams.curve.decodePoint(compressed).normalize()
        val privScalar = BigInteger(1, privkey).mod(curveParams.n)
        val sharedPoint = pubPoint.multiply(privScalar).normalize()

        // affineXCoord.encoded is always 32 bytes for secp256k1.
        return sharedPoint.affineXCoord.encoded
    }

    private fun aesCbc(mode: Int, data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }
}
