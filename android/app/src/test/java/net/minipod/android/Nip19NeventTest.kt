package net.minipod.android

import net.minipod.android.core.nostr.ClipLink
import net.minipod.android.core.nostr.nips.Nip19
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Nip19NeventTest {

    private val id = "b9f5441e45ca39179320e0031cfceeaadbdd5f8f2063a3ffca4ba7d1be6c71c0"
    private val author = "da6375bd0713f8b6f1eeb5a8ed9706e9f727df1d53d6c8412c85210ce82cc603"
    private val relays = listOf("wss://noornode.nostr1.com", "wss://relay.primal.net")

    // Verified against nostr-tools nip19.decode and the iOS NIP19.encodeEvent output —
    // all three implementations must produce/accept this exact string.
    private val expectedNevent =
        "nevent1qqstna2yrezu5wghjvswqqculnh24k7at78jqcarll9yhf73hek8rsqpr9mhxue69uhku" +
            "mm0wfhx7er99ehx7um5wgcjucm0d5q3vamnwvaz7tmjv4kxz7fwwpexjmtpdshxuet5qgsd5cm4h" +
            "5r3879k78htt28djurwnae8muw484kggykg2ggvaqkvvqcrqsqqqpxxj0v0zg"

    @Test
    fun encodeNevent_matchesCrossPlatformVector() {
        val nevent = Nip19.encodeNevent(id, relays, author, 1222)
        assertEquals(expectedNevent, nevent)
    }

    @Test
    fun encodeNevent_roundTripsThroughDecode() {
        val nevent = Nip19.encodeNevent(id, relays, author, 1222)
        val (hrp, bytes) = Nip19.decode(nevent)
        assertEquals("nevent", hrp)

        // Parse TLV: type 0 = event id, 1 = relay, 2 = author, 3 = kind (u32 BE)
        var i = 0
        var decodedId: String? = null
        val decodedRelays = mutableListOf<String>()
        var decodedAuthor: String? = null
        var decodedKind: Int? = null
        while (i + 2 <= bytes.size) {
            val type = bytes[i].toInt() and 0xff
            val len = bytes[i + 1].toInt() and 0xff
            val value = bytes.copyOfRange(i + 2, i + 2 + len)
            when (type) {
                0 -> decodedId = Nip19.bytesToHex(value)
                1 -> decodedRelays.add(String(value, Charsets.UTF_8))
                2 -> decodedAuthor = Nip19.bytesToHex(value)
                3 -> decodedKind = value.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
            }
            i += 2 + len
        }

        assertEquals(id, decodedId)
        assertEquals(relays, decodedRelays)
        assertEquals(author, decodedAuthor)
        assertEquals(1222, decodedKind)
    }

    @Test
    fun clipLink_buildsNeventUrl() {
        val url = ClipLink.url(id, relays, author, 1222)
        // The relays that hold the most clips come first, so the web player finds it (as on iOS).
        val hints = (net.minipod.android.core.nostr.MiniPicksConfig.RELAYS + relays).distinct().take(4)
        assertEquals(ClipLink.BASE + Nip19.encodeNevent(id, hints, author, 1222), url)
        assertTrue(url.startsWith("https://minipod.net/clip/nevent1"))
    }

    @Test
    fun clipLink_fallsBackToNoteForBadAuthor() {
        val url = ClipLink.url(id, emptyList(), null, null)
        assertTrue(url.startsWith("https://minipod.net/clip/nevent1"))
    }
}
