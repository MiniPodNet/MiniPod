package net.minipod.android

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.minipod.android.core.InviteLink
import net.minipod.android.core.ShortLink
import net.minipod.android.core.ShortLink.Kind
import net.minipod.android.core.ShortLinks
import net.minipod.android.core.nostr.LocalEventSigner
import net.minipod.android.core.nostr.Secp256k1Keys
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.nips.Nip19
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.random.Random

class ShortLinkTest {
    private val key = "x9pmag8YEkkmVH2sAmAoYQ"

    @Test
    fun readsEveryKind() {
        assertEquals(ShortLink(Kind.Clip, "XbcXMhTjrWz"), ShortLink.parse("https://minipod.net/c/XbcXMhTjrWz"))
        assertEquals(ShortLink(Kind.Person, "XbcXMhTjrWz"), ShortLink.parse("https://www.minipod.net/p/XbcXMhTjrWz/?utm_source=x"))
        assertEquals(ShortLink(Kind.Note, "w3bmILChtia", key), ShortLink.parse("https://minipod.net/n/w3bmILChtia#$key"))
        assertEquals(ShortLink(Kind.Group, "w3bmILChtia", key), ShortLink.parse("minipod://g/w3bmILChtia/$key"))
        // Someone's page, shared by anyone: not an invite from them.
        val page = ShortLink(Kind.Person, "XbcXMhTjrWz", profile = true)
        for (text in listOf("https://minipod.net/p/XbcXMhTjrWz?profile", "https://minipod.net/p/XbcXMhTjrWz?utm_source=x&profile=", "minipod://p/XbcXMhTjrWz?profile")) assertEquals(page, ShortLink.parse(text))
        assertEquals(page, ShortLink.parse(page.url))
        assertEquals(ShortLink(Kind.Person, "XbcXMhTjrWz"), ShortLink.parse("https://minipod.net/p/XbcXMhTjrWz?x=profile"))
        // The key was lost on the way: still the link, so the person is told it's incomplete.
        assertEquals(ShortLink(Kind.Note, "w3bmILChtia"), ShortLink.parse("https://minipod.net/n/w3bmILChtia"))
        assertEquals(ShortLink(Kind.Note, "w3bmILChtia"), ShortLink.parse("https://minipod.net/n/w3bmILChtia#short"))
    }

    @Test
    fun refusesOtherAddresses() {
        for (text in listOf(
            "", "http://minipod.net/n/w3bmILChtia#$key", "https://minipod.net.evil.example/n/w3bmILChtia#$key", "https://evil.example/minipod.net/n/w3bmILChtia",
            "https://minipod.net@evil.example/n/w3bmILChtia#$key", "https://minipod.net/x/w3bmILChtia", "https://minipod.net/n/w3bmILChti", "https://minipod.net/n/../w3bmILChtia",
            "javascript:https://minipod.net/n/w3bmILChtia", "https://minipod.net:444/n/w3bmILChtia"
        )) assertNull(text, ShortLink.parse(text))
    }

    @Test
    fun theKeyIsNeverPrinted() = assertEquals("ShortLink(n/w3bmILChtia)", ShortLink(Kind.Note, "w3bmILChtia", key).toString())

    @Test
    fun contentsSurviveTheTrip() {
        val from = "ab".repeat(32)
        val note = InviteLink(from, "0011223344556677", note = InviteLink.Note("ab".repeat(32), "cd".repeat(32), "ef".repeat(12), 24, "https://nostr.download"))
        assertEquals(note, InviteLink.read(from, note.bytes()))
        val group = InviteLink(from, "8899aabbccddeeff", InviteLink.Group("12345678-1234-1234-1234-123456789abc", "Family"))
        assertEquals(group, InviteLink.read(from, group.bytes()))
        // A name can't turn text around or hide characters.
        val sly = group.copy(group = InviteLink.Group(group.group!!.id, "Fam\u202Eily\u200B\n"))
        assertEquals("Family", InviteLink.read(from, sly.bytes())!!.group!!.name)
        // Only the usual servers are asked, whatever the link says.
        val away = InviteLink.file(note.note!!.copy(origin = "https://evil.example"))
        assert((listOf(away.url) + away.fallbackUrls).none { "evil" in it })
    }

