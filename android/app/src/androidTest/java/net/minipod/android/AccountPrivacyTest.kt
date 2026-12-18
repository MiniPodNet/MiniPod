package net.minipod.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.minipod.android.core.audio.TalkMemory
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.auth.SessionCleaner
import net.minipod.android.core.nostr.ContactListManager
import net.minipod.android.presentation.mp.MPStore
import net.minipod.android.presentation.mp.PrivateChatStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File

/**
 * Two throwaway accounts on one phone: neither sees the other's private lists, and "Delete all
 * data" leaves nothing of either. Wipes the app's data, so run it on an emulator. Publishes nothing.
 */
@RunWith(AndroidJUnit4::class)
class AccountPrivacyTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val koin get() = GlobalContext.get()
    private val friend = "ab".repeat(32)
    private val secretWords = "words-only-the-owner-may-read"

    private suspend fun waitFor(what: String, check: () -> Boolean) {
        repeat(100) { if (check()) return; delay(50) }
        throw AssertionError(what)
    }

    private fun prefs(name: String) = context.getSharedPreferences(name, 0)

    @Test
    fun accountsStayApartAndDeletingLeavesNothing() = runBlocking {
        val keys: KeyManager = koin.get()
        val follows: ContactListManager = koin.get()
        val chats: PrivateChatStore = koin.get()
        val cleaner: SessionCleaner = koin.get()
        cleaner.deleteAllLocalData()

        val first = keys.generateAndLogin().getOrThrow().let { keys.publicKeyHex.value }
        prefs("minipod_contacts").edit().putStringSet("privateFollows_$first", setOf(friend)).commit()
        MPStore.prefs.edit().putString("minipod.talk.memory.$first", """{"memory":"$secretWords"}""").commit()
        TalkMemory.load(first, MPStore.prefs)
        assertEquals(secretWords, TalkMemory.data.memory)
        chats.configure(first)
        chats.accept(friend)

        // A second account starts empty.
        keys.generateAndLogin().getOrThrow()
        val second = keys.publicKeyHex.value
        assertTrue(first != second)
        waitFor("the second account sees the first one's follows") { follows.followedPubkeys.value.isEmpty() }
        chats.configure(second)
        TalkMemory.load(second, MPStore.prefs)
        assertTrue(chats.accepted.isEmpty())
        assertEquals("", TalkMemory.data.memory)

        // Back to the first: its own list returns, and only there.
        cleaner.beforeSwitch()
        assertTrue(keys.switchTo(first))
        waitFor("the first account's list didn't come back") { follows.privateFollows.value == setOf(friend) }
        chats.configure(first)
        assertEquals(setOf(friend), chats.accepted)
        assertTrue(keys.switchTo(second))
        waitFor("the second account sees the first one's follows") { follows.privateFollows.value.isEmpty() }

        // Everything goes.
        chats.localFile("note").writeText(secretWords)
        File(context.cacheDir, "pn-send-1.m4a").writeText(secretWords)
        fun kept() = (File(context.dataDir, "shared_prefs").walk() + context.filesDir.walk() + context.cacheDir.walk())
            .filter { it.isFile }
            .filter { f -> f.readText(Charsets.ISO_8859_1).let { text -> listOf(first, second, first.take(16), second.take(16), friend, secretWords).any { it in text } } }
            .map { it.name }.toSet()
        delay(1500)
        // The search works: before deleting, it finds all of these.
        assertTrue(kept().toString(), kept().containsAll(setOf("minipod_contacts.xml", "minipod.private.xml", "mp2.xml", "note.m4a", "pn-send-1.m4a")))
        cleaner.deleteAllLocalData()
        delay(1500)
        assertEquals(emptySet<String>(), kept())
        assertEquals("", TalkMemory.data.memory)
        assertTrue(!keys.isLoggedIn.value && keys.accountPubkeys.value.isEmpty() && follows.followedPubkeys.value.isEmpty())
    }
}
