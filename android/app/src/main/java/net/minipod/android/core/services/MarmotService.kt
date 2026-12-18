package net.minipod.android.core.services

import android.content.Context
import com.google.gson.Gson
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.marmotDeploymentNeutral
import dev.ipf.marmotkit.parseMediaImetaTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.DirectRelay
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.PrivateSigner
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.nostr.nips.Nip19
import okhttp3.OkHttpClient
import java.io.File

/**
 * Marmot (MLS over Nostr, the protocol White Noise uses), running behind the normal Chats.
 * Nothing here has its own screen: chats and notes come out as [Nip17.Message]s with
 * `via = MARMOT`, so the Chats page shows them like any other, and the store decides per
 * person which way a note goes.
 *
 * The account is the user's own MiniPod key, through an external signer: MarmotKit asks MiniPod
 * to sign and encrypt, so it never holds the secret key. Its group keys and chat history stay in
 * this app's private folder. Telemetry and White Noise's own services are never configured.
 */
class MarmotService(
    private val context: Context,
    private val client: OkHttpClient,
    private val gson: Gson
) {
    companion object {
        /** Where MarmotKit publishes (relay.damus.io left out: some home broadband blocks it), plus
         *  White Noise's two relays, which take big messages (up to 4 MB), so large groups still work. */
        val DEFAULT_RELAYS = listOf("wss://nos.lol", "wss://relay.primal.net", "wss://relay.ditto.pub",
            "wss://relay.eu.whitenoise.chat", "wss://relay.us.whitenoise.chat")
        val BOOTSTRAP_RELAYS = listOf("wss://purplepag.es", "wss://nos.lol", "wss://relay.primal.net")
        /** Where join keys (kind 30443) are looked for: the usual relays plus White Noise's own. */
        val JOIN_KEY_RELAYS = listOf("wss://nos.lol", "wss://relay.primal.net", "wss://relay.ditto.pub", "wss://purplepag.es",
            "wss://relay.eu.whitenoise.chat", "wss://relay.us.whitenoise.chat")
        const val JOIN_KEY_KIND = 30443
        /** The older join key kind, still published by some apps. */
        const val OLD_JOIN_KEY_KIND = 443
        private const val CHAT_KIND = 9uL
        private const val REACTION_KIND = 7uL
        /** Marmot group ids, as the store keys them. */
        const val GROUP_PREFIX = "mls:"
    }

    /** A chat as MarmotKit has it: who's in it and its notes, oldest first. */
    class Chat(val groupIdHex: String, val direct: Boolean, val name: String, val members: Set<String>,
               val messages: List<Nip17.Message>, val reactions: List<Reaction>)
    /** A reaction (kind 7) inside a Marmot chat. */
    class Reaction(val id: String, val sender: String, val target: String, val content: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    @Volatile private var marmot: Marmot? = null
    @Volatile var accountHex: String? = null; private set
    @Volatile private var signer: PrivateSigner? = null
    /** Set once the account is logged in and running. */
    val isReady get() = marmot != null && accountHex != null

    /** Called (off the main thread) when MarmotKit has something new: a note, an invite, a member. */
    var onChange: (() -> Unit)? = null

    /** Voice note files by message id, for playing. */
    private val media = java.util.concurrent.ConcurrentHashMap<String, Pair<String, MediaAttachmentReferenceFfi>>()
    /** Direct chats by the other person's key. */
    private val directByPeer = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Which chat each note is in, for hearts. */
    private val groupOfMessage = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val joinKeyCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()
    /** Chats a stranger invited the user to, not joined yet. */
    private val waiting: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var watching = false

    private val root get() = File(context.filesDir, "marmot")
    /** Here while everything is being deleted, so a deletion cut short is finished at the next launch. */
    private val deleting get() = File(context.filesDir, "marmot.deleting")

    init { if (deleting.exists() && (!root.exists() || root.deleteRecursively())) deleting.delete() }

    private fun notRunning() = if (net.minipod.android.core.network.TorProxy.isOn) "Group chats are paused while Tor is on" else "Marmot isn't running"

    private fun runtime(): Marmot = marmot ?: synchronized(this) {
        marmot ?: run {
            MarmotAndroid.initialize(context)
            // Only relays and two file servers: no White Noise ranking, moderation or telemetry.
            val deployment = marmotDeploymentNeutral().copy(
                discoveryIndexerRelays = BOOTSTRAP_RELAYS,
                newGroupMediaEndpoints = listOf("https://blossom.ditto.pub", "https://nostr.download"),
                keychainService = "net.minipod.marmot",
            )
            root.mkdirs()
            Marmot(root.absolutePath, DEFAULT_RELAYS, deployment).also { marmot = it }
        }
    }
    private var started = false

    /**
     * Logs the user's key in (the first time) or hands MarmotKit the signer again (each launch).
     * [inbox] is the user's private-notes inbox (kind 10050), passed so MarmotKit keeps the same
     * list rather than publishing its own over it. Slow the first time; safe to call often.
     */
    suspend fun connect(signer: PrivateSigner, inbox: List<String>) = lock.withLock {
        withContext(Dispatchers.IO) {
            val me = signer.publicKeyHex
            if (accountHex == me && this@MarmotService.signer === signer) return@withContext
            // MarmotKit opens its own connections, which can't go through Tor: paused while it's on.
            if (net.minipod.android.core.network.TorProxy.isOn) return@withContext
            MLog.i("[Marmot] connecting %s", me.take(8))
            val m = runtime()
            if (!started) { m.start(); started = true }
            val adapter = SignerAdapter(signer, gson)
            val existing = m.listAccounts().firstOrNull { it.accountIdHex == me }
            if (existing != null) {
                m.registerExternalSigner(existing.accountIdHex, adapter)
                MLog.i("[Marmot] signer registered for %s", me.take(8))
            } else {
                // Other accounts on this phone (a previous sign-in) are left alone but not used.
                val summary = m.loginExternalSigner(me, adapter, DEFAULT_RELAYS, BOOTSTRAP_RELAYS, inbox)
                MLog.i("[Marmot] logged in %s (external=%s)", summary.accountIdHex.take(8), summary.externalSigning)
            }
            this@MarmotService.signer = signer
            accountHex = me
            directByPeer.clear(); media.clear(); waiting.clear()
            watch(m)
        }
    }

    private fun watch(m: Marmot) {
        if (watching) return
        watching = true
        scope.launch {
            try {
                val events = m.subscribeEvents()
                var last = 0L
                while (true) {
                    val event = events.next() ?: break
                    val name = event::class.simpleName ?: ""
                    if (name.startsWith("RelayHealth")) continue
                    // Many events come in bursts; one refresh for each half second is enough.
                    val now = System.currentTimeMillis()
                    if (now - last < 500) continue
                    last = now
                    onChange?.invoke()
                }
            } catch (e: Throwable) {
                MLog.w(e, "[Marmot] event stream stopped")
            } finally {
                watching = false
            }
        }
        // MarmotKit's own sync runs in the background; this only makes sure the list is read
        // again now and then even if no event came.
        scope.launch { while (watching) { delay(15_000); if (isReady) onChange?.invoke() } }
    }

    /**
     * Every chat the user is in, with its notes. Invites from [known] people, and to groups in
     * [joined], are accepted here. A stranger's waits in Requests and isn't answered until the user
     * says yes; [blocked] people's are declined.
     */
    suspend fun chats(blocked: Set<String>, known: Set<String>, joined: Set<String>): List<Chat> = withContext(Dispatchers.IO) {
        val m = marmot ?: return@withContext emptyList()
        val acc = accountHex ?: return@withContext emptyList()
        val rows = runCatching { m.chatList(acc, false) }.getOrElse { MLog.w(it, "[Marmot] chat list"); return@withContext emptyList() }
        val out = mutableListOf<Chat>()
        for (row in rows) {
            val gid = row.groupIdHex
            if (row.selfMembership != SelfMembershipFfi.MEMBER) continue
            val members = runCatching { m.groupMembers(acc, gid) }.getOrDefault(emptyList())
                .map { hex(it.memberIdHex) }.filter { it.length == 64 }.toSet() + acc
            var invitedBy: String? = null
            if (row.pendingConfirmation) {
                val others = members - acc
                val welcomer = runCatching { m.groupDetails(acc, gid).group.welcomerAccountIdHex }.getOrNull()?.let(::hex)
                val inviter = welcomer ?: others.singleOrNull()
                if (inviter in blocked || (others.isNotEmpty() && others.all { it in blocked })) {
                    runCatching { m.declineGroupInvite(acc, gid) }
                    continue
                }
                waiting += gid
                if (gid in joined || inviter in known) join(m, acc, gid)
                if (gid in waiting) invitedBy = inviter ?: others.minOrNull()
            }
            val direct = row.conversationKind == ChatConversationKindFfi.DIRECT ||
                (row.conversationKind == ChatConversationKindFfi.UNKNOWN && members.size == 2 && row.groupName.isBlank())
            if (direct) (members - acc).firstOrNull()?.let { directByPeer[it] = gid }
            val records = runCatching { m.messages(acc, gid, 300u, listOf(CHAT_KIND, REACTION_KIND)) }.getOrDefault(emptyList())
                .filter { !it.invalidated }
            val notes = records.filter { it.kind == CHAT_KIND }
                .mapNotNull { toMessage(it, members, direct, row.groupName.ifBlank { row.title }) }
                .sortedBy { it.createdAt } +
                listOfNotNull(invitedBy?.let { invitation(row, it, members, direct, row.groupName.ifBlank { row.title }) })
            notes.forEach { groupOfMessage[it.id] = gid }
            val reactions = records.filter { it.kind == REACTION_KIND }.mapNotNull { r ->
                val target = r.tags.lastOrNull { it.values.firstOrNull() == "e" }?.values?.getOrNull(1) ?: return@mapNotNull null
                Reaction(r.messageIdHex, hex(r.sender), target, r.plaintext)
            }
            out += Chat(gid, direct, row.groupName.ifBlank { row.title }, members, notes, reactions)
        }
        MLog.i("[Marmot] %d chats, %d notes", out.size, out.sumOf { it.messages.size })
        out
    }

    /** The line that stands for an invite not accepted yet, so it shows in Requests without any notes. */
    private fun invitation(row: ChatListRowFfi, inviter: String, members: Set<String>, direct: Boolean, name: String): Nip17.Message {
        val at = row.conversationCreatedAt.toLong().let { if (it > 100_000_000_000L) it / 1000 else it }
        return Nip17.Message(
            id = "invite:" + row.groupIdHex, sender = inviter, participants = members + inviter,
            createdAt = minOf(at, System.currentTimeMillis() / 1000), text = "Invited you to a private chat", file = null,
            subject = if (direct) null else name.ifBlank { null }, replyTo = null, via = Nip17.Transport.MARMOT,
            groupId = if (direct) null else GROUP_PREFIX + row.groupIdHex
        )
    }

    /** Says yes to a waiting invite; writing to the chat does too. */
    private suspend fun join(m: Marmot, acc: String, gid: String) {
        if (gid !in waiting) return
        runCatching { m.acceptGroupInvite(acc, gid) }.onFailure { MLog.w(it, "[Marmot] accept") }
            .onSuccess { waiting -= gid; MLog.i("[Marmot] joined %s", gid.take(8)) }
    }

    private fun toMessage(r: AppMessageRecordFfi, members: Set<String>, direct: Boolean, name: String): Nip17.Message? {
        val sender = hex(r.sender).takeIf { it.length == 64 } ?: return null
        val refs = r.tags.filter { it.values.firstOrNull() == "imeta" }.mapNotNull {
            runCatching { parseMediaImetaTag(it, r.sourceEpoch ?: 0u) }.getOrNull()
        }
        val audio = refs.firstOrNull { it.mediaType.startsWith("audio/") } ?: refs.firstOrNull()
        val seconds = r.tags.firstOrNull { it.values.firstOrNull() == "duration" }?.values?.getOrNull(1)?.toIntOrNull()
        val file = audio?.let { ref ->
            media[r.messageIdHex] = r.groupIdHex to ref
            Nip17.FileReference(ref.locators.firstOrNull { it.value.startsWith("https://") }?.value ?: "", ref.mediaType,
                "", ref.nonceHex, ref.ciphertextSha256, seconds)
        }
        val text = r.plaintext.trim().ifEmpty { null }
        if (file == null && text == null) return null
        val at = r.recordedAt.toLong().let { if (it > 100_000_000_000L) it / 1000 else it }
        return Nip17.Message(
            id = r.messageIdHex,
            sender = sender,
            participants = members + sender,
            createdAt = at,
            text = if (file != null) null else text,
            file = file,
            subject = if (direct) null else name.ifBlank { null },
            replyTo = null,
            via = Nip17.Transport.MARMOT,
            groupId = if (direct) null else GROUP_PREFIX + r.groupIdHex
        )
    }

    // ── Choosing the way ──

    /** Whether [pubkey] can be reached with Marmot: they publish a join key (kind 30443). */
    suspend fun hasJoinKey(pubkey: String): Boolean {
        // With Tor on, new chats use private notes (which go through Tor) instead of Marmot.
        if (net.minipod.android.core.network.TorProxy.isOn) return false
        joinKeyCache[pubkey]?.let { (yes, at) -> if (System.currentTimeMillis() - at < 30 * 60_000) return yes }
        val found = DirectRelay.query(client, gson,
            listOf(NostrFilter(authors = listOf(pubkey), kinds = listOf(JOIN_KEY_KIND, OLD_JOIN_KEY_KIND), limit = 2)),
            JOIN_KEY_RELAYS, timeoutMs = 5_000)
        val yes = found.any { it.pubkey == pubkey }
        MLog.i("[Marmot] join key for %s: %s", pubkey.take(8), yes)
        joinKeyCache[pubkey] = yes to System.currentTimeMillis()
        return yes
    }

    suspend fun everyoneHasJoinKey(people: List<String>): Boolean = coroutineScope {
        people.isNotEmpty() && people.map { async { hasJoinKey(it) } }.awaitAll().all { it }
    }

    /** The direct Marmot chat with [peer], when there is one. */
    fun directChat(peer: String): String? = directByPeer[peer]

    // ── Sending ──

    /** Opens a direct chat (MarmotKit sends the invite), or returns the one already open. */
    suspend fun startDirect(peer: String): String = withContext(Dispatchers.IO) {
        directByPeer[peer]?.let { return@withContext it }
        val m = marmot ?: error(notRunning())
        val acc = accountHex ?: error(notRunning())
        m.existingDirectConversation(acc, peer)?.takeIf { it.reusable }?.groupIdHex?.let { directByPeer[peer] = it; return@withContext it }
        m.startDirectConversation(acc, peer).also { directByPeer[peer] = it }
    }

    /** Makes a group with these people; returns its id. Fails when nobody could be added. */
    suspend fun createGroup(name: String, people: List<String>): String = withContext(Dispatchers.IO) {
        val m = marmot ?: error(notRunning())
        val acc = accountHex ?: error(notRunning())
        val result = m.createGroup(acc, name, people, null)
        result.memberOutcomes.forEach { MLog.i("[Marmot] group member %s %s", it.accountIdHex.take(8), it.status) }
        result.groupIdHex ?: throw PrivateMessageService.SendError.NotDelivered(people)
    }

    /** Sends a voice note into a Marmot chat. Returns the new note's id. */
    suspend fun sendVoiceNote(groupIdHex: String, audio: ByteArray, mimeType: String, seconds: Int?): String? = withContext(Dispatchers.IO) {
        val m = marmot ?: error(notRunning())
        val acc = accountHex ?: error(notRunning())
        join(m, acc, groupIdHex)
        val ext = if (mimeType.contains("mp4") || mimeType.contains("m4a")) "m4a" else mimeType.substringAfter('/')
        val request = MediaUploadRequestFfi(
            attachments = listOf(MediaUploadAttachmentRequestFfi("voice-note.$ext", mimeType, audio, null, null)),
            caption = null,
            send = true,
            blossomServer = null,
            messageTags = listOfNotNull(seconds?.let { listOf("duration", it.toString()) }),
        )
        val result = m.uploadMedia(acc, groupIdHex, request)
        val sent = result.sent
        if (sent == null || sent.published == 0u) throw PrivateMessageService.SendError.NotDelivered(emptyList())
        sent.messageIds.firstOrNull()
    }

    /** A heart on a Marmot note. */
    suspend fun react(messageId: String, emoji: String): Boolean = withContext(Dispatchers.IO) {
        val m = marmot ?: return@withContext false
        val acc = accountHex ?: return@withContext false
        val gid = groupOfMessage[messageId] ?: return@withContext false
        join(m, acc, gid)
        runCatching { m.reactToMessage(acc, gid, messageId, emoji).published > 0u }.getOrDefault(false)
    }

    /** Takes a reaction back (deletes it for everyone in the chat). */
    suspend fun unreact(reactionId: String, onMessage: String): Boolean = withContext(Dispatchers.IO) {
        val m = marmot ?: return@withContext false
        val acc = accountHex ?: return@withContext false
        val gid = groupOfMessage[onMessage] ?: return@withContext false
        runCatching { m.deleteMessage(acc, gid, reactionId).published > 0u }.getOrDefault(false)
    }

    /** Adds people to a Marmot group (MarmotKit sends their invites). */
    suspend fun invite(groupIdHex: String, people: List<String>): Boolean = withContext(Dispatchers.IO) {
        val m = marmot ?: return@withContext false
        val acc = accountHex ?: return@withContext false
        join(m, acc, groupIdHex)
        runCatching { m.inviteMembers(acc, groupIdHex, people); true }.onFailure { MLog.w(it, "[Marmot] invite") }.getOrDefault(false)
    }

    /** Leaves a Marmot group, so its other people see you went. An invite never accepted is declined. */
    suspend fun leave(groupIdHex: String) = withContext(Dispatchers.IO) {
        val m = marmot ?: return@withContext
        val acc = accountHex ?: return@withContext
        if (waiting.remove(groupIdHex)) {
            runCatching { m.declineGroupInvite(acc, groupIdHex) }.onFailure { MLog.w(it, "[Marmot] decline") }
            return@withContext
        }
        runCatching { m.leaveGroup(acc, groupIdHex) }.onFailure { MLog.w(it, "[Marmot] leave") }
    }

    /** Plays a note: downloads and decrypts it. Only on play, as with NIP-17 notes. */
    suspend fun download(messageId: String): ByteArray = withContext(Dispatchers.IO) {
        val m = marmot ?: error(notRunning())
        val acc = accountHex ?: error(notRunning())
        val (gid, ref) = media[messageId] ?: throw Nip17.FileError("The voice note couldn't be found")
        m.downloadMedia(acc, gid, ref).plaintext
    }

    /** Deletes one account's Marmot chats and keys from this phone. True when they're gone. */
    suspend fun forget(pubkey: String): Boolean = withContext(Dispatchers.IO) {
        if (accountHex == pubkey) stopUsing()
        if (!root.exists()) return@withContext true
        runCatching {
            val m = runtime()
            val accounts = m.listAccounts()
            when {
                accounts.none { it.accountIdHex == pubkey } -> Unit
                // The only account here: everything goes, which also clears what removing one would leave.
                accounts.size == 1 -> check(forgetAll())
                else -> m.removeAccount(pubkey)
            }
        }.onFailure { MLog.w(it, "[Marmot] remove") }.isSuccess
    }

    /** Deletes every account's Marmot chats, files and keys from this phone. True when they're gone. */
    suspend fun forgetAll(): Boolean = withContext(Dispatchers.IO) {
        stopUsing()
        joinKeyCache.clear()
        if (!root.exists()) return@withContext true
        runCatching { deleting.createNewFile() }
        lock.withLock {
            var keysGone = true
            runCatching {
                val m = runtime()
                // Each account's keys sit in Android's key store, so they're removed one by one first.
                m.listAccounts().forEach { a -> runCatching { m.removeAccount(a.accountIdHex) }.onFailure { keysGone = false; MLog.w(it, "[Marmot] remove") } }
                // Closed before the folder goes, so nothing is written back.
                m.shutdownAndClose()
            }.onFailure { keysGone = false; MLog.w(it, "[Marmot] close") }
            marmot = null; started = false
            // The chats themselves always go; a key the key store wouldn't let go of is reported.
            root.deleteRecursively().also { if (it) deleting.delete() } && keysGone
        }
    }

    private fun stopUsing() {
        accountHex = null; signer = null
        directByPeer.clear(); media.clear(); groupOfMessage.clear(); waiting.clear()
    }

    private fun hex(key: String): String = if (key.startsWith("npub1"))
        runCatching { Nip19.bytesToHex(Nip19.decode(key).second) }.getOrDefault("") else key.lowercase()

    /**
     * MarmotKit's signer, backed by MiniPod's. MarmotKit calls it on its own threads and waits,
     * so the suspend calls are run to the end here.
     */
    private class SignerAdapter(private val signer: PrivateSigner, private val gson: Gson) : ExternalAccountSignerFfi {
        override fun publicKey(): String = signer.publicKeyHex

        override fun signEvent(unsignedEventJson: String): String {
            val u = gson.fromJson(unsignedEventJson, UnsignedEvent::class.java)
            val event = UnsignedEvent(signer.publicKeyHex, u.created_at, u.kind, u.tags ?: emptyList(), u.content ?: "")
            return gson.toJson(runBlocking(Dispatchers.IO) { signer.sign(event) })
        }

        override fun nip04Encrypt(publicKey: String, content: String): String =
            throw UnsupportedOperationException("MiniPod doesn't send NIP-04")

        override fun nip04Decrypt(publicKey: String, encryptedContent: String): String =
            runBlocking(Dispatchers.IO) { signer.nip04Decrypt(encryptedContent, publicKey) }

        override fun nip44Encrypt(publicKey: String, content: String): String =
            runBlocking(Dispatchers.IO) { signer.nip44Encrypt(content, publicKey) }

        override fun nip44Decrypt(publicKey: String, payload: String): String =
            runBlocking(Dispatchers.IO) { signer.nip44Decrypt(payload, publicKey) }
    }
}

/** Marmot's log lines, kept in test builds too (tag MiniPodMarmot): never message content. */
private object MLog {
    fun i(format: String, vararg args: Any?) { android.util.Log.i("MiniPodMarmot", format.format(*args)) }
    fun w(e: Throwable, format: String, vararg args: Any?) { android.util.Log.w("MiniPodMarmot", format.format(*args) + ": " + e) }
}
