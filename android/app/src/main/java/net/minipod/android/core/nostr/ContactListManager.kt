package net.minipod.android.core.nostr

import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import net.minipod.android.core.auth.KeyManager
import timber.log.Timber

/**
 * Owns the logged-in user's NIP-02 contact list (kind:3). Single source of truth
 * for who the user follows. Mirrors iOS ContactListManager.
 *
 * - Restores from SharedPreferences cache instantly on init / login so the UI
 *   doesn't have to wait for relays.
 * - Loads the latest kind:3 event from relays whenever login transitions to true.
 * - `toggle(pubkey)` mutates the local set and republishes the full kind:3.
 *
 * Private follows: people followed without it showing on the public list. They're kept in a
 * NIP-51 follow set (kind 30000, d = "minipod-private-follows") whose items are NIP-44 encrypted
 * to the user's own key, so only they can read them. [followedPubkeys] is both lists together,
 * so the Following feed treats them the same. Relays still see which people the feed asks for.
 */
class ContactListManager(
    private val relayPool: RelayPool,
    private val keyManager: KeyManager,
    private val prefs: SharedPreferences
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Everyone followed, public and private. */
    private val _followedPubkeys = MutableStateFlow<Set<String>>(emptySet())
    val followedPubkeys: StateFlow<Set<String>> = _followedPubkeys
    private val _privateFollows = MutableStateFlow<Set<String>>(emptySet())
    val privateFollows: StateFlow<Set<String>> = _privateFollows

    /**
     * One account's lists. Switching accounts swaps the whole object, so an answer that arrives
     * late for the old account can only reach the old account's lists, and nothing of one
     * account (its follows, its relay list) can be published under another.
     */
    private class Lists(val owner: String) {
        /** Only the public ones (the kind-3 list). */
        var publicFollows: Set<String> = emptySet()
        var privateFollows: Set<String> = emptySet()
        var privateListLoaded = false

        // Clobbering guards: never republish kind:3 until the real list has loaded from relays,
        // and preserve the relay-list `content` + any non-`p` tags from the latest fetched event.
        var remoteListLoaded = false
        var preservedContent = ""
        var preservedOtherTags: List<List<String>> = emptyList()

        /** Times of the newest lists known here. An older one from a relay never replaces them. */
        var publicListAt = 0L
        var privateListAt = 0L
        /** The key was made on this phone in this session, so no other app can have a list for it. */
        var madeHere = false
        /** Changes shown at once while the newest list is read and the new one is sent. */
        val inProgress = mutableListOf<Change>()
        /** Changes run one after the other, so each starts from the list the one before it made. */
        val changes = kotlinx.coroutines.sync.Mutex()
    }
    private class Change(val people: Set<String>, val following: Boolean)

    private val lock = Any()
    private var lists = Lists("")

    /** The signed-in account's lists, starting from its cache when the account has changed. */
    private fun current(): Lists = synchronized(lock) {
        val owner = if (keyManager.isLoggedIn.value) keyManager.publicKeyHex.value else ""
        if (lists.owner != owner) {
            lists = Lists(owner).apply {
                if (owner.isNotEmpty()) {
                    publicFollows = loadFromCache(owner).orEmpty()
                    privateFollows = prefs.getStringSet(privateCacheKey(owner), null).orEmpty()
                }
            }
            showLocked()
        }
        lists
    }

    private fun showLocked() {
        // The lock shows only when they really are off the public list: someone on both is followed publicly.
        _privateFollows.value = lists.privateFollows - lists.publicFollows
        _followedPubkeys.value = lists.inProgress.fold(lists.publicFollows + lists.privateFollows) { all, c ->
            if (c.following) all + c.people else all - c.people
        }
    }

    /** Changes one account's lists, and shows them if that account is still the one in use. */
    private fun change(l: Lists, block: Lists.() -> Unit) = synchronized(lock) {
        l.block()
        if (l === lists) showLocked()
    }

    init {
        // Restore cached list immediately if already logged in.
        current()
        scope.launch {
            // Keyed on the account too, so switching accounts loads the new one's lists, and
            // stops waiting for the old one's.
            kotlinx.coroutines.flow.combine(keyManager.isLoggedIn, keyManager.publicKeyHex) { loggedIn, pk -> if (loggedIn) pk else "" }
                .distinctUntilChanged()
                .collectLatest {
                    val l = current()
                    if (l.owner.isEmpty()) return@collectLatest
                    loadContactList(l)
                    loadPrivateFollows(l)
                }
        }
    }

    fun isFollowing(pubkey: String): Boolean = _followedPubkeys.value.contains(pubkey)

    /**
     * Fetches the latest kind:3 event for the logged-in user and updates state. True when it's sure
     * to be the newest, so it can be changed and published: enough relays answered, or they still
     * have the one this phone already knew.
     */
    suspend fun loadContactList(): Boolean {
        val l = current()
        return l.owner.isNotEmpty() && loadContactList(l)
    }

    private suspend fun loadContactList(l: Lists): Boolean {
        val filter = NostrFilter(
            authors = listOf(l.owner),
            kinds = listOf(NostrKind.CONTACT_LIST),
            limit = 1
        )
        fun newest(events: List<NostrEvent>) =
            events.filter { it.pubkey == l.owner && it.kind == NostrKind.CONTACT_LIST }.maxByOrNull { it.created_at }
        var result = runCatching { relayPool.queryWithStatus(listOf(filter), timeoutMs = 6_000) }.getOrNull()
            ?: return l.madeHere
        var latest = newest(result.events)
        // None on the relays in use. An account that started in another app may keep it elsewhere.
        if (latest == null && result.isComplete && l.publicListAt == 0L && !l.madeHere) {
            result = runCatching { relayPool.queryIndexRelays(filter) }.getOrNull() ?: return false
            latest = newest(result.events)
        }
        if (latest == null) {
            // Only a finished answer proves the user really follows nobody yet.
            val sure = l.madeHere || (result.isComplete && (l.remoteListLoaded || l.publicFollows.isEmpty()))
            if (sure) change(l) { remoteListLoaded = true }
            return sure
        }
        val sure = result.isComplete || l.madeHere || (l.remoteListLoaded && latest.created_at >= l.publicListAt)
        val pubkeys = latest.tags
            .mapNotNull { tag ->
                if (tag.size < 2 || tag[0] != "p") null
                else tag[1].trim().takeIf { it.isNotEmpty() }
            }
            .toSet()
        change(l) {
            if (sure) remoteListLoaded = true
            // A relay that missed this phone's last change still has the list from before it.
            if (latest.created_at > publicListAt) {
                publicFollows = pubkeys
                // Preserve everything that isn't a follow ("p") tag plus the relay-list content, so
                // a later follow/unfollow republish doesn't strip the user's relay list / other data.
                preservedContent = latest.content
                preservedOtherTags = latest.tags.filter { it.firstOrNull() != "p" }
                publicListAt = latest.created_at
                saveToCache(owner, pubkeys)
            }
        }
        Timber.d("[ContactList] Loaded ${pubkeys.size} follows")
        return sure
    }

    /** Reads the encrypted private list. With a signer app, the signer decrypts it. */
    suspend fun loadPrivateFollows(): Boolean {
        val l = current()
        return l.owner.isNotEmpty() && loadPrivateFollows(l)
    }

    private suspend fun loadPrivateFollows(l: Lists): Boolean {
        val signer = privateSignerFor(l) ?: return false
        val filter = NostrFilter(authors = listOf(l.owner), kinds = listOf(NostrKind.FOLLOW_SET), limit = 1, d = listOf(PRIVATE_LIST_ID))
        val result = runCatching { relayPool.queryWithStatus(listOf(filter), timeoutMs = 6_000) }.getOrNull() ?: return l.madeHere
        val latest = result.events.filter { it.pubkey == l.owner && it.kind == NostrKind.FOLLOW_SET }.maxByOrNull { it.created_at }
        if (latest == null) {
            val sure = result.isComplete || l.madeHere
            if (sure) change(l) { privateListLoaded = true }
            return sure
        }
        val sure = result.isComplete || l.madeHere || (l.privateListLoaded && latest.created_at >= l.privateListAt)
        if (latest.created_at <= l.privateListAt) { if (sure) change(l) { privateListLoaded = true }; return sure }
        val items = if (latest.content.isEmpty()) emptySet() else runCatching {
            val plain = signer.nip44Decrypt(latest.content, l.owner)
            com.google.gson.JsonParser.parseString(plain).asJsonArray.mapNotNull { tag ->
                val t = tag.asJsonArray
                if (t.size() >= 2 && t[0].asString == "p") t[1].asString else null
            }.toSet()
        }.getOrElse { Timber.w(it, "[ContactList] Couldn't read the private follows list"); return false }
        change(l) {
            if (sure) privateListLoaded = true
            if (latest.created_at > privateListAt) {
                privateFollows = items
                privateListAt = latest.created_at
                prefs.edit().putStringSet(privateCacheKey(owner), items).apply()
            }
        }
        return sure
    }

    /**
     * Runs one change after those before it. The new state shows at once and is taken back when the
     * change couldn't be made. [work] starts with the real, newest list: a kind:3 list replaces the
     * whole previous one, so publishing without it could wipe follows made in another app.
     */
    private fun change(l: Lists, people: Set<String>, following: Boolean, onFailure: () -> Unit, work: suspend () -> Boolean) {
        val shown = Change(people, following)
        change(l) { inProgress += shown }
        // Undispatched, so changes line up in the order they were tapped.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val done = l.changes.withLock { kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { work() }.getOrDefault(false) } }
            change(l) { inProgress -= shown }
            if (!done) {
                Timber.w("[ContactList] Couldn't confirm the current list; change not published")
                kotlinx.coroutines.withContext(Dispatchers.Main) { onFailure() }
            }
        }
    }

    /** Toggles follow state for [pubkey] and republishes a fresh kind:3 event. */
    fun toggle(pubkey: String, onFailure: () -> Unit = {}) {
        val l = current()   // the account that was tapped in, even if it changes meanwhile
        if (l.owner.isEmpty()) return
        val following = pubkey !in _followedPubkeys.value
        change(l, setOf(pubkey), following, onFailure) {
            if (!loadContactList(l)) return@change false
            if (following) pubkey in l.publicFollows || pubkey in l.privateFollows || publish(l, l.publicFollows + pubkey)
            // Someone can be on both lists, or on one this phone hasn't read yet.
            else (pubkey !in l.publicFollows || publish(l, l.publicFollows - pubkey)) &&
                (pubkey !in l.privateFollows || setPrivate(l, pubkey, false))
        }
    }

    /**
     * Follow someone without it showing on the public list. Someone already followed publicly
     * moves to the private list (an older public list may still be kept by relays).
     */
    fun followPrivately(pubkey: String, onFailure: () -> Unit = {}) {
        val l = current()
        if (l.owner.isEmpty()) return
        change(l, setOf(pubkey), true, onFailure) {
            // On the private list first, so a failure in between never loses the person.
            loadContactList(l) && setPrivate(l, pubkey, true) &&
                (pubkey !in l.publicFollows || publish(l, l.publicFollows - pubkey))
        }
    }

    private suspend fun setPrivate(l: Lists, pubkey: String, following: Boolean): Boolean {
        // Like kind 3, the private list replaces itself; don't publish one without the real list.
        if (!loadPrivateFollows(l)) return false
        if ((pubkey in l.privateFollows) == following) return true
        val signer = privateSignerFor(l) ?: return false
        val next = if (following) l.privateFollows + pubkey else l.privateFollows - pubkey
        val at = maxOf(System.currentTimeMillis() / 1000, l.privateListAt + 1)
        return runCatching {
            val items = com.google.gson.JsonArray().apply {
                next.sorted().forEach { pk -> add(com.google.gson.JsonArray().apply { add("p"); add(pk) }) }
            }
            val content = signer.nip44Encrypt(items.toString(), l.owner)
            val signed = signer.sign(UnsignedEvent(
                pubkey = l.owner,
                created_at = at,
                kind = NostrKind.FOLLOW_SET,
                tags = listOf(listOf("d", PRIVATE_LIST_ID)),
                content = content
            ))
            // Counted only once a relay has kept it, so the lock never shows for a list nobody has.
            if (!relayPool.publishConfirmed(signed)) return@runCatching false
            change(l) { privateFollows = next; privateListAt = at }
            prefs.edit().putStringSet(privateCacheKey(l.owner), next).apply()
            true
        }.getOrElse { Timber.w(it, "[ContactList] Private list publish failed"); false }
    }

    /**
     * Follows these people in one go and publishes once: a new account starts out following
     * MiniPicks and whoever's link brought them. [isNew]: a key made just now has no list on relays.
     */
    fun follow(pubkeys: List<String>, isNew: Boolean = false) {
        val l = current()
        if (l.owner.isEmpty()) return
        if (isNew) change(l) { madeHere = true; remoteListLoaded = true }
        val wanted = pubkeys.filter { it.length == 64 && it != l.owner && it !in _followedPubkeys.value }.toSet()
        if (wanted.isEmpty()) return
        change(l, wanted, true, onFailure = {}) {
            if (!isNew && !loadContactList(l)) return@change false
            val add = wanted - l.publicFollows - l.privateFollows
            add.isEmpty() || publish(l, l.publicFollows + add)
        }
    }

    /** The key for these lists, or null once another account is in use: a list is only ever signed by its owner. */
    private fun signerFor(l: Lists): EventSigner? =
        keyManager.makeSigner().getOrNull()?.takeIf { it.publicKeyHex == l.owner }
    private fun privateSignerFor(l: Lists): PrivateSigner? =
        keyManager.makePrivateSigner().getOrNull()?.takeIf { it.publicKeyHex == l.owner }

    /** Signs and sends the whole public list, and only then counts it as the list. */
    private suspend fun publish(l: Lists, people: Set<String>): Boolean {
        val signer = signerFor(l) ?: return false
        // Never older than the list it replaces, or relays would keep the old one.
        val at = maxOf(System.currentTimeMillis() / 1000, l.publicListAt + 1)
        val unsigned = UnsignedEvent(
            pubkey = l.owner,
            created_at = at,
            kind = NostrKind.CONTACT_LIST,
            tags = l.preservedOtherTags + people.map { listOf("p", it) },
            content = l.preservedContent
        )
        return runCatching {
            if (!relayPool.publishConfirmed(signer.sign(unsigned))) return@runCatching false
            change(l) { publicFollows = people; publicListAt = at }
            saveToCache(l.owner, people)
            Timber.d("[ContactList] Published updated list with ${people.size} follows")
            true
        }.getOrElse { Timber.w(it, "[ContactList] Publish failed"); false }
    }

    private fun cacheKey(pubkey: String) = "contactList_$pubkey"
    private fun privateCacheKey(pubkey: String) = "privateFollows_$pubkey"

    companion object {
        const val PRIVATE_LIST_ID = "minipod-private-follows"
    }

    private fun saveToCache(pubkey: String, set: Set<String>) {
        prefs.edit().putStringSet(cacheKey(pubkey), set).apply()
    }

    private fun loadFromCache(pubkey: String): Set<String>? =
        prefs.getStringSet(cacheKey(pubkey), null)?.takeIf { it.isNotEmpty() }
}
