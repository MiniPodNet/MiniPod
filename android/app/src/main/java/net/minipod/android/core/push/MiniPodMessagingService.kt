package net.minipod.android.core.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.LocalEventSigner
import net.minipod.android.core.services.BlockList
import net.minipod.android.core.services.PrivateMessageService
import org.koin.java.KoinJavaComponent.getKoin

/**
 * Google wakes this when a private note arrives. The message is empty, so Google learns nothing
 * about the note. The phone then looks in the person's own inbox relays (for each account on it) and opens what's new
 * there (when the key is on this phone), so their own copies and blocked people don't buzz. The
 * alert says what kind of note it is, never what's in it.
 */
class MiniPodMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        runBlocking { PushNotifications.register(token) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (!PushNotifications.enabled) return
        val now = System.currentTimeMillis()
        val pushedAt = message.sentTime.takeIf { it in 1..now } ?: now
        // Which of the accounts on this phone it's for, in a word only this phone understands.
        val account = PushNotifications.accountOf(message.data["a"])
        val (who, text) = runCatching { runBlocking { describe(pushedAt / 1000, account) } }.getOrNull() ?: (account to null)
        if (text?.isEmpty() == true) return
        PushNotifications.show(applicationContext, text ?: PushAlert.GENERIC, who)
    }

    /** Whose note it is, and what to say: "" means don't show anything, null that it couldn't tell, so
     *  the alert says only that a note arrived. */
    private suspend fun describe(pushedAt: Long, account: String?): Pair<String?, String?> {
        val keys = getKoin().get<KeyManager>()
        // Only a key kept on this phone can open notes in the background; signer apps would ask.
        val signers = keys.localSigners().filter { account == null || it.publicKeyHex == account }
        if (signers.isEmpty()) {
            val active = keys.publicKeyHex.value
            return account to if (PushNotifications.justSent() && (account == null || account == active)) "" else null
        }
        val service = getKoin().get<PrivateMessageService>()
        val blocked = getKoin().get<BlockList>().blocked.value
        suspend fun look(signer: LocalEventSigner): String? {
            val me = signer.publicKeyHex
            val handled = PushNotifications.handled()
            // By account: a note from one account on this phone to another reaches both.
            val notes = PushAlert.recent(service.newForAlert(PushNotifications.inboxOf(me), signer), pushedAt).filter { "${it.id}:$me" !in handled }
            PushNotifications.markHandled(notes.map { "${it.id}:$me" })
            return PushAlert.text(notes, me, blocked)
        }
        suspend fun lookAll(): Pair<String, String>? = coroutineScope {
            val found = signers.map { s -> async { look(s)?.let { s.publicKeyHex to it } } }.awaitAll().filterNotNull()
            found.firstOrNull { it.second.isNotEmpty() } ?: found.firstOrNull()
        }
        // Google gives this about ten seconds, all told.
        val found = withTimeoutOrNull(8_500) {
            lookAll() ?: run { delay(1_000); lookAll() }   // a relay may need a moment
        }
        if (found != null) { PushNotifications.markFound(found.first); return found }
        // Two notes close together: the check for the first one already covered this one.
        return account to if (signers.any { PushNotifications.justFound(it.publicKeyHex) }) "" else null
    }
}
