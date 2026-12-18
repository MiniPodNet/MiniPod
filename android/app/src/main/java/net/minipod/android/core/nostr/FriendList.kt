package net.minipod.android.core.nostr

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import net.minipod.android.core.auth.KeyManager
import timber.log.Timber

/**
 * The people who can hear the clips you send to Friends. Only you know who is on it: the list is a
 * NIP-51 follow set (kind 30000, d = "minipod-friends") whose names are encrypted to your own key,
 * so it follows you to a new phone and nobody else can read it. Nobody is told when they're added
 * or removed. Used from the main thread. Mirrors iOS FriendList.swift.
 */
class FriendList(private val relayPool: RelayPool, private val keyManager: KeyManager, private val prefs: SharedPreferences) {
    companion object {
        const val LIST_ID = "minipod-friends"
        /** Every friend gets their own encrypted copy, so a very long list would be slow to send. */
        const val LIMIT = 30
        const val FULL = "You can have up to $LIMIT friends."
        private const val NOT_SAVED = "Couldn't save your friends. Check your connection and try again."
    }

    class ListError(message: String) : Exception(message)

    var friends by mutableStateOf<List<String>>(emptyList()); private set
    var isSaving by mutableStateOf(false); private set

    private var owner = ""
    /** The list was read from relays, so saving can't replace a longer one with a stale copy. */
    private var isLoaded = false
    private var savedAt = 0L

    private fun cacheKey(account: String) = "friends_$account"

    private fun isCurrent(account: String) =
        account.isNotEmpty() && account == owner && keyManager.isLoggedIn.value && keyManager.publicKeyHex.value == account

    private fun signerFor(account: String): PrivateSigner? =
        if (!isCurrent(account)) null else keyManager.makePrivateSigner().getOrNull()?.takeIf { it.publicKeyHex == account }

    /** The account in use changed: its own list, from this phone first and then from relays. */
    suspend fun accountChanged() {
        val account = if (keyManager.isLoggedIn.value) keyManager.publicKeyHex.value else ""
        if (account != owner) {
            owner = account
            isLoaded = false
            savedAt = 0
            friends = prefs.getString(cacheKey(account), null)?.split(",")?.filter { it.length == 64 }.orEmpty()
        }
        if (account.isNotEmpty() && !isLoaded) load()
    }

    /**
     * Reads the newest list. True when it's sure to be the newest: enough relays answered, or they
     * still have the one this phone already knew.
     */
    private suspend fun load(): Boolean {
        val account = owner
        val signer = signerFor(account) ?: return false
        val filter = NostrFilter(authors = listOf(account), kinds = listOf(NostrKind.FOLLOW_SET), limit = 1, d = listOf(LIST_ID))
        val answer = runCatching { relayPool.queryWithStatus(listOf(filter), timeoutMs = 6_000) }.getOrNull() ?: return false
        if (!isCurrent(account)) return false
        val newest = answer.events.filter { it.pubkey == account && it.kind == NostrKind.FOLLOW_SET }.maxByOrNull { it.created_at }
        if (newest == null) {
            if (answer.isComplete) isLoaded = true
            return answer.isComplete
        }
        val sure = answer.isComplete || (isLoaded && newest.created_at >= savedAt)
        if (newest.created_at <= savedAt) { if (sure) isLoaded = true; return sure }
        val people = if (newest.content.isEmpty()) emptyList() else runCatching {
            JsonParser.parseString(signer.nip44Decrypt(newest.content, account)).asJsonArray.map { it.asJsonArray }
                .filter { it.size() > 1 && it[0].asString == "p" }.map { it[1].asString }
                .filter { it.length == 64 && it != account }.distinct()
        }.getOrElse { Timber.w(it, "[Friends] Couldn't read the list"); return false }
        if (!isCurrent(account)) return false
        show(people, newest.created_at)
        if (sure) isLoaded = true
        return sure
    }

    private fun show(people: List<String>, at: Long) {
        friends = people
        savedAt = at
        prefs.edit().putString(cacheKey(owner), people.joinToString(",")).apply()
    }

    suspend fun add(people: List<String>) = change { list ->
        (list + people).distinct().also { if (it.size > LIMIT) throw ListError(FULL) }
    }

    suspend fun remove(person: String) = change { it - person }

    /**
     * Changes the real list, saves it, and only then shows it: a friend shown as removed must
     * really be removed before the next clip goes out.
     */
    private suspend fun change(edit: (List<String>) -> List<String>) {
        val account = owner
        isSaving = true
        try {
            // Read again each time: the list may have changed on another phone since.
            if (!load()) throw ListError(NOT_SAVED)
            val people = edit(friends)
            if (people == friends) return
            val signer = signerFor(account) ?: throw ListError(NOT_SAVED)
            val names = JsonArray().apply { people.forEach { pk -> add(JsonArray().apply { add("p"); add(pk) }) } }
            val at = maxOf(System.currentTimeMillis() / 1000, savedAt + 1)
            val saved = runCatching {
                val content = signer.nip44Encrypt(names.toString(), account)
                val event = signer.sign(UnsignedEvent(account, at, NostrKind.FOLLOW_SET, listOf(listOf("d", LIST_ID)), content))
                isCurrent(account) && relayPool.publishConfirmed(event)
            }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; false }
            if (!saved) throw ListError(NOT_SAVED)
            if (isCurrent(account)) show(people, at)
        } finally {
            isSaving = false
        }
    }
}
