package net.minipod.android.core.push

import net.minipod.android.core.nostr.nips.Rumor
import net.minipod.android.core.nostr.nips.Nip17

/** What an alert says, once the phone has looked in its own inbox. Never who, never what. */
object PushAlert {
    const val GENERIC = "New private note"

    /** How far before the push a note may claim to have been written (phones' clocks differ). */
    const val SLACK_SECONDS = 15 * 60L

    /** The notes written around or after [pushedAt] (when the alert was sent); the inbox also holds older ones. */
    fun recent(notes: List<Rumor>, pushedAt: Long): List<Rumor> = notes.filter { it.created_at >= pushedAt - SLACK_SECONDS }

    /**
     * The words to show for these new notes; "" to show nothing (only the person's own copies, or
     * people they blocked); null when there are none to go by.
     */
    fun text(notes: List<Rumor>, me: String, blocked: Set<String>): String? {
        if (notes.isEmpty()) return null
        val newest = notes.filter { it.pubkey != me && it.pubkey !in blocked }.maxByOrNull { it.created_at } ?: return ""
        return when (newest.kind) {
            7 -> "Someone hearted your note"
            Nip17.FILE_MESSAGE_KIND -> if (newest.value(Nip17.GROUP_TAG) != null) "New voice note in a group" else "New private voice note"
            else -> GENERIC
        }
    }
}