    @Test
    fun brokenContentsNeverCrash() {
        val random = Random(7)
        repeat(3000) { InviteLink.read("ab".repeat(32), byteArrayOf(1) + random.nextBytes(random.nextInt(0, 160))) }
        for (text in listOf("{}", """{"kind":"n"}""", """{"kind":null,"body":null,"off":null,"auth":null}""", """{"kind":"n","body":[1],"off":{},"auth":{"kind":"x"}}""", """{"kind":"n","body":"AAAA","off":"00","auth":{}}""")) {
            assertThrows(text, ShortLinks.Trouble.Broken::class.java) { ShortLinks.unlock(JsonParser.parseString(text).asJsonObject, Kind.Note, key) }
        }
    }

    /** A note link made by the web app (with a throwaway key): every app has to open this one. */
    private val real = """{"kind":"n","body":"bV1tLKhpcT2k-XVdGT_VAJtWvabfkhF0z_y-V12vpt2SKS6UEifjqUkC3vSzb_8vmbPhdlSOwSXQyiohJafSceYHFEjn34GVa9E-zr34KeLKwndeXmOBNXREW57EWqryuAoHykK6ZeZjn5B2c-CJ77A2u9h-yI4BJBt3EsCY9nBwHOxN7Ik1UQxWWQ","off":"b5c3d256ca8321b50620aa1d2f4c5504bc938f231950ebb25b4a23c0ee967c0d","auth":{"id":"1d6bbda858e6590abe61374c6b670d521fb455c2dfbbf860eb60d4d16dd56f98","pubkey":"eab6932cfa44b966603059a36ffeb410361e406eeef9d0df0a6d7bc72cd1340d","created_at":1797979633,"kind":27235,"tags":[["u","https://minipod.net/api/links"],["method","POST"],["payload","c11967b992146247fee156010e954ab9429fbeaf131b2a83254323ce5335afe2"]],"content":"","sig":"9278f23ccf49663a6e66eacc37a00f245ec4c68d526a25969c7a074f21189214d2b0b1b9e162b1c166e2c6932d4dcc55031b3ce179d03f2eb2f7efc807f0284c"},"expires":1798584433}"""
    private fun answer(change: (JsonObject) -> Unit = {}) = JsonParser.parseString(real).asJsonObject.also(change)
    private fun refused(why: String, kind: Kind = Kind.Note, with: String = key, change: (JsonObject) -> Unit = {}) {
        assertThrows(why, ShortLinks.Trouble.Broken::class.java) { ShortLinks.unlock(answer(change), kind, with) }
    }

    @Test
    fun opensALinkTheWebMade() {
        val invite = ShortLinks.unlock(answer(), Kind.Note, key)
        assertEquals("0011223344556677", invite.id)
        assertEquals(24, invite.note?.duration)
        assertEquals(answer().getAsJsonObject("auth")["pubkey"].asString, invite.from)
    }

    /** A dishonest website, or anyone in between, changes the answer. */
    @Test
    fun refusesEveryForgery() {
        refused("another key", with = "AAAAAAAAAAAAAAAAAAAAAA")
        refused("a note opened as a group", Kind.Group)
        refused("changed kind") { it.addProperty("kind", "g") }
        refused("changed contents") { it.addProperty("body", (if (it["body"].asString[0] == 'A') "B" else "A") + it["body"].asString.drop(1)) }
        refused("changed way to end it") { it.addProperty("off", "0".repeat(64)) }
        refused("changed name") { it.getAsJsonObject("auth").addProperty("pubkey", "ab".repeat(32)) }
        refused("not signed") { it.remove("auth") }
        refused("a second address") { it.getAsJsonObject("auth").getAsJsonArray("tags").add(JsonParser.parseString("""["u","https://minipod.net/api/links"]""")) }
        // Properly signed, by someone else: the contents are locked to the real sender.
        val thief = ByteArray(32) { 7 }
        val signer = LocalEventSigner(thief, Nip19.bytesToHex(Secp256k1Keys.xonlyPubkey(thief)))
        fun signed(d: JsonObject, site: String) {
            val old = d.getAsJsonObject("auth")
            val payload = old.getAsJsonArray("tags").first { it.asJsonArray[0].asString == "payload" }.asJsonArray[1].asString
            val auth = runBlocking { signer.sign(UnsignedEvent(signer.publicKeyHex, 1_760_000_000, 27235, listOf(listOf("u", site), listOf("method", "POST"), listOf("payload", payload)), "")) }
            d.add("auth", Gson().toJsonTree(auth))
        }
        refused("signed by someone else") { signed(it, "https://minipod.net/api/links") }
        refused("signed for another site") { signed(it, "https://evil.example/api/links") }
    }
}
