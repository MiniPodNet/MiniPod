package net.minipod.android

import net.minipod.android.core.nostr.nips.Nip44
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks NIP-44 v2 per-message key derivation to the official spec test vectors
 * (paulmillr/nip44 `get_message_keys`). A regression here silently breaks the
 * NIP-46 bunker channel — modern signers speak NIP-44 — so guard it directly.
 *
 * Reflects into the private `deriveMessageKeys`, which only uses javax.crypto
 * (no android.util.Base64), so it runs as a plain JVM unit test.
 */
class Nip44KeyDerivationTest {

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private data class Keys(val chacha: ByteArray, val nonce: ByteArray, val hmac: ByteArray)

    private fun deriveMessageKeys(conversationKey: ByteArray, nonce: ByteArray): Keys {
        val m = Nip44::class.java.getDeclaredMethod(
            "deriveMessageKeys", ByteArray::class.java, ByteArray::class.java
        ).apply { isAccessible = true }
        val mk = m.invoke(Nip44, conversationKey, nonce)
        fun field(name: String): ByteArray {
            val f = mk.javaClass.getDeclaredField(name).apply { isAccessible = true }
            return f.get(mk) as ByteArray
        }
        return Keys(field("chachaKey"), field("chachaNonce"), field("hmacKey"))
    }

    @Test
    fun matchesOfficialGetMessageKeysVectors() {
        val conversationKey = hex("a1a3d60f3470a8612633924e91febf96dc5366ce130f658b1f0fc652c20b3b54")

        // nonce  ->  chacha_key, chacha_nonce, hmac_key
        val vectors = listOf(
            Triple(
                "e1e6f880560d6d149ed83dcc7e5861ee62a5ee051f7fde9975fe5d25d2a02d72",
                "f145f3bed47cb70dbeaac07f3a3fe683e822b3715edb7c4fe310829014ce7d76",
                "c4ad129bb01180c0933a160c" to "027c1db445f05e2eee864a0975b0ddef5b7110583c8c192de3732571ca5838c4"
            ),
            Triple(
                "e1d6d28c46de60168b43d79dacc519698512ec35e8ccb12640fc8e9f26121101",
                "e35b88f8d4a8f1606c5082f7a64b100e5d85fcdb2e62aeafbec03fb9e860ad92",
                "22925e920cee4a50a478be90" to "46a7c55d4283cb0df1d5e29540be67abfe709e3b2e14b7bf9976e6df994ded30"
            )
        )

        for ((nonce, chachaKey, rest) in vectors) {
            val (chachaNonce, hmacKey) = rest
            val keys = deriveMessageKeys(conversationKey, hex(nonce))
            assertEquals(chachaKey, keys.chacha.hex())
            assertEquals(chachaNonce, keys.nonce.hex())
            assertEquals(hmacKey, keys.hmac.hex())
        }
    }
}
