package net.minipod.android.core.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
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
 * about the note. The phone then looks in the person's own inbox relays and opens what's new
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
        val text = runCatching { runBlocking { describe(pushedAt / 1000) } }.getOrNull() ?: PushAlert.GENERIC
        if (text.isEmpty()) return
        PushNotifications.show(applicationContext, text)
    }

    /** "" means: don't show anything. Null: couldn't tell, so say only that a note arrived. */
    private suspend fun describe(pushedAt: Long): String? {
        val keys = getKoin().get<KeyManager>()
        // Only a key kept on this phone can open notes in the background; signer apps would ask.
        val signer = keys.makePrivateSigner().getOrNull() as? LocalEventSigner
            ?: return if (PushNotifications.justSent()) "" else null
        val service = getKoin().get<PrivateMessageService>()
        val inbox = PushNotifications.inboxOf(signer.publicKeyHex)
        val blocked = getKoin().get<BlockList>().blocked.value
        suspend fun look(): String? {
            val handled = PushNotifications.handled()
            val notes = PushAlert.recent(service.newForAlert(inbox, signer), pushedAt).filter { it.id !in handled }
            PushNotifications.markHandled(notes.map { it.id })
            return PushAlert.text(notes, signer.publicKeyHex, blocked)
        }
        // Google gives this about ten seconds, all told.
        val found = withTimeoutOrNull(8_500) {
            look() ?: run { delay(1_000); look() }   // a relay may need a moment
        }
        if (found != null) { PushNotifications.markFound(); return found }
        // Two notes close together: the check for the first one already covered this one.
        return if (PushNotifications.justFound()) "" else null
    }
}
