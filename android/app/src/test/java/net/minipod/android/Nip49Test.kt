package net.minipod.android

import net.minipod.android.core.nostr.nips.Nip19
import net.minipod.android.core.nostr.nips.Nip49
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Nip49Test {
    /** The decryption example in the NIP-49 spec, so backups open in other apps and on iPhone. */
    @Test
    fun opensTheSpecExample() {
        val backup = "ncryptsec1qgg9947rlpvqu76pj5ecreduf9jxhselq2nae2kghhvd5g7dgjtcxfqtd67p9m0w57lspw8gsq6yphnm8623nsl8xn9j4jdzz84zm3frztj3z7s35vpzmqf6ksu8r89qk5z2zxfmu5gv8th8wclt0h4p"
        val key = Nip49.decrypt(backup, "nostr")
        assertEquals("3501454135014541350145413501453fefb02227e449e57cf4d3a3ce05378683", Nip19.bytesToHex(key))
    }

    @Test
    fun roundTripsAndRejectsAWrongPassword() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val backup = Nip49.encrypt(key, "a long enough password")
        assertTrue(backup.startsWith("ncryptsec1"))
        assertEquals(Nip19.bytesToHex(key), Nip19.bytesToHex(Nip49.decrypt(backup, "a long enough password")))
        assertThrows(Nip49.Failure::class.java) { Nip49.decrypt(backup, "another password") }
        assertThrows(Nip49.Failure::class.java) { Nip49.decrypt("ncryptsec1qqq", "x") }
    }
}
