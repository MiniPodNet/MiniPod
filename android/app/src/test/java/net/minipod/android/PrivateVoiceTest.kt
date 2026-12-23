package net.minipod.android

import net.minipod.android.core.nostr.nips.*
import org.junit.Assert.*
import org.junit.Test

class PrivateVoiceTest {
    @Test fun decryptsIndependentAes256GcmFixtureAndRejectsTampering() {
        // Produced independently with Node's AES-256-GCM. Same ciphertext || tag as CryptoKit.
        val bytes = Nip19.hexToBytes("1770bf6da491a73bfb2efee8d4c91602f7b3a719d036361251378ae13d004fe1213f8ebdc1a560f71dc058cfb9659386cc804ac98af3b997a41e")
        val key =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        val nonce = "000102030405060708090a0b"
        val hash = Nip17.sha256Hex(bytes)
        assertEquals("Private voice note - MiniPod iOS / Android", Nip17.decryptFile(bytes, key, nonce, hash).toString(Charsets.UTF_8))
        val changed = bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) { Nip17.decryptFile(changed, key, nonce, hash) }
        // Even without a published hash, the GCM tag must reject modified audio.
        assertThrows(Exception::class.java) { Nip17.decryptFile(changed, key, nonce) }
    }
    @Test fun privateAudioUsesFreshKeysAndKeepsGroupIdentityAcrossMemberChanges() {
        val plain = "voice bytes".toByteArray()
        val a = Nip17.encryptFile(plain); val b = Nip17.encryptFile(plain)
        assertNotEquals(a.keyHex, b.keyHex)
        assertNotEquals(a.nonceHex, b.nonceHex)
        val me = "a".repeat(64); val peer = "b".repeat(64)
        val first = Nip17.voiceNoteRumor(me, listOf(peer), "https://example.com/voice", a, "audio/mp4", 5, "Family", listOf(listOf(Nip17.GROUP_TAG, "same-group")))
        val next = Nip17.voiceNoteRumor(me, listOf(peer, "c".repeat(64)), "https://example.com/voice", b, "audio/mp4", 5, "Family", listOf(listOf(Nip17.GROUP_TAG, "same-group"), listOf("e", first.id)))
        assertEquals(Nip17.parse(first)?.groupId, Nip17.parse(next)?.groupId)
        assertEquals("same-group", Nip17.parse(first)!!.groupId)
        assertEquals(first.id, Nip17.parse(next)?.replyTo)
        assertArrayEquals(plain, Nip17.decryptFile(a.data, a.keyHex, a.nonceHex, a.sha256))
        assertNull(Nip17.parse(first.copy(content = "http://127.0.0.1/private")))
    }
    @Test fun secondCopyOfANoteIsReadBack() {
        val me = "a".repeat(64); val peer = "b".repeat(64)
        val note = Nip17.voiceNoteRumor(me, listOf(peer), "https://one.example/x", Nip17.encryptFile("v".toByteArray()), "audio/mp4", 2,
            fallbackUrls = listOf("https://two.example/x"))
        assertEquals(listOf("https://two.example/x"), Nip17.parse(note)!!.file!!.fallbackUrls)
    }
    @Test fun friendsClipIsOnlyForOnePersonAndHeartsCountUnderIt() {
        val me = "a".repeat(64); val amina = "b".repeat(64); val tom = "c".repeat(64)
        val file = Nip17.encryptFile("v".toByteArray())
        fun clip(to: List<String>, vararg tags: List<String>) = Nip17.parse(
            Nip17.voiceNoteRumor(me, to, "https://one.example/x", file, "audio/mp4", 2, extraTags = tags.toList()))!!
        val theirs = clip(listOf(amina), listOf(Nip17.CLIP_TAG, "c1"), listOf("title", "Mangoes today"))
        val mine = clip(listOf(me), listOf(Nip17.CLIP_TAG, "c1", "2"), listOf("title", "Mangoes today"))
        assertEquals("c1", theirs.clipId); assertEquals("Mangoes today", theirs.title); assertNull(theirs.friendCount)
        assertEquals(2, mine.friendCount)
        // Kept for only me: addressed to nobody else, and no friends counted.
        val onlyMe = clip(listOf(me), listOf(Nip17.CLIP_TAG, "c2", "0"))
        assertEquals(setOf(me), onlyMe.participants); assertEquals("c2", onlyMe.clipId); assertEquals(0, onlyMe.friendCount)
        // Your own copy keeps the key that can delete its file; one in a friend's copy is ignored.
        val key = listOf(Nip17.FILE_KEY_TAG, "ab".repeat(32))
        assertNull(onlyMe.fileKey)
        assertEquals("ab".repeat(32), clip(listOf(me), listOf(Nip17.CLIP_TAG, "c2", "0"), key).fileKey)
        assertEquals("ab".repeat(32), clip(listOf(me), listOf(Nip17.CLIP_TAG, "c2", "2"), key).fileKey)
        assertNull(clip(listOf(amina), listOf(Nip17.CLIP_TAG, "c2"), key).fileKey)
        assertNull(clip(listOf(me), listOf(Nip17.CLIP_TAG, "c2", "0"), listOf(Nip17.FILE_KEY_TAG, "nope")).fileKey)
        // Deleting it: never a note to show, and it names the clip.
        val deletion = Rumor(me, Nip17.DELETE_KIND, listOf(listOf("p", me), listOf("e", onlyMe.id), listOf(Nip17.CLIP_TAG, "c2")), "")
        assertNull(Nip17.parse(deletion)); assertEquals("c2", Nip17.deletedClip(deletion))
        assertNull(Nip17.deletedClip(Rumor(me, Nip17.FILE_MESSAGE_KIND, listOf(listOf("p", me), listOf(Nip17.CLIP_TAG, "c2", "0")), "")))
        // The copies have different ids, but hearts and zaps meet under the clip.
        assertNotEquals(theirs.id, mine.id)
        assertEquals(theirs.reactionKey, mine.reactionKey)
        // Sent to several people, or in a group, it's an ordinary note.
        assertNull(clip(listOf(amina, tom), listOf(Nip17.CLIP_TAG, "c1")).clipId)
        assertNull(clip(listOf(amina), listOf(Nip17.CLIP_TAG, "c1"), listOf(Nip17.GROUP_TAG, "g")).clipId)
        assertNull(clip(listOf(amina), listOf(Nip17.CLIP_TAG, "x".repeat(65))).clipId)
        assertEquals("c1", clip(listOf(amina), listOf("e", theirs.id), listOf(Nip17.ABOUT_CLIP_TAG, "c1")).aboutClip)
    }
}
