package net.minipod.android

import kotlinx.coroutines.runBlocking
import net.minipod.android.core.nostr.*
import net.minipod.android.core.nostr.nips.*
import org.junit.Assert.*
import org.junit.Test

class PrivateGiftWrapTest {
    private fun signer(): LocalEventSigner {
        val key = Secp256k1Keys.randomPrivkey()
        return LocalEventSigner(key, Nip19.bytesToHex(Secp256k1Keys.xonlyPubkey(key)))
    }
    @Test fun separateGiftWrapsOpenOnlyForTheirRecipient() = runBlocking {
        val alice = signer(); val bob = signer(); val other = signer()
        val rumor = Rumor(alice.publicKeyHex, 14, listOf(listOf("p", bob.publicKeyHex)), "A private note")
        val toBob = Nip59.giftWrap(rumor, bob.publicKeyHex, alice)
        val toAlice = Nip59.giftWrap(rumor, alice.publicKeyHex, alice)
        assertTrue(toBob.isValid())
        assertNotEquals(alice.publicKeyHex, toBob.pubkey)
        assertNotEquals(toBob.pubkey, toAlice.pubkey)
        assertEquals(rumor, Nip59.unwrap(toBob, bob))
        assertEquals(rumor, Nip59.unwrap(toAlice, alice))
        assertTrue(runCatching { Nip59.unwrap(toBob, other) }.isFailure)
        assertTrue(runCatching { Nip59.unwrap(toBob.copy(content = toAlice.content), bob) }.isFailure)
    }
}
