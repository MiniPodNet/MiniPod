package net.minipod.android

import net.minipod.android.core.nostr.nips.Rumor
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.push.PushAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pushes are empty, so the phone decides what an alert says, and whether there is one. */
class PushAlertTest {
    private val me = "a".repeat(64)
    private val sam = "b".repeat(64)
    private val now = 1_800_000_000L
    private fun note(from: String, kind: Int = Nip17.FILE_MESSAGE_KIND, at: Long = now, tags: List<List<String>> = emptyList()) =
        Rumor(from, kind, listOf(listOf("p", me)) + tags, "x", at)

    @Test fun `says what kind of note it is, never who`() {
        assertEquals("New private voice note", PushAlert.text(listOf(note(sam)), me, emptySet()))
        assertEquals("New voice note in a group", PushAlert.text(listOf(note(sam, tags = listOf(listOf(Nip17.GROUP_TAG, "g")))), me, emptySet()))
        assertEquals("Someone hearted your note", PushAlert.text(listOf(note(sam, kind = 7)), me, emptySet()))
        assertEquals("New private note", PushAlert.text(listOf(note(sam, kind = 14)), me, emptySet()))
    }

    @Test fun `own copies and blocked people do not buzz`() {
        assertEquals("", PushAlert.text(listOf(note(me)), me, emptySet()))
        assertEquals("", PushAlert.text(listOf(note(sam)), me, setOf(sam)))
        assertEquals("New private voice note", PushAlert.text(listOf(note(me, at = now + 5), note(sam)), me, emptySet()))
    }

    @Test fun `older notes in the inbox are not announced again`() {
        val old = note(sam, at = now - 3600)
        assertEquals(emptyList<Rumor>(), PushAlert.recent(listOf(old), now))
        assertEquals(1, PushAlert.recent(listOf(old, note(sam)), now).size)
        assertNull(PushAlert.text(emptyList(), me, emptySet()))
    }
}
