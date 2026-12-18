package net.minipod.android.core.nostr.nips

import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom
import java.text.Normalizer

/**
 * NIP-49: the private key encrypted with a password only its owner knows (ncryptsec), so it can
 * be kept in Files, a password manager or an email. Other Nostr apps open it too. scrypt (r 8,
 * p 1) makes the key from the password; XChaCha20-Poly1305 encrypts. Mirrors iOS NIP49.swift.
 */
object Nip49 {
    class Failure(message: String) : Exception(message)

    /** 2^16 rounds: 64 MB of memory per guess, NIP-49's baseline. */
    private const val LOG_N = 16
    /** 2^18 needs 256 MB, about the most an Android app may use. */
    private const val MAX_LOG_N = 18

    /** Slow on purpose; call it off the main thread. */
    fun encrypt(privateKey: ByteArray, password: String): String {
        require(privateKey.size == 32)
        val random = SecureRandom()
        return encrypt(privateKey, password, ByteArray(16).also(random::nextBytes), ByteArray(24).also(random::nextBytes), LOG_N)
    }

    internal fun encrypt(privateKey: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, logN: Int): String {
        val security: Byte = 0x02 // how the key was handled before isn't tracked
        val key = scrypt(password, salt, logN)
        try {
            val sealed = aead(true, key, nonce, byteArrayOf(security), privateKey)
            return Nip19.encode("ncryptsec", byteArrayOf(0x02, logN.toByte()) + salt + nonce + byteArrayOf(security) + sealed)
        } finally { key.fill(0) }
    }

    /** Slow on purpose; call it off the main thread. */
    fun decrypt(text: String, password: String): ByteArray {
        val bytes = runCatching {
            val (hrp, data) = Nip19.decode(text.trim().lowercase())
            data.takeIf { hrp == "ncryptsec" && it.size == 91 && it[0].toInt() == 0x02 }
        }.getOrNull() ?: throw Failure("That isn't a complete encrypted backup. It should start with ncryptsec1.")
        val logN = bytes[1].toInt()
        if (logN < 1) throw Failure("That isn't a complete encrypted backup. It should start with ncryptsec1.")
        if (logN > MAX_LOG_N) throw Failure("This backup needs more memory than a phone has. Open it on a computer.")
        val key = scrypt(password, bytes.copyOfRange(2, 18), logN)
        try {
            return runCatching { aead(false, key, bytes.copyOfRange(18, 42), byteArrayOf(bytes[42]), bytes.copyOfRange(43, 91)) }
                .getOrElse { throw Failure("Wrong password for this backup.") }
        } finally { key.fill(0) }
    }

    private fun scrypt(password: String, salt: ByteArray, logN: Int): ByteArray {
        // NFKC, so the same password typed on another device gives the same bytes.
        val pass = Normalizer.normalize(password, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8)
        return try {
            SCrypt.generate(pass, salt, 1 shl logN, 8, 1, 32)
        } catch (_: OutOfMemoryError) {
            throw Failure("There isn't enough free memory for this backup. Close other apps and try again.")
        } finally { pass.fill(0) }
    }

    private fun aead(encrypt: Boolean, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(subkey(key, nonce)), 128, ByteArray(4) + nonce.copyOfRange(16, 24), aad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        val n = cipher.processBytes(input, 0, input.size, out, 0)
        cipher.doFinal(out, n)
        return out
    }

    /** HChaCha20 turns the long nonce into a one-time key for ordinary ChaCha20. */
    private fun subkey(key: ByteArray, nonce: ByteArray): ByteArray {
        fun word(b: ByteArray, i: Int) =
            (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)
        val s = IntArray(16)
        intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574).copyInto(s)
        for (i in 0 until 8) s[4 + i] = word(key, i * 4)
        for (i in 0 until 4) s[12 + i] = word(nonce, i * 4)
        fun quarter(a: Int, b: Int, c: Int, d: Int) {
            s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(16)
            s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(12)
            s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(8)
            s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(7)
        }
        repeat(10) {
            quarter(0, 4, 8, 12); quarter(1, 5, 9, 13); quarter(2, 6, 10, 14); quarter(3, 7, 11, 15)
            quarter(0, 5, 10, 15); quarter(1, 6, 11, 12); quarter(2, 7, 8, 13); quarter(3, 4, 9, 14)
        }
        val out = ByteArray(32)
        (s.copyOfRange(0, 4) + s.copyOfRange(12, 16)).forEachIndexed { i, w ->
            for (k in 0 until 4) out[i * 4 + k] = (w ushr (8 * k)).toByte()
        }
        return out
    }
}
