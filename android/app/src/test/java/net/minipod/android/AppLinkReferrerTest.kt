package net.minipod.android

import net.minipod.android.core.nostr.AppLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppLinkReferrerTest {
    private val npub = "npub1mf3ht0g8z0utdu0wkk5wm9cxa8mj0hca20tvssfvs5sse6pvccps62vkep"
    private val person = AppLink.Person("da6375bd0713f8b6f1eeb5a8ed9706e9f727df1d53d6c8412c85210ce82cc603")

    @Test
    fun findsTheInvite() {
        assertEquals(person, AppLink.fromReferrer("invite=$npub"))
        assertEquals(person, AppLink.fromReferrer("invite%3D$npub"))
        assertEquals(person, AppLink.fromReferrer("utm_source=x&invite=$npub&utm_medium=y"))
    }

    @Test
    fun ignoresEverythingElse() {
        for (text in listOf(null, "", "utm_source=google-play&utm_medium=organic", "invite=", "invite=npub1nonsense", "notinvite=$npub")) {
            assertNull(text, AppLink.fromReferrer(text))
        }
    }
}
