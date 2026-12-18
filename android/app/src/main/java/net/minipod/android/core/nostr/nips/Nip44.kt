package net.minipod.android.core.nostr.nips

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * NIP-44 v2: Versioned encryption.
 *
 * Used by NIP-46 (remote signer) and NIP-17 private messages.
 *
 * Differs from NIP-04 in two ways:
 *  1. Key derivation: HKDF-SHA256 instead of raw ECDH x-coordinate
 *  2. Encryption: ChaCha20 + HMAC-SHA256 instead of AES-256-CBC
 *
 * Wire format: base64( 0x02 || nonce[32] || ciphertext || mac[32] )
 *
 * Ported byte-for-byte from iOS `NIP44.swift` so payloads encrypted on one
 * platform decrypt cleanly on the other. Spec:
 * https://github.com/nostr-protocol/nips/blob/master/44.md
 */
object Nip44 {

    class Nip44Error(message: String) : Exception(message)

    // ── Public API ────────────────────────────────────────────────────────

    /** Encrypt [plaintext] from [senderPrivkey] (32 bytes) to [recipientPubkeyHex] (64-char x-only hex). */
    fun encrypt(plaintext: String, senderPrivkey: ByteArray, recipientPubkeyHex: String): String {
        val convKey = conversationKey(senderPrivkey, recipientPubkeyHex)
        return encryptWithConversationKey(plaintext, convKey)
    }

    /** Decrypt a NIP-44 v2 [payload] using [recipientPrivkey] and the [senderPubkeyHex] (64-char x-only hex). */
    fun decrypt(payload: String, recipientPrivkey: ByteArray, senderPubkeyHex: String): String {
        val convKey = conversationKey(recipientPrivkey, senderPubkeyHex)
        return decryptWithConversationKey(payload, convKey)
    }

    // ── Conversation key (HKDF-Extract) ───────────────────────────────────

    /** 32-byte conversation key: HKDF-Extract(IKM=ecdh(priv,pub), salt="nip44-v2"). */
    fun conversationKey(privkey: ByteArray, pubkeyHex: String): ByteArray {
        // Reuse NIP-04's raw ECDH shared x-coordinate.
        val sharedX = Nip04.ecdhSharedSecret(privkey, pubkeyHex)
        // HKDF-Extract = HMAC-SHA256(key = "nip44-v2", data = sharedX)
        return hmacSha256("nip44-v2".toByteArray(Charsets.UTF_8), sharedX)
    }

    // ── Encrypt / decrypt with known conversation key ─────────────────────

