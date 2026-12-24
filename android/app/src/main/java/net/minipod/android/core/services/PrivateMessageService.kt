package net.minipod.android.core.services

import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.nostr.DirectRelay
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.Nip46Client
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.PrivateSigner
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.URLSafety
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.bytesUpTo
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.nostr.nips.Nip59
import net.minipod.android.core.nostr.nips.Rumor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Private notes and groups (NIP-17). Sends voice notes gift-wrapped to each person's inbox relays
 * (kind 10050) and reads the notes waiting in the user's own inbox. Old NIP-04 chats stay
 * readable; nothing new is sent with NIP-04. Groups are rooms of at most Nip17.MAX_PARTICIPANTS people.
 * Mirrors iOS PrivateMessageService.swift.
 */
class PrivateMessageService(
    private val relayPool: RelayPool,
    private val client: OkHttpClient,
    private val gson: Gson,
    private val uploader: BlossomUploader,
    private val cacheDir: File
) {
    companion object {
        /** The apps record and import up to 100 MB. A server (or a stranger's link) that sends more is cut off. */
        private const val LARGEST_VOICE_NOTE = 101L * 1024 * 1024
        /** Used when the user hasn't published an inbox list yet. */
        val DEFAULT_INBOX_RELAYS = listOf("wss://relay.primal.net", "wss://relay.damus.io", "wss://nos.lol")
        /** Lists MiniPod published as the default before; a user still on one gets the new default.
         *  (auth.nostr1.com closed for good in December 2026.) */
        private val OLD_DEFAULT_INBOX_RELAYS = listOf(
            setOf("wss://relay.damus.io", "wss://nos.lol", "wss://relay.0xchat.com"),
            setOf("wss://auth.nostr1.com", "wss://relay.damus.io", "wss://nos.lol")
        )

        /**
         * An inbox list plus MiniPod's default inbox relays. Lists made by other apps often name
         * relays that no longer exist, and some internet providers block single relays; without the
         * extra ones a note could be "sent" and never be found.
         */
        internal fun withDefaults(inbox: List<String>) = (inbox.take(8) + DEFAULT_INBOX_RELAYS).map { it.trimEnd('/') }.distinct()
    }

    sealed class SendError(message: String) : Exception(message) {
        object TooManyPeople : SendError("This group is full.")
        object NoRecipients : SendError("Choose someone to send the note to.")
        class NoInbox(val people: List<String>) : SendError(
            if (people.size == 1) "This person can't receive private notes yet." else "${people.size} of these people can't receive private notes yet.")
        object UploadFailed : SendError("The voice note couldn't be uploaded. Check your connection and try again.")
        class NotDelivered(val people: List<String>) : SendError(
            if (people.size == 1) "The note didn't reach this person. Try again." else "The note didn't reach ${people.size} people. Try again.")
    }

    private val now get() = System.currentTimeMillis() / 1000L
    private val inboxCache = mutableMapOf<String, Pair<List<String>, Long>>()

    // ── Inbox relays (kind 10050) ──

    suspend fun inboxRelays(pubkey: String, refresh: Boolean = false): List<String> {
        if (!refresh) synchronized(inboxCache) {
            inboxCache[pubkey]?.let { (relays, at) -> if (now - at < 30 * 60) return relays }
        }
        val found = relayPool.query(listOf(NostrFilter(authors = listOf(pubkey), kinds = listOf(Nip17.INBOX_RELAYS_KIND), limit = 3)),
            timeoutMs = 6_000, eoseQuorumFraction = 0.6f)
        val newest = found.filter { it.pubkey == pubkey }.maxByOrNull { it.created_at }
        val relays = newest?.let { Nip17.inboxRelays(it) } ?: emptyList()
        synchronized(inboxCache) { inboxCache[pubkey] = relays to now }
        return relays
    }

    suspend fun publishInboxRelays(relays: List<String>, signer: EventSigner): Boolean {
        val event = signer.sign(UnsignedEvent(signer.publicKeyHex, now, Nip17.INBOX_RELAYS_KIND, relays.map { listOf("relay", it) }, ""))
        val accepted = relayPool.publishConfirmed(event)
        if (accepted) synchronized(inboxCache) { inboxCache[signer.publicKeyHex] = relays to now }
        return accepted
    }

    /**
     * Where to deliver to [pubkey]: their inbox list when they have one; otherwise their own read
     * relays (NIP-65) plus MiniPod's default inbox relays. The note is still end-to-end encrypted.
     */
    suspend fun deliveryRelays(pubkey: String): List<String> {
        val inbox = inboxRelays(pubkey)
        if (inbox.isNotEmpty()) return withDefaults(inbox)
        val lists = relayPool.query(listOf(NostrFilter(authors = listOf(pubkey), kinds = listOf(10002), limit = 3)),
            timeoutMs = 6_000, eoseQuorumFraction = 0.6f)
        val newest = lists.filter { it.pubkey == pubkey }.maxByOrNull { it.created_at }
        val read = (newest?.tags ?: emptyList())
            .filter { it.size > 1 && it[0] == "r" && (it.size == 2 || it[2] == "read") }
            .map { it[1] }.filter { it.startsWith("wss://") }
        return (read.take(4) + DEFAULT_INBOX_RELAYS).distinct()
    }

    /** The user's own inbox; publishes the default list first if they have none. */
    suspend fun ensureOwnInbox(signer: EventSigner): List<String> =
        findOrPublishOwnInbox(signer).also { net.minipod.android.core.push.PushNotifications.rememberInbox(signer.publicKeyHex, it) }

    private suspend fun findOrPublishOwnInbox(signer: EventSigner): List<String> {
        val existing = inboxRelays(signer.publicKeyHex)
        if (existing.isNotEmpty() && existing.toSet() !in OLD_DEFAULT_INBOX_RELAYS) return withDefaults(existing)
        // Not waited for, and asked once per launch: a signer app may want the person's yes first.
        if (announcedInbox.add(signer.publicKeyHex)) {
            background.launch { runCatching { publishInboxRelays(DEFAULT_INBOX_RELAYS, signer) }.also { timber.log.Timber.d("[Private] inbox announced: %s", it) } }
        }
        return DEFAULT_INBOX_RELAYS
    }
    private val announcedInbox = java.util.Collections.synchronizedSet(HashSet<String>())
    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    // ── Sending ──

    /**
     * Encrypts the audio on the phone, uploads it, and sends one gift-wrapped copy to each person's
     * inbox, plus one to the user's own. Checks everyone can receive before uploading anything.
     */
    suspend fun sendVoiceNote(
        audio: ByteArray,
        mimeType: String,
        durationSeconds: Int?,
        recipients: List<String>,
        subject: String? = null,
        groupId: String? = null,
        replyTo: String? = null,
        aboutClip: String? = null,
        signer: PrivateSigner,
        invite: String? = null
    ): Nip17.Message = coroutineScope {
        val me = signer.publicKeyHex
        val others = recipients.distinct().filter { it != me }
        if (others.isEmpty()) throw SendError.NoRecipients
        if (others.size + 1 > Nip17.MAX_PARTICIPANTS) throw SendError.TooManyPeople

        val inboxes = others.map { p -> async { p to deliveryRelays(p) } }.awaitAll().toMap().toMutableMap()
        val unreachable = others.filter { inboxes[it].isNullOrEmpty() }
        if (unreachable.isNotEmpty()) throw SendError.NoInbox(unreachable)
        inboxes[me] = ensureOwnInbox(signer)

        val (file, urls) = encryptAndUpload(audio, signer)
        val extra = (groupId?.let { listOf(listOf(Nip17.GROUP_TAG, it)) } ?: emptyList()) +
            (replyTo?.let { listOf(listOf("e", it, "")) } ?: emptyList()) +
            (aboutClip?.let { listOf(listOf(Nip17.ABOUT_CLIP_TAG, it)) } ?: emptyList()) +
            // The first answer to someone's link says which link (to one person only).
            (invite?.takeIf { others.size == 1 }?.let { listOf(listOf(net.minipod.android.core.InviteLink.INVITE_TAG, it)) } ?: emptyList())
        val rumor = Nip17.voiceNoteRumor(me, others, urls[0], file, mimeType, durationSeconds, subject, extra, fallbackUrls = urls.drop(1))
        val failed = deliver(rumor, others, inboxes[me] ?: DEFAULT_INBOX_RELAYS, inboxes, signer)
        if (failed.isNotEmpty()) throw SendError.NotDelivered(failed)
        Nip17.parse(rumor) ?: throw SendError.UploadFailed
    }

    /**
     * Re-sends earlier group notes to people just added, so they can hear what was said before.
     * Each note keeps its time and points at the same scrambled file (nothing is uploaded again),
     * says who first recorded it, and goes only to the new people. Then one notice tells the
     * whole group. Returns the notice. Mirrors iOS.
     */
    suspend fun shareEarlierNotes(notes: List<Nip17.Message>, newPeople: List<String>, members: List<String>,
                                  groupId: String, subject: String?, signer: PrivateSigner): Nip17.Message = coroutineScope {
        val me = signer.publicKeyHex
        val everyone = (members + newPeople).toSet().minus(me).sorted()
        if (everyone.size + 1 > Nip17.MAX_PARTICIPANTS) throw SendError.TooManyPeople
        val inboxes = everyone.map { p -> async { p to deliveryRelays(p) } }.awaitAll().toMap()
        val unreachable = everyone.filter { inboxes[it].isNullOrEmpty() }
        if (unreachable.isNotEmpty()) throw SendError.NoInbox(unreachable)

        var shared = 0
        for (note in notes) {
            val file = note.file ?: continue
            if (note.sharedNotes != null) continue
            val tags = everyone.map { listOf("p", it) }.toMutableList()
            file.mimeType?.let { tags += listOf("file-type", it) }
            tags += listOf(listOf("encryption-algorithm", "aes-gcm"), listOf("decryption-key", file.keyHex), listOf("decryption-nonce", file.nonceHex))
            file.sha256?.let { tags += listOf("x", it) }
            tags += file.fallbackUrls.map { listOf("fallback", it) }
            file.durationSeconds?.let { tags += listOf("duration", it.toString()) }
            if (!subject.isNullOrEmpty()) tags += listOf("subject", subject)
            tags += listOf(listOf(Nip17.GROUP_TAG, groupId), listOf(Nip17.SHARED_FROM_TAG, note.speaker))
            val rumor = Rumor(me, Nip17.FILE_MESSAGE_KIND, tags, file.url, note.createdAt)
            val reached = newPeople.map { person ->
                async {
                    val wrap = runCatching { Nip59.giftWrap(rumor, person, signer) }.getOrNull()
                    wrap != null && DirectRelay.publish(client, gson, wrap, inboxes[person] ?: emptyList()).isNotEmpty()
                }
            }.awaitAll().any { it }
            if (reached) shared++
        }
        if (shared == 0 && notes.isNotEmpty()) throw SendError.NotDelivered(newPeople)

        val tags = everyone.map { listOf("p", it) } + listOf(listOf(Nip17.GROUP_TAG, groupId), listOf(Nip17.SHARED_NOTES_TAG, shared.toString())) +
            (if (!subject.isNullOrEmpty()) listOf(listOf("subject", subject)) else emptyList())
        val notice = Rumor(me, Nip17.CHAT_MESSAGE_KIND, tags, "")
        deliver(notice, everyone, ensureOwnInbox(signer), inboxes, signer)
        Nip17.parse(notice) ?: throw SendError.UploadFailed
    }

    /** Encrypts, then uploads. The servers only ever see scrambled bytes. */
    private suspend fun encryptAndUpload(audio: ByteArray, signer: PrivateSigner, oneTimeKey: ByteArray? = null): Pair<Nip17.EncryptedFile, List<String>> {
        val file = withContext(Dispatchers.Default) { Nip17.encryptFile(audio) }
        val temp = File(cacheDir, "pn-${System.nanoTime()}.bin")
        val urls = try {
            withContext(Dispatchers.IO) { temp.writeBytes(file.data) }
            runCatching { uploader.uploadPrivateNote(temp, signer, oneTimeKey) }.getOrDefault(emptyList())
        } finally {
            temp.delete()
        }
        if (urls.isEmpty()) throw SendError.UploadFailed
        return file to urls
    }

    // ── Invite links ──

    /**
     * Scrambles a note for an invite link and stores it on the usual private-note servers. Also returns
     * the one-time key it was stored with, which can delete it.
     */
    suspend fun uploadForInvite(audio: ByteArray, durationSeconds: Int, signer: PrivateSigner): Pair<net.minipod.android.core.InviteLink.Note, String> {
        val key = net.minipod.android.core.nostr.Secp256k1Keys.randomPrivkey()
        val (file, urls) = encryptAndUpload(audio, signer, key)
        val u = android.net.Uri.parse(urls[0])
        val origin = "https://" + (u.host ?: throw SendError.UploadFailed) + (if (u.port > 0) ":${u.port}" else "")
        return net.minipod.android.core.InviteLink.Note(file.sha256, file.keyHex, file.nonceHex, durationSeconds, origin) to
            net.minipod.android.core.nostr.nips.Nip19.bytesToHex(key)
    }

    suspend fun deleteInviteFile(note: net.minipod.android.core.InviteLink.Note, fileKey: String) = uploader.deletePrivateNote(note.sha256, fileKey)

    /** Tells whoever's link brought you that you've joined. Only sent right after making an account. */
    suspend fun sendJoined(inviter: String, invite: String?, signer: PrivateSigner): Boolean {
        val tags = listOfNotNull(listOf("p", inviter), invite?.let { listOf(net.minipod.android.core.InviteLink.INVITE_TAG, it) },
            listOf(net.minipod.android.core.InviteLink.JOINED_TAG, "1"))
        return sendInRoom(Rumor(signer.publicKeyHex, Nip17.CHAT_MESSAGE_KIND, tags, ""), listOf(inviter), signer)
    }

    /** Asks the person who made a link to add you to their group: one empty note with the link's id. */
    suspend fun sendJoinRequest(inviter: String, invite: String, group: String, signer: PrivateSigner): Nip17.Message? {
        val rumor = Rumor(signer.publicKeyHex, Nip17.CHAT_MESSAGE_KIND,
            listOf(listOf("p", inviter), listOf(net.minipod.android.core.InviteLink.INVITE_TAG, invite), listOf(net.minipod.android.core.InviteLink.JOIN_TAG, group)), "")
        return if (sendInRoom(rumor, listOf(inviter), signer)) Nip17.parse(rumor) else null
    }

    // ── Clips for Friends ──

    /**
     * A clip on its way to Friends. Kept until everyone has it, so trying again sends only to the
     * people it missed and nobody gets it twice.
     */
    class FriendsClip(var title: String, val mimeType: String, val durationSeconds: Int, val sender: String, friends: List<String>,
                      /** Nobody else gets it, whatever the friends list says. */ val onlyMe: Boolean = false) {
        val id: String = java.util.UUID.randomUUID().toString().lowercase()
        val createdAt = System.currentTimeMillis() / 1000L
        var friends = friends; private set
        internal var uploaded: Pair<Nip17.EncryptedFile, List<String>>? = null
        /** The key the file is stored with goes only in your own sealed copy, so any device of yours can
         *  delete the file. Friends are never given it. */
        internal var fileKey: ByteArray? = null
        var delivered: Set<String> = emptySet(); internal set
        val waiting: List<String> get() = friends.filter { it !in delivered }
        /** Someone taken off the list before they got the clip no longer gets it. */
        fun keepOnly(people: Set<String>) { friends = friends.filter { it in delivered || it in people } }
    }

    /**
     * Sends a clip to Friends as separate private notes, a few people at a time, then keeps one
     * copy for the user. Returns that copy; `clip.waiting` holds anyone it didn't reach. [audio] is
     * only read the first time: a phone short of space may have removed the recording since.
     */
    suspend fun sendToFriends(clip: FriendsClip, audio: suspend () -> ByteArray, signer: PrivateSigner, progress: (Int) -> Unit): Nip17.Message = coroutineScope {
        val me = signer.publicKeyHex
        if (clip.onlyMe || me != clip.sender || clip.friends.isEmpty()) throw SendError.NoRecipients
        val rumor = clipRumors(clip, audio, signer)
        for (few in clip.waiting.chunked(4)) {
            clip.delivered += few.map { person ->
                async {
                    val relays = deliveryRelays(person)
                    val wrap = runCatching { Nip59.giftWrap(rumor(person, listOf(Nip17.CLIP_TAG, clip.id)), person, signer) }.getOrNull()
                    person.takeIf { wrap != null && DirectRelay.publish(client, gson, wrap, relays).isNotEmpty() }
                }
            }.awaitAll().filterNotNull()
            progress(clip.delivered.size)
        }
        if (clip.delivered.isEmpty()) throw SendError.NotDelivered(clip.waiting)
        val mine = rumor(me, listOf(Nip17.CLIP_TAG, clip.id, clip.delivered.size.toString()))
        runCatching { Nip59.giftWrap(mine, me, signer) }.getOrNull()?.let { wrap ->
            net.minipod.android.core.push.PushNotifications.noteSent()
            DirectRelay.publish(client, gson, wrap, ensureOwnInbox(signer))
        }
        Nip17.parse(mine) ?: throw SendError.UploadFailed
    }

    /** Encrypts and uploads the clip once, then makes the private note for one person. */
    private suspend fun clipRumors(clip: FriendsClip, audio: suspend () -> ByteArray, signer: PrivateSigner): (String, List<String>) -> Rumor {
        val (file, urls) = clip.uploaded ?: run {
            val key = net.minipod.android.core.nostr.Secp256k1Keys.randomPrivkey()
            encryptAndUpload(audio(), signer, key).also { clip.uploaded = it; clip.fileKey = key }
        }
        val fileKey = listOfNotNull(clip.fileKey?.let { listOf(Nip17.FILE_KEY_TAG, net.minipod.android.core.nostr.nips.Nip19.bytesToHex(it)) })
        val title = if (clip.title.isEmpty()) emptyList() else listOf(listOf("title", clip.title))
        return { person, tag ->
            Nip17.voiceNoteRumor(clip.sender, listOf(person), urls[0], file, clip.mimeType, clip.durationSeconds,
                extraTags = listOf(tag) + title + (if (person == clip.sender) fileKey else emptyList()), createdAt = clip.createdAt, fallbackUrls = urls.drop(1))
        }
    }

    /**
     * Keeps a clip for this account alone: the same copy as above, with no friends counted. It's the
     * only copy, so unlike there it must be stored before this returns.
     */
    suspend fun keepForMe(clip: FriendsClip, audio: suspend () -> ByteArray, signer: PrivateSigner): Nip17.Message {
        val me = signer.publicKeyHex
        if (!clip.onlyMe || me != clip.sender) throw SendError.UploadFailed
        val mine = clipRumors(clip, audio, signer)(me, listOf(Nip17.CLIP_TAG, clip.id, "0"))
        val message = Nip17.parse(mine) ?: throw SendError.UploadFailed
        val wrap = Nip59.giftWrap(mine, me, signer)
        net.minipod.android.core.push.PushNotifications.noteSent()
        if (DirectRelay.publish(client, gson, wrap, ensureOwnInbox(signer)).isEmpty()) throw SendError.NotDelivered(listOf(me))
        return message
    }

    /**
     * Deletes your own clip: first a sealed note to yourself, so your other devices drop it too (until
     * a relay has that, nothing is deleted), then its file. Returns whether every stored copy is gone.
     */
    suspend fun deleteClip(message: Nip17.Message, signer: PrivateSigner): Boolean {
        val me = signer.publicKeyHex
        val clipId = message.clipId
        if (clipId == null || message.sender != me) throw SendError.UploadFailed
        val note = Rumor(me, Nip17.DELETE_KIND, listOf(listOf("p", me), listOf("e", message.id),
            listOf("k", Nip17.FILE_MESSAGE_KIND.toString()), listOf(Nip17.CLIP_TAG, clipId)), "")
        val wrap = Nip59.giftWrap(note, me, signer)
        net.minipod.android.core.push.PushNotifications.noteSent()
        if (DirectRelay.publish(client, gson, wrap, ensureOwnInbox(signer)).isEmpty()) throw SendError.NotDelivered(listOf(me))
        // Saved before clips kept this key: the file can't be deleted.
        val file = message.file ?: return false
        val urls = listOf(file.url) + file.fallbackUrls
        return uploader.deletePrivateNote(file.sha256 ?: return false, message.fileKey ?: return false, urls) >= urls.size
    }

    private fun aboutClip(message: Nip17.Message) = listOfNotNull(message.clipId?.let { listOf(Nip17.ABOUT_CLIP_TAG, it) })

    /** Wraps [rumor] once for each person and once for the user. Returns the people it didn't reach. */
    private suspend fun deliver(rumor: Rumor, others: List<String>, ownInbox: List<String>,
                                inboxes: Map<String, List<String>>, signer: PrivateSigner): List<String> = coroutineScope {
        val me = signer.publicKeyHex
        (others + me).map { person ->
            async {
                val relays = if (person == me) ownInbox else inboxes[person] ?: emptyList()
                val wrap = runCatching { Nip59.giftWrap(rumor, person, signer) }.getOrNull()
                if (wrap != null && person == me) net.minipod.android.core.push.PushNotifications.noteSent()
                person to (wrap != null && DirectRelay.publish(client, gson, wrap, relays).isNotEmpty())
            }
        }.awaitAll().filter { (person, ok) -> !ok && person != me }.map { it.first }
    }

    /** A heart on a private note: a kind 7 sent inside the same room, so only its people see it. */
    suspend fun sendReaction(message: Nip17.Message, content: String = "❤️", signer: PrivateSigner): Boolean {
        val me = signer.publicKeyHex
        val others = message.participants.filter { it != me }.sorted()
        val rumor = Rumor(me, NostrKind.REACTION,
            others.map { listOf("p", it) } + listOf(listOf("e", message.id), listOf("k", Nip17.FILE_MESSAGE_KIND.toString())) + aboutClip(message), content)
        return sendInRoom(rumor, others, signer)
    }

    /**
     * A zap on a private note, told only to the room: a kind 14 note with the amount and the paid
     * invoice. The payment went straight from the wallet to the person; no zap receipt is
     * published, so nobody outside the chat learns who paid whom.
     */
    suspend fun sendZapNote(message: Nip17.Message, sats: Long, invoice: String, signer: PrivateSigner): Rumor? {
        val me = signer.publicKeyHex
        val others = message.participants.filter { it != me }.sorted()
        val tags = others.map { listOf("p", it) } +
            listOf(listOf("e", message.id), listOf(Nip17.ZAP_TAG, sats.toString()), listOf("bolt11", invoice)) +
            listOfNotNull(message.groupId?.let { listOf(Nip17.GROUP_TAG, it) }, message.subject?.let { listOf("subject", it) }) + aboutClip(message)
        val rumor = Rumor(me, Nip17.CHAT_MESSAGE_KIND, tags, "⚡ Zapped $sats sats")
        return if (sendInRoom(rumor, others, signer)) rumor else null
    }

    /** Sends a small note to everyone in the room, and a copy to the sender's own inbox. */
    private suspend fun sendInRoom(rumor: Rumor, others: List<String>, signer: PrivateSigner): Boolean {
        val inboxes = others.associateWith { deliveryRelays(it) }
        val reachable = others.filter { !inboxes[it].isNullOrEmpty() }
        if (reachable.isEmpty()) return false
        val failed = deliver(rumor, reachable, ensureOwnInbox(signer), inboxes, signer)
        return failed.size < reachable.size
    }

    // ── Reading ──

    /**
     * Everything waiting in the user's inbox, opened and checked: messages (14/15) and reactions
     * (7). Wraps carry blurred times up to two days back, so the search starts two days early.
     * [arrived] gets the notes of each relay as it answers, without waiting for the slowest one.
     * Null when no relay answered, so the caller asks for the same period again.
     */
    suspend fun fetchRumors(since: Long? = null, signer: PrivateSigner, arrived: (List<Rumor>) -> Unit = {}): List<Rumor>? = coroutineScope {
        val me = signer.publicKeyHex
        val relays = ensureOwnInbox(signer)
        val filter = NostrFilter(kinds = listOf(Nip59.GIFT_WRAP_KIND), limit = 500, p = listOf(me),
            since = since?.let { it - 2 * 24 * 60 * 60 })
        val batches = Channel<List<NostrEvent>>(Channel.UNLIMITED)
        val everything = async {
            try {
                DirectRelay.queryIfAnswered(client, gson, listOf(filter), relays, authAs = signer) { batches.trySend(it) }
                    ?.also { batches.trySend(it) }
            } finally { batches.close() }
        }
        if (openedFor != me) { openedFor = me; openedWraps.clear() }
        val opened = mutableSetOf<String>()
        var noAnswer = 0   // requests in a row a signer elsewhere left unanswered
        var unopened = 0   // notes the signer didn't open: the check isn't complete until it has
        val rumors = mutableMapOf<String, Rumor>()
        for (batch in batches) {
            val new = mutableListOf<Rumor>()
            for (wrap in batch) {
                if (!opened.add(wrap.id) || wrap.tags.none { it.size > 1 && it[0] == "p" && it[1] == me }) continue
                if (wrap.id !in openedWraps) {
                    if (noAnswer >= 2) { unopened++; continue }
                    val found = try { Nip59.unwrap(wrap, signer).also { noAnswer = 0 } }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        // Asking for every other note as well would only wait as long each time.
                        catch (e: Nip46Client.SignerAway) { noAnswer++; unopened++; continue }
                        // Amber not allowed to open notes in the background: the same, not "nothing there".
                        catch (e: net.minipod.android.core.auth.AmberSigner.NoAnswer) { noAnswer++; unopened++; continue }
                        catch (e: Exception) { null }
                    if (openedFor == me) openedWraps[wrap.id] = found?.takeIf { it.pubkey == me || me in it.values("p") }
                }
                val rumor = openedWraps[wrap.id] ?: continue
                if (rumors.put(rumor.id, rumor) == null) new += rumor
            }
            if (new.isNotEmpty()) arrived(new)
        }
        // Null when the signer app didn't answer too: the notes left unopened are asked for again.
        if (everything.await() == null || unopened > 0) null else rumors.values.toList()
    }

    /**
     * Gift wraps already opened since the app started, for one account. Wraps carry blurred times,
     * so each check gets the last two days again; opening them again would cost battery, and with
     * a signer app two round trips each. Null: not for us, or not readable. Memory only.
     */
    private val openedWraps = java.util.Collections.synchronizedMap(HashMap<String, Rumor?>())
    @Volatile private var openedFor = ""

    /** Wraps the alert check has opened since the app started, so each is opened once. */
    private val openedForAlert = mutableSetOf<String>()

    /**
     * For an alert: the notes now in the user's inbox that this hasn't returned before. Only reads
     * (it never publishes an inbox list), from [inbox] and the default relays, the same ones the
     * watcher looks at.
     */
    suspend fun newForAlert(inbox: List<String>, signer: PrivateSigner): List<Rumor> {
        val me = signer.publicKeyHex
        val filter = NostrFilter(kinds = listOf(Nip59.GIFT_WRAP_KIND), limit = 500, p = listOf(me), since = now - 2 * 24 * 60 * 60 - 3600)
        val wraps = DirectRelay.query(client, gson, listOf(filter), (inbox + DEFAULT_INBOX_RELAYS).distinct(), timeoutMs = 4_000, authAs = signer)
        val rumors = mutableMapOf<String, Rumor>()
        for (wrap in wraps) {
            kotlinx.coroutines.yield()   // stop in time when the phone is slow
            if (wrap.tags.none { it.size > 1 && it[0] == "p" && it[1] == me }) continue
            if (synchronized(openedForAlert) { !openedForAlert.add(wrap.id) }) continue
            val rumor = runCatching { Nip59.unwrap(wrap, signer) }.getOrNull() ?: continue
            if (rumor.pubkey != me && me !in rumor.values("p")) continue
            rumors[rumor.id] = rumor
        }
        return rumors.values.toList()
    }

    /** The user's most recent old NIP-04 messages, so chats from before NIP-17 survive. */
    suspend fun fetchAllLegacyMessages(signer: PrivateSigner, limit: Int = 60): List<Nip17.Message> {
        val me = signer.publicKeyHex
        val events = relayPool.query(listOf(
            NostrFilter(authors = listOf(me), kinds = listOf(4), limit = limit),
            NostrFilter(kinds = listOf(4), limit = limit, p = listOf(me))
        ))
        val out = mutableListOf<Nip17.Message>()
        for (event in events.sortedByDescending { it.created_at }.take(limit)) {
            val other = if (event.pubkey == me) event.tags.firstOrNull { it.size > 1 && it[0] == "p" }?.get(1) ?: "" else event.pubkey
            if (event.kind != 4 || other.length != 64 || other == me) continue
            if (event.pubkey != me && event.tags.none { it.size > 1 && it[0] == "p" && it[1] == me }) continue
            val text = runCatching { signer.nip04Decrypt(event.content, other) }.getOrNull() ?: continue
            out += Nip17.Message(event.id, event.pubkey, setOf(me, other), event.created_at, text, null, null, null, Nip17.Transport.NIP04)
        }
        return out
    }

    // ── Voice note files ──

    /** Downloads and decrypts a voice note. Only on play: fetching shows the file server the user's address. */
    suspend fun loadVoiceNote(file: Nip17.FileReference): ByteArray = withContext(Dispatchers.IO) {
        var lastError: Throwable = Nip17.FileError("The voice note's key is missing or broken")
        for (address in listOf(file.url) + file.fallbackUrls) {
            val url = URLSafety.publicHttps(address) ?: continue
            try {
                val bytes = download.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw Nip17.FileError("The voice note couldn't be downloaded")
                    r.body?.bytesUpTo(LARGEST_VOICE_NOTE) ?: throw Nip17.FileError("The voice note couldn't be downloaded")
                }
                return@withContext Nip17.decryptFile(bytes, file.keyHex, file.nonceHex, file.sha256)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { lastError = e }
            catch (e: OutOfMemoryError) { lastError = Nip17.FileError("The voice note is too big for this phone") }
        }
        throw lastError
    }

    /** Gives up on a server that doesn't answer, so the note's other copy can be tried. */
    private val download by lazy {
        client.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            // A server may send the app elsewhere; each hop is checked again, so only public HTTPS addresses.
            .addNetworkInterceptor { chain ->
                val url = chain.request().url.toString()
                if (!net.minipod.android.core.nostr.URLSafety.isPublicHttps(url)) throw java.io.IOException("Not a public address")
                chain.proceed(chain.request())
            }
            .build()
    }
}