    fun encryptWithConversationKey(plaintext: String, conversationKey: ByteArray): String {
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val keys = deriveMessageKeys(conversationKey, nonce)
        val padded = pad(plaintext.toByteArray(Charsets.UTF_8))
        val ciphertext = chacha20(keys.chachaKey, keys.chachaNonce, 0, padded)

        val mac = hmacSha256(keys.hmacKey, nonce + ciphertext)
        val payload = byteArrayOf(0x02) + nonce + ciphertext + mac
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    fun decryptWithConversationKey(payload: String, conversationKey: ByteArray): String {
        val bytes = runCatching { Base64.decode(payload, Base64.DEFAULT) }
            .getOrElse { throw Nip44Error("Invalid NIP-44 payload") }

        // Minimum: version(1) + nonce(32) + padded_min(34) + mac(32) = 99
        if (bytes.size < 99) throw Nip44Error("Invalid NIP-44 payload")
        if (bytes[0].toInt() != 0x02) throw Nip44Error("Unsupported NIP-44 version (only v2 supported)")

        val nonce = bytes.copyOfRange(1, 33)
        val mac = bytes.copyOfRange(bytes.size - 32, bytes.size)
        val ciphertext = bytes.copyOfRange(33, bytes.size - 32)

        val keys = deriveMessageKeys(conversationKey, nonce)

        // Authenticate-then-decrypt.
        val expectedMac = hmacSha256(keys.hmacKey, nonce + ciphertext)
        if (!expectedMac.constantTimeEquals(mac)) throw Nip44Error("NIP-44 MAC verification failed")

        val plainPadded = chacha20(keys.chachaKey, keys.chachaNonce, 0, ciphertext)
        return unpad(plainPadded) ?: throw Nip44Error("NIP-44 decryption or unpadding failed")
    }

    // ── Per-message key derivation ────────────────────────────────────────

    private class MessageKeys(
        val chachaKey: ByteArray,   // 32 bytes
        val chachaNonce: ByteArray, // 12 bytes
        val hmacKey: ByteArray      // 32 bytes
    )

    /** HKDF-Expand(PRK=conversationKey, info=nonce, length=76). */
    private fun deriveMessageKeys(conversationKey: ByteArray, nonce: ByteArray): MessageKeys {
        // NIP-44 v2 derives per-message keys with a single HKDF-Expand step — the
        // conversation key IS the PRK and the 32-byte nonce is the `info`. (No extra
        // extract, and `info` must not be empty, or the keys won't match other clients.)
        //   T(i) = HMAC-SHA256(conversationKey, T(i-1) || nonce || byte(i))
        val okm = ByteArray(76)
        var prev = ByteArray(0)
        var generated = 0
        var counter = 1
        while (generated < 76) {
            val t = hmacSha256(conversationKey, prev + nonce + byteArrayOf(counter.toByte()))
            val n = minOf(t.size, 76 - generated)
            System.arraycopy(t, 0, okm, generated, n)
            generated += n
            prev = t
            counter++
        }
        return MessageKeys(
            chachaKey = okm.copyOfRange(0, 32),
            chachaNonce = okm.copyOfRange(32, 44),
            hmacKey = okm.copyOfRange(44, 76)
        )
    }

    // ── Padding ───────────────────────────────────────────────────────────

    private fun calcPaddedLen(unpadded: Int): Int {
        if (unpadded <= 0) return 32
        if (unpadded <= 32) return 32
        val bits = 32 - Integer.numberOfLeadingZeros(unpadded - 1)
        val nextPower = 1 shl bits
        val chunk = if (nextPower <= 256) 32 else nextPower / 8
        return chunk * ((unpadded + chunk - 1) / chunk)
    }

    private fun pad(plaintext: ByteArray): ByteArray {
        // NIP-44 stores the length in two bytes; anything larger would be silently corrupted.
        require(plaintext.size in 1..65_535) { "Message is too large to encrypt" }
        val paddedLen = calcPaddedLen(maxOf(plaintext.size, 1))
        val result = ByteArray(2 + paddedLen)
        result[0] = (plaintext.size ushr 8).toByte()
        result[1] = (plaintext.size and 0xFF).toByte()
        System.arraycopy(plaintext, 0, result, 2, plaintext.size)
        return result
    }

    private fun unpad(padded: ByteArray): String? {
        if (padded.size < 2) return null
        val len = ((padded[0].toInt() and 0xFF) shl 8) or (padded[1].toInt() and 0xFF)
        if (2 + len > padded.size) return null
        if (len == 0) return ""
        return String(padded, 2, len, Charsets.UTF_8)
    }

    // ── ChaCha20 (RFC 7539) ───────────────────────────────────────────────

    fun chacha20(key: ByteArray, nonce: ByteArray, counter: Int, input: ByteArray): ByteArray {
        val output = ByteArray(input.size)
        var blockCounter = counter
        var offset = 0
        while (offset < input.size) {
            val block = chacha20Block(key, blockCounter, nonce)
            val n = minOf(64, input.size - offset)
            for (i in 0 until n) output[offset + i] = (input[offset + i].toInt() xor block[i].toInt()).toByte()
            offset += 64
            blockCounter += 1
        }
        return output
    }

    private fun chacha20Block(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = le32(key, i * 4)
        s[12] = counter
        s[13] = le32(nonce, 0); s[14] = le32(nonce, 4); s[15] = le32(nonce, 8)

        val w = s.copyOf()
        repeat(10) {
            qr(w, 0, 4, 8, 12); qr(w, 1, 5, 9, 13); qr(w, 2, 6, 10, 14); qr(w, 3, 7, 11, 15)
            qr(w, 0, 5, 10, 15); qr(w, 1, 6, 11, 12); qr(w, 2, 7, 8, 13); qr(w, 3, 4, 9, 14)
        }
        for (i in 0 until 16) w[i] += s[i]

        val out = ByteArray(64)
        for (i in 0 until 16) {
            out[i * 4] = (w[i] and 0xFF).toByte()
            out[i * 4 + 1] = ((w[i] ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((w[i] ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((w[i] ushr 24) and 0xFF).toByte()
        }
        return out
    }

    private fun qr(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = s[d] xor s[a]; s[d] = rotl(s[d], 16)
        s[c] += s[d]; s[b] = s[b] xor s[c]; s[b] = rotl(s[b], 12)
        s[a] += s[b]; s[d] = s[d] xor s[a]; s[d] = rotl(s[d], 8)
        s[c] += s[d]; s[b] = s[b] xor s[c]; s[b] = rotl(s[b], 7)
    }

    private fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun ByteArray.constantTimeEquals(other: ByteArray): Boolean {
        if (size != other.size) return false
        var result = 0
        for (i in indices) result = result or (this[i].toInt() xor other[i].toInt())
        return result == 0
    }
}
