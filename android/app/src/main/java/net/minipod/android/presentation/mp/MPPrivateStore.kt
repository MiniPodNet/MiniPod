package net.minipod.android.presentation.mp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.gson.Gson
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.NostrName
import net.minipod.android.core.nostr.PrivateSigner
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.nostr.nips.Nip19
import net.minipod.android.core.nostr.nips.Rumor
import net.minipod.android.core.services.MarmotService
import net.minipod.android.core.services.PrivateMessageService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.domain.models.UserProfile
import java.io.File
import java.util.UUID

/**
 * Private chats and groups (NIP-17), as the user sees them. Mirrors iOS PrivateChatStore.swift
 * and PrivateGroups.swift. What stays on this phone only: who you accepted, what you saved, what
 * you've heard, group changes waiting for the next note, and the "only people I follow" choice.
 * Nothing here is published.
 */
class PrivateChatStore(
    private val context: Context,
    val service: PrivateMessageService,
    private val profileService: ProfileService,
    private val gson: Gson,
    /** Marmot (White Noise) chats, behind the same screens. */
    val marmot: MarmotService
) {
    data class Conversation(val peer: String, val messages: List<Nip17.Message>) { // newest first
        val latest: Nip17.Message get() = messages[0]
    }

    data class LocalGroup(var name: String, var members: List<String>, var updatedAt: Long)

    data class Group(
        val id: String,
        val name: String,
        val members: Set<String>,          // the user included
        val messages: List<Nip17.Message>, // newest first
        val lines: List<Line>,
        val creator: String
    ) {
        data class Line(val text: String, val createdAt: Long, val beforeMessageId: String)
        val latest: Nip17.Message? get() = messages.firstOrNull()
        val lastActivity: Long get() = latest?.createdAt ?: 0
    }

    var messages by mutableStateOf<List<Nip17.Message>>(emptyList()); private set
    var hearts by mutableStateOf<Map<String, Set<String>>>(emptyMap()); private set
    /** Zaps inside chats, by zap note id (so our own copy coming back isn't counted twice). */
    var chatZaps by mutableStateOf<Map<String, Nip17.ChatZap>>(emptyMap()); private set
    var profiles by mutableStateOf<Map<String, UserProfile>>(emptyMap()); private set
    var isLoading by mutableStateOf(false); private set
    /** The inbox was read at least once, so an empty list really means no chats. */
    var hasChecked by mutableStateOf(false); private set
    /** No relay answered the last check. */
    var couldNotCheck by mutableStateOf(false); private set
    /** Someone asked for a check (a tapped alert) while one was still running. */
    private var refreshAgain = false
    var accepted by mutableStateOf<Set<String>>(emptySet()); private set
    var saved by mutableStateOf<Set<String>>(emptySet()); private set
    var heard by mutableStateOf<Set<String>>(emptySet()); private set
    private var onlyFollowState by mutableStateOf(false)
    var onlyPeopleIFollow: Boolean
        get() = onlyFollowState
        set(value) { onlyFollowState = value; persist() }
    var localGroups by mutableStateOf<Map<String, LocalGroup>>(emptyMap()); private set
    var acceptedGroups by mutableStateOf<Set<String>>(emptySet()); private set
    var leftGroups by mutableStateOf<Set<String>>(emptySet()); private set
    var mutedGroups by mutableStateOf<Set<String>>(emptySet()); private set
    /** Private chats muted on this phone: no unheard count, and no alert. */
    var mutedPeers by mutableStateOf<Set<String>>(emptySet()); private set

    /**
     * People whose Friends clips play in Follow: those you follow or chose as friends. A clip from
     * anyone else waits in Requests like any other note.
     */
    var friendsAndFollows by mutableStateOf<Set<String>>(emptySet())
    /** People the user blocked: their invites to private chats are turned down. */
    var blockedPeople: Set<String> = emptySet()

    var myPubkey = ""; private set
    /** MiniPod groups that went out as Marmot groups: Marmot group id -> MiniPod group id. */
    private var marmotGroups by mutableStateOf<Map<String, String>>(emptyMap())
    /** The account Marmot was last started for. */
    private var marmotFor = ""
    private val marmotScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    /** Our own hearts on Marmot notes: note id -> the reaction's id, so it can be taken back. */
    private var myMarmotHearts = emptyMap<String, String>()
    private var lastFetch: Long? = null
    private var lastRefresh = 0L
    private val now get() = System.currentTimeMillis() / 1000L
    private val prefs = context.getSharedPreferences("minipod.private", Context.MODE_PRIVATE)
    val invites = net.minipod.android.core.InviteBook(context, gson)
    /** Requests to join your groups (from links you made) you said "Not now" to or answered. */
    var doneJoins by mutableStateOf<Set<String>>(emptySet()); private set
    /** The newest note from someone new, or invite to a group, that was there when Chats was last opened. */
    private var newPeopleSeenAt by mutableStateOf(0L)
    /** Groups you asked to join from someone's link, by the link's group reference. */
    data class Asked(val name: String, val from: String, val at: Long)
    var asked by mutableStateOf<Map<String, Asked>>(emptyMap()); private set
    /** Voice notes from invite links, kept only on this phone (the inbox never has them). */
    data class LinkNote(val id: String, val from: String, val to: String, val at: Long, val note: net.minipod.android.core.InviteLink.Note)
    private var linkNotes = emptyList<LinkNote>()
    /** Your clips you deleted, by clip id: relays may still have the sealed note. */
    private var deletedClips = emptySet<String>()

    fun configure(pubkey: String) {
        if (pubkey == myPubkey) return
        myPubkey = pubkey
        messages = emptyList(); hearts = emptyMap(); chatZaps = emptyMap(); lastFetch = null; lastRefresh = 0L
        hasChecked = false; couldNotCheck = false; myMarmotHearts = emptyMap(); marmotFor = ""
        load()
        tidyLinks()
    }

    // ── Chats ──

    fun conversations(blocked: Set<String>): List<Conversation> =
        messages.filter { it.join == null && !it.joined && !isFriendsClip(it) && it.participants.size == 2 && it.groupId == null && myPubkey in it.participants }
            .groupBy { m -> m.participants.firstOrNull { it != myPubkey } ?: "" }
            .filter { (peer, _) -> peer.isNotEmpty() && peer !in blocked }
            .map { (peer, list) -> Conversation(peer, list.sortedByDescending { it.createdAt }) }
            .sortedByDescending { it.latest.createdAt }

    fun isRequest(c: Conversation, follows: Set<String>) =
        c.peer !in follows && c.peer !in friendsAndFollows && c.peer !in accepted && c.messages.none { it.sender == myPubkey }

    fun chats(follows: Set<String>, blocked: Set<String>) = conversations(blocked).filter { !isRequest(it, follows) }

    fun requests(follows: Set<String>, blocked: Set<String>) =
        if (onlyPeopleIFollow) emptyList() else conversations(blocked).filter { isRequest(it, follows) }

    /** Notes from people you don't follow and invites to groups that came since Chats was last opened,
     *  for the dot on Chats: someone new here follows nobody yet, so a friend's first note lands there. */
    fun newPeopleCount(follows: Set<String>, blocked: Set<String>) = newPeopleTimes(follows, blocked).count { it > newPeopleSeenAt }

    fun markNewPeopleSeen(follows: Set<String>, blocked: Set<String>) {
        val newest = newPeopleTimes(follows, blocked).maxOrNull() ?: return
        if (newest > newPeopleSeenAt) { newPeopleSeenAt = newest; persist() }
    }

    private fun newPeopleTimes(follows: Set<String>, blocked: Set<String>): List<Long> =
        requests(follows, blocked).map { it.latest.createdAt } + groupInvites(follows, blocked).mapNotNull { it.latest?.createdAt }

    fun conversation(peer: String): Conversation? {
        val found = messages.filter { it.participants == setOf(myPubkey, peer) && it.groupId == null && !isFriendsClip(it) }.sortedByDescending { it.createdAt }
        return if (found.isEmpty()) null else Conversation(peer, found)
    }

    fun isUnheard(m: Nip17.Message) = m.sender != myPubkey && m.id !in heard

    fun unheardCount(follows: Set<String>, blocked: Set<String>) =
        chats(follows, blocked).filter { it.peer !in mutedPeers }.sumOf { c -> c.messages.count(::isUnheard) }

    fun toggleMute(peer: String) { mutedPeers = if (peer in mutedPeers) mutedPeers - peer else mutedPeers + peer; persist() }

    fun name(pubkey: String): String {
        if (pubkey == myPubkey) return "You"
        // Someone with no profile name: a plain label, with the key's last 4 characters so two
        // unknown people can still be told apart.
        return profiles[pubkey]?.displayName?.trim()?.ifEmpty { null }
            ?: profiles[pubkey]?.name?.trim()?.ifEmpty { null }
            ?: ("New person …" + NostrName.shortNpub(pubkey).takeLast(4))
    }

    fun firstName(pubkey: String) = if (pubkey == myPubkey) "You" else name(pubkey).let { if (it.startsWith("New person …")) it else it.split(" ").first() }

    fun avatar(pubkey: String): String? = profiles[pubkey]?.picture?.takeIf { it.isNotBlank() }

    // ── Clips for Friends ──

    /** A clip that belongs in Follow rather than in a chat. */
    fun isFriendsClip(m: Nip17.Message) =
        m.clipId != null && m.isVoiceNote && (m.sender == myPubkey || m.sender in friendsAndFollows || m.sender in accepted)

    /**
     * Clips friends shared with you, and your own, newest first. One per clip: sending again after
     * a missed friend leaves a second copy of your own.
     */
    fun friendsClips(blocked: Set<String>): List<Nip17.Message> =
        messages.filter { isFriendsClip(it) && it.sender !in blocked }
            .sortedWith(compareByDescending<Nip17.Message> { it.createdAt }.thenByDescending { it.friendCount ?: 0 })
            .distinctBy { it.sender + (it.clipId ?: it.id) }

    /** The title of the Friends clip a note answers, when that clip is known here. */
    fun clipTitle(m: Nip17.Message): String? {
        val about = m.aboutClip ?: return null
        val peer = m.participants.firstOrNull { it != myPubkey }
        val clip = messages.firstOrNull { it.clipId == about && (it.sender == myPubkey || it.sender == peer) }
        return if (clip == null) "a clip for friends" else clip.title ?: "Voice note"
    }

    /** Your own clip that went to nobody else. */
    fun isOnlyMe(m: Nip17.Message) = m.sender == myPubkey && m.clipId != null && m.friendCount == 0

    /** Sends the clip to everyone still waiting for it, and keeps your own copy. One for only you is just kept. */
    suspend fun sendToFriends(clip: PrivateMessageService.FriendsClip, file: File, signer: PrivateSigner, progress: (Int) -> Unit) {
        if (signer.publicKeyHex != myPubkey) throw PrivateMessageService.SendError.UploadFailed
        val audio = suspend { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.readBytes() } }
        val message = if (clip.onlyMe) service.keepForMe(clip, audio, signer) else service.sendToFriends(clip, audio, signer, progress)
        if (signer.publicKeyHex != myPubkey) return
        runCatching { file.copyTo(localFile(message.id), overwrite = true) }
        messages = listOf(message) + messages
        heard = heard + message.id
        persist()
    }

    /**
     * Deletes one of your Friends or Only me clips from your devices and the servers. Throws, with nothing deleted, when no relay took it.
     * Returns whether the servers confirmed its file is gone too.
     */
    suspend fun deleteOwnClip(m: Nip17.Message, signer: PrivateSigner): Boolean {
        val clipId = m.clipId
        if (signer.publicKeyHex != myPubkey || m.sender != myPubkey || clipId == null) throw PrivateMessageService.SendError.UploadFailed
        val clean = service.deleteClip(m, signer)
        if (signer.publicKeyHex != myPubkey) return clean
        deletedClips = deletedClips + clipId
        val copies = messages.filter { it.sender == myPubkey && it.clipId == clipId }.map { it.id }.toSet() + m.id
        messages = messages.filter { it.id !in copies }
        saved = saved - copies
        copies.forEach { localFile(it).delete() }
        persist()
        return clean
    }

    // ── Groups ──

    private fun groupKey(m: Nip17.Message) = m.groupId ?: ("room:" + m.roomKey)

    fun allGroups(blocked: Set<String>): List<Group> {
        val groupMessages = messages.filter { (it.participants.size > 2 || it.groupId != null) && myPubkey in it.participants }
        val byKey = groupMessages.groupBy(::groupKey).toMutableMap()
        for (key in localGroups.keys) if (key !in byKey) byKey[key] = emptyList()

        return byKey.mapNotNull { (key, notes) ->
            if (key in leftGroups) return@mapNotNull null
            val oldestFirst = notes.sortedBy { it.createdAt }
            val local = localGroups[key]
            val latest = oldestFirst.lastOrNull()
            oldestFirst.firstOrNull()?.sender?.let { if (it in blocked) return@mapNotNull null }

            val members: Set<String> = if (local != null && local.updatedAt >= (latest?.createdAt ?: 0)) (local.members + myPubkey).toSet()
                else latest?.participants ?: setOf(myPubkey)
            val lastSubject = oldestFirst.lastOrNull { !it.subject.isNullOrEmpty() }
            val name = when {
                local != null && local.updatedAt >= (lastSubject?.createdAt ?: 0) -> local.name
                lastSubject?.subject != null -> lastSubject.subject
                else -> (members - myPubkey).map { firstName(it) }.sorted().take(3).joinToString(", ")
            }
            val lines = mutableListOf<Group.Line>()
            oldestFirst.zipWithNext().forEach { (previous, note) ->
                val added = note.participants - previous.participants
                val removed = previous.participants - note.participants
                val who = if (note.sender == myPubkey) "You" else firstName(note.sender)
                when {
                    note.sharedNotes != null -> {
                        // A notice: it shows only as this line, above the next note.
                        val to = if (added.isEmpty()) "" else if (myPubkey in added) " you" else " " + names(added)
                        val text = if (added.isEmpty()) "$who shared earlier notes" else "$who added$to and shared earlier notes"
                        val next = oldestFirst.firstOrNull { it.createdAt >= note.createdAt && it.sharedNotes == null && it.id != note.id }
                        lines += Group.Line(text, note.createdAt, next?.id ?: "end")
                    }
                    previous.sharedNotes != null -> {}   // the notice already said who was added
                    added.isNotEmpty() -> lines += Group.Line("$who added ${names(added)}", note.createdAt, note.id)
                }
                if (removed.isNotEmpty()) lines += Group.Line("${names(removed)} left", note.createdAt, note.id)
            }
            Group(key, name, members, oldestFirst.reversed().filter { it.sharedNotes == null }, lines, oldestFirst.firstOrNull()?.sender ?: myPubkey)
        }.sortedByDescending { maxOf(it.lastActivity, localGroups[it.id]?.updatedAt ?: 0) }
    }

    private fun names(people: Set<String>): String {
        val list = people.map(::firstName).sorted()
        return if (list.size <= 2) list.joinToString(" and ") else "${list[0]}, ${list[1]} and ${list.size - 2} more"
    }

    /** Someone you don't follow added you, and you haven't joined, written or made it yourself. */
    fun isGroupInvite(g: Group, follows: Set<String>) =
        g.id !in acceptedGroups && localGroups[g.id] == null && g.messages.none { it.sender == myPubkey } && g.creator !in follows &&
            // You asked to join it from their link.
            asked.values.none { it.from in g.members && g.lastActivity >= it.at }

    fun groups(follows: Set<String>, blocked: Set<String>) = allGroups(blocked).filter { !isGroupInvite(it, follows) }
    fun groupInvites(follows: Set<String>, blocked: Set<String>) =
        if (onlyPeopleIFollow) emptyList() else allGroups(blocked).filter { isGroupInvite(it, follows) }
    fun group(id: String, blocked: Set<String>) = allGroups(blocked).firstOrNull { it.id == id }
    fun groupUnheard(follows: Set<String>, blocked: Set<String>) =
        groups(follows, blocked).filter { it.id !in mutedGroups }.sumOf { g -> g.messages.count(::isUnheard) }

    fun createGroup(name: String, members: List<String>): String {
        val id = UUID.randomUUID().toString().lowercase()
        localGroups = localGroups + (id to LocalGroup(name, (members.toSet() - myPubkey).toList(), now))
        persist()
        return id
    }

    fun addMembers(people: List<String>, g: Group) {
        val all = (g.members + people) - myPubkey
        if (all.size + 1 > Nip17.MAX_PARTICIPANTS) return
        marmotGroupOf(g.id)?.let { hex ->
            // Marmot adds them at once (with an invite); the list updates when they're in.
            marmotScope.launch { marmot.invite(hex, people.filter { it !in g.members }); syncMarmot() }
            return
        }
        val local = localGroups[g.id] ?: LocalGroup(g.name, emptyList(), 0)
        localGroups = localGroups + (g.id to local.copy(members = all.toList(), updatedAt = now))
        persist()
    }

    /** Re-sends earlier notes to people just added. [last] null means all of them. Returns how many. */
    suspend fun shareEarlierNotes(groupId: String, people: List<String>, last: Int?, signer: PrivateSigner, blocked: Set<String>): Int {
        if (groupId.startsWith("room:")) return 0
        // Marmot groups don't pass history on: new people hear what's sent from now on.
        if (marmotGroupOf(groupId) != null) return 0
        val g = group(groupId, blocked) ?: return 0
        val voice = g.messages.filter { it.isVoiceNote && it.speaker !in people }   // newest first
        val notes = (if (last != null) voice.take(last) else voice).reversed()
        if (notes.isEmpty()) return 0
        val notice = service.shareEarlierNotes(notes, people, g.members.toList(), groupId, g.name, signer)
        if (signer.publicKeyHex != myPubkey) return 0
        messages = listOf(notice) + messages
        persist()
        return notice.sharedNotes ?: 0
    }

    fun rename(g: Group, name: String) {
        localGroups = localGroups + (g.id to LocalGroup(name, (g.members - myPubkey).toList(), now))
        persist()
    }

    /** NIP-17 has no way to leave a room, so leaving hides the group here and ignores its notes. */
    fun leave(g: Group) {
        marmotGroupOf(g.id)?.let { hex -> marmotScope.launch { marmot.leave(hex) } }
        leftGroups = leftGroups + g.id; localGroups = localGroups - g.id; persist()
    }
    fun joinGroup(g: Group) {
        acceptedGroups = acceptedGroups + g.id
        persist()
        if (marmotGroupOf(g.id) != null) marmotScope.launch { syncMarmot() }
    }
    fun toggleMute(g: Group) { mutedGroups = if (g.id in mutedGroups) mutedGroups - g.id else mutedGroups + g.id; persist() }

    /** Notes from other apps have no MiniPod id; the first MiniPod note keeps their room so it stays one chat. */
    suspend fun sendGroupNote(file: File, duration: Int, g: Group, replyTo: String?, signer: PrivateSigner) {
        val recipients = (g.members - myPubkey).sorted()
        if (recipients.isEmpty()) throw IllegalStateException("Nobody is in this group yet. Add people or send them an invite link first.")
        // A Marmot group, or a new MiniPod group whose people all have Marmot: sent as Marmot.
        val existing = marmotGroupOf(g.id)
        val asNewMarmot = existing == null && g.messages.isEmpty() && !g.id.startsWith("room:") && marmotReady &&
            marmot.everyoneHasJoinKey(recipients)
        if (existing != null || asNewMarmot) {
            sendByMarmot(file, duration) {
                existing ?: marmot.createGroup(g.name, recipients).also { hex ->
                    marmotGroups = marmotGroups + (hex to g.id)
                    persist()
                }
            }
            acceptedGroups = acceptedGroups + g.id
            persist()
            return
        }
        val groupId = if (g.id.startsWith("room:")) null else g.id
        sendVoiceNote(file, duration, recipients, g.name, groupId, replyTo, signer = signer)
        acceptedGroups = acceptedGroups + g.id
        persist()
    }

    // ── Marmot ──

    /** Starts Marmot for this account in the background; its chats join the list when ready. */
    private fun startMarmot(signer: PrivateSigner) {
        val me = signer.publicKeyHex
        if (me != myPubkey || marmotFor == me) return
        marmotFor = me
        marmotScope.launch {
            try {
                val inbox = runCatching { service.ensureOwnInbox(signer) }.getOrDefault(PrivateMessageService.DEFAULT_INBOX_RELAYS)
                marmot.connect(signer, inbox)
                marmot.onChange = { marmotScope.launch { syncMarmot() } }
                syncMarmot()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("MiniPodMarmot", "couldn't start: $e")
                if (marmotFor == me) marmotFor = ""   // tried again at the next check
            }
        }
    }

    private val marmotReady get() = marmot.isReady && marmot.accountHex == myPubkey

    /** Puts Marmot's chats into [messages], next to the NIP-17 ones. */
    suspend fun syncMarmot() {
        val me = myPubkey
        if (!marmotReady) return
        val chats = marmot.chats(blockedPeople, friendsAndFollows + accepted, acceptedGroups.mapNotNull(::marmotGroupOf).toSet())
        if (myPubkey != me) return
        val notes = chats.flatMap { c ->
            val local = marmotGroups[c.groupIdHex]
            c.messages.map { if (local != null && it.groupId != null) it.copy(groupId = local) else it }
        }
        messages = (messages.filter { it.via != Nip17.Transport.MARMOT } + notes).sortedByDescending { it.createdAt }
        // Hearts: the latest reaction of each person on each note counts; "-" takes it back.
        val newHearts = mutableMapOf<String, Set<String>>()
        val mine = mutableMapOf<String, String>()
        for (r in chats.flatMap { it.reactions }) {
            val set = newHearts[r.target].orEmpty()
            newHearts[r.target] = if (r.content == "-") set - r.sender else set + r.sender
            if (r.sender == me) { if (r.content == "-") mine.remove(r.target) else mine[r.target] = r.id }
        }
        myMarmotHearts = mine
        val marmotIds = notes.map { it.id }.toSet()
        hearts = hearts.filterKeys { it !in marmotIds } + newHearts.filterKeys { it in marmotIds }
        loadProfiles(notes.flatMap { it.participants }.distinct())
    }

    /** The Marmot group behind a group id, when it is one. */
    private fun marmotGroupOf(groupId: String): String? =
        if (groupId.startsWith(MarmotService.GROUP_PREFIX)) groupId.removePrefix(MarmotService.GROUP_PREFIX)
        else marmotGroups.entries.firstOrNull { it.value == groupId }?.key

    /**
     * Whether a note to [peer] goes by Marmot: when a Marmot chat with them is open already, or
     * they publish a Marmot join key (so White Noise people get it). Otherwise NIP-17, as before.
     */
    private suspend fun goesByMarmot(peer: String): Boolean =
        marmotReady && (marmot.directChat(peer) != null || runCatching { marmot.hasJoinKey(peer) }.getOrDefault(false))

    private suspend fun sendByMarmot(file: File, duration: Int, groupIdHex: suspend () -> String) {
        // Sending waits; someone may switch accounts meanwhile. The result is only kept here while
        // the account that sent it is still the one in use.
        val owner = myPubkey
        val audio = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.readBytes() }
        val gid = groupIdHex()
        if (myPubkey != owner) throw PrivateMessageService.SendError.UploadFailed
        val id = marmot.sendVoiceNote(gid, audio, "audio/mp4", duration)
        if (id != null && myPubkey == owner) {
            runCatching { file.copyTo(localFile(id), overwrite = true) }
            heard = heard + id
            persist()
        }
        syncMarmot()
    }

    // ── Loading ──

    /** Checks the inbox; a check that ran moments ago is skipped unless [force]. */
    suspend fun refresh(signer: PrivateSigner, force: Boolean = false) {
        startMarmot(signer)
        if (isLoading) { if (force) refreshAgain = true; return }
        if (!force && System.currentTimeMillis() - lastRefresh < 20_000) return
        isLoading = true
        try {
            do {
                refreshAgain = false
                lastRefresh = System.currentTimeMillis()
                checkInbox(signer)
            } while (refreshAgain && signer.publicKeyHex == myPubkey)
        } finally {
            isLoading = false
        }
    }

    private suspend fun checkInbox(signer: PrivateSigner) = coroutineScope {
        val since = lastFetch
        val started = now
        val fetching = async {
            service.fetchRumors(since, signer) { rumors ->
                if (signer.publicKeyHex == myPubkey) {
                    add(rumors)
                    launch { loadProfiles(messages.flatMap { it.participants }.distinct()) }
                }
            }
        }
        val old = async { if (since == null) service.fetchAllLegacyMessages(signer) else emptyList() }
        val found = fetching.await()
        val legacy = old.await()
        // Another account took over while waiting: these notes aren't for it.
        if (signer.publicKeyHex != myPubkey) { lastRefresh = 0L; return@coroutineScope }
        // No relay answered: ask for the same period next time, or a note sent meanwhile is missed.
        if (found != null) { lastFetch = started; hasChecked = true }
        couldNotCheck = found == null
        // Hearts can be added and taken back, so the whole answer is applied again in order.
        add(found.orEmpty(), legacy)
        loadProfiles(messages.flatMap { it.participants }.distinct())
    }

    private fun add(unsorted: List<Rumor>, legacy: List<Nip17.Message> = emptyList()) {
        val rumors = unsorted.sortedBy { it.created_at }
        val byId = messages.associateBy { it.id }.toMutableMap()
        for (m in rumors.mapNotNull { Nip17.parse(it) } + legacy) byId[m.id] = m
        // Only your own word deletes a clip, and only one of yours.
        val deletions = rumors.filter { it.pubkey == myPubkey }.mapNotNull { Nip17.deletedClip(it) }
        if (!deletedClips.containsAll(deletions)) { deletedClips = deletedClips + deletions; persist() }
        for (m in byId.values.filter { it.sender == myPubkey && it.clipId in deletedClips }) { byId.remove(m.id); localFile(m.id).delete() }
        messages = byId.values.sortedByDescending { it.createdAt }

        val newHearts = hearts.toMutableMap()
        for (rumor in rumors.filter { it.kind == NostrKind.REACTION }) {
            val target = rumor.value(Nip17.ABOUT_CLIP_TAG) ?: rumor.tags.lastOrNull { it.size > 1 && it[0] == "e" }?.get(1) ?: continue
            val set = newHearts[target].orEmpty()
            newHearts[target] = if (rumor.content == "-") set - rumor.pubkey else set + rumor.pubkey
        }
        hearts = newHearts
        chatZaps = chatZaps + rumors.mapNotNull { Nip17.parseZap(it) }.associateBy { it.id }
        answeredInvites(rumors.mapNotNull { Nip17.parse(it) })
    }

    // ── Invite links (docs/invites.md) ──

    private fun linkMessage(n: LinkNote) = Nip17.Message(n.id, n.from, setOf(n.from, n.to), n.at, null,
        net.minipod.android.core.InviteLink.file(n.note), null, null, Nip17.Transport.NIP17, fromInvite = true)

    private fun keep(n: LinkNote) {
        if (linkNotes.any { it.id == n.id }) return
        linkNotes = linkNotes + n
        messages = (messages + linkMessage(n)).sortedByDescending { it.createdAt }
    }

    /** Someone answered a link you made: they're no longer a stranger, and the note from the link
     *  joins your chat with them. Only links still working count (7 days). A note's link is for one
     *  person, so their first reply also ends it. */
    private fun answeredInvites(found: List<Nip17.Message>) {
        var changed = false
        for (m in found) {
            if (m.join != null || m.sender == myPubkey) continue
            val mine = m.invite?.let { invites.working(myPubkey, it) } ?: continue
            if (mine.group != null) continue
            if (!m.joined) stopLink(mine.id, answered = true)
            if (m.sender in accepted) continue
            accepted = accepted + m.sender
            mine.note?.let { keep(LinkNote("link-${mine.id}-${m.sender.take(8)}", myPubkey, m.sender, mine.createdAt, it)) }
            changed = true
        }
        if (changed) persist()
    }

    /** Someone's link opened here: they count as someone you chose, and their note waits in your chat. */
    fun openInvite(link: net.minipod.android.core.InviteLink) {
        if (myPubkey.isEmpty() || link.from == myPubkey) return
        accepted = accepted + link.from
        val note = link.note
        if (note != null && link.group == null) {
            val n = LinkNote("link-${link.id}-${myPubkey.take(8)}", link.from, myPubkey, now, note)
            keep(n)
            heard = heard - n.id
        }
        persist()
        marmotScope.launch { loadProfiles(listOf(link.from)) }
    }

    /** The id of the link to name in the first note back to someone whose link brought you here. */
    fun inviteToAnswer(peer: String): String? {
        val link = messages.firstOrNull { it.fromInvite && it.sender == peer } ?: return null
        if (messages.any { it.sender == myPubkey && peer in it.participants && !it.fromInvite && !it.joined }) return null
        return link.id.split("-").getOrNull(1)
    }

    /** Asks the link's maker to add you to their group. */
    suspend fun askToJoin(link: net.minipod.android.core.InviteLink, signer: PrivateSigner) {
        val group = link.group ?: return
        val owner = myPubkey
        val sent = service.sendJoinRequest(link.from, link.id, group.id, signer) ?: throw PrivateMessageService.SendError.UploadFailed
        if (myPubkey != owner) return
        messages = listOf(sent) + messages
        asked = asked + (group.id to Asked(group.name, link.from, now))
        persist()
    }

    data class JoinRequest(val message: Nip17.Message, val group: Group)

    /** People asking to join one of your groups by a link you made, newest first. */
    fun joinRequests(blocked: Set<String>): List<JoinRequest> {
        val all = allGroups(blocked)
        val seen = mutableSetOf<String>()
        return messages.mapNotNull { m ->
            val join = m.join ?: return@mapNotNull null
            val id = m.invite ?: return@mapNotNull null
            if (m.sender == myPubkey || m.id in doneJoins || m.sender in blocked) return@mapNotNull null
            val mine = invites.working(myPubkey, id)?.takeIf { it.ref == join } ?: return@mapNotNull null
            val group = all.firstOrNull { it.id == mine.group }?.takeIf { m.sender !in it.members } ?: return@mapNotNull null
            if (!seen.add(m.sender + group.id)) return@mapNotNull null
            JoinRequest(m, group)
        }
    }

    /** People who joined MiniPod from a link of yours, newest first. A few at most: your own link is
     *  public, so strangers could send these too. */
    fun joinedFromLinks(blocked: Set<String>): List<Nip17.Message> =
        messages.filter { it.joined && it.sender != myPubkey && it.id !in doneJoins && it.sender !in blocked && now - it.createdAt < 30 * 86400L }
            .distinctBy { it.sender }.take(3)

    /** Says yes to someone: their notes come to Chats, not Requests. */
    fun acceptPerson(pubkey: String) { accepted = accepted + pubkey; persist() }

    /** A new account made from someone's link lets that person know. */
    suspend fun tellInviter(inviter: String, invite: String?, signer: PrivateSigner) {
        repeat(3) {
            if (runCatching { service.sendJoined(inviter, invite, signer) }.getOrDefault(false)) return
            kotlinx.coroutines.delay(4_000)
        }
    }

    fun doneWithJoin(id: String) { doneJoins = doneJoins + id; persist() }

    /** Groups you asked to join and aren't in yet (for 7 days). */
    fun waitingToJoin(blocked: Set<String>): List<Pair<String, Asked>> {
        val all = allGroups(blocked)
        return asked.filter { (_, a) -> now - a.at < net.minipod.android.core.InviteLink.DAYS * 86400L && all.none { a.from in it.members && it.lastActivity >= a.at } }
            .toList().sortedByDescending { it.second.at }
    }

    /** The link's voice note, downloaded and unscrambled into a file to play. */
    suspend fun linkAudio(link: net.minipod.android.core.InviteLink): File {
        val note = link.note ?: throw Nip17.FileError("This link has no voice note")
        val f = localFile("link-" + link.id)
        if (f.exists()) return f
        val data = service.loadVoiceNote(net.minipod.android.core.InviteLink.file(note))
        f.parentFile?.mkdirs()
        f.writeBytes(data)
        return f
    }

    /** Changes when a link is made or ends, so lists of them show again. */
    private var linksChanged by mutableStateOf(0)

    /** A link that carries this voice note, for one person not on MiniPod yet. The note goes up scrambled. */
    suspend fun makeNoteLink(audio: File, seconds: Int, signer: PrivateSigner): net.minipod.android.core.InviteBook.Made {
        val (note, fileKey) = service.uploadForInvite(audio.readBytes(), seconds, signer)
        return try {
            makeLink(net.minipod.android.core.InviteLink(signer.publicKeyHex, net.minipod.android.core.InviteLink.newId(), note = note), null, fileKey, signer)
        } catch (e: Exception) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { service.deleteInviteFile(note, fileKey) }
            throw e
        }
    }

    /** The group's link: the one it has, or a new one. */
    suspend fun makeGroupLink(group: Group, signer: PrivateSigner): net.minipod.android.core.InviteBook.Made {
        invites.groupLink(signer.publicKeyHex, group.id)?.let { return it }
        val inside = net.minipod.android.core.InviteLink.Group(net.minipod.android.core.InviteLink.newGroupRef(), group.name.ifEmpty { "Group" })
        return makeLink(net.minipod.android.core.InviteLink(signer.publicKeyHex, net.minipod.android.core.InviteLink.newId(), inside), group.id, null, signer)
    }

    private suspend fun makeLink(invite: net.minipod.android.core.InviteLink, group: String?, fileKey: String?, signer: PrivateSigner): net.minipod.android.core.InviteBook.Made {
        // The signer's own account, even if another one is chosen while this waits.
        val (link, off) = net.minipod.android.core.ShortLinks.make(invite, signer)
        val made = net.minipod.android.core.InviteBook.Made(invite.id, group, invite.group?.id, now, invite.note, link.url, link.code, off, fileKey)
        invites.add(made, invite.from)
        linksChanged++
        return made
    }

    fun groupLink(group: String) = linksChanged.let { invites.groupLink(myPubkey, group) }
    fun waitingNoteLinks() = linksChanged.let { invites.waitingNotes(myPubkey) }

    fun switchOffGroupLink(group: String) { invites.switchOff(myPubkey, group); linksChanged++; tidyLinks() }
    fun stopLink(id: String, answered: Boolean = false) { invites.stop(myPubkey, id, answered); linksChanged++; tidyLinks() }

    private val tidying = kotlinx.coroutines.sync.Mutex()
    /** Ends finished links on the website, and deletes the files of notes nobody answered. What couldn't
     *  be reached is tried again next time. (An answered note stays: both have it in their chat.) */
    fun tidyLinks() {
        val me = myPubkey
        if (me.isEmpty()) return
        marmotScope.launch {
            if (!tidying.tryLock()) return@launch
            try {
                while (true) {
                    val m = invites.untidy(me) ?: break
                    if (!net.minipod.android.core.ShortLinks.close(m.code, m.offKey)) break
                    if (m.note != null && m.fileKey != null && !m.answered) service.deleteInviteFile(m.note, m.fileKey)
                    invites.tidied(me, m.id)
                }
            } finally { tidying.unlock() }
        }
    }

    suspend fun loadProfiles(pubkeys: List<String>) {
        val missing = pubkeys.filter { it != myPubkey && it !in profiles }
        if (missing.isEmpty()) return
        val cached = profileService.cachedProfiles(missing)
        if (cached.isNotEmpty()) profiles = profiles + cached
        val found = runCatching { profileService.fetchProfiles(missing) }.getOrDefault(emptyMap())
        if (found.isNotEmpty()) profiles = profiles + found
    }

    /** People to message who aren't followed: a pasted npub (or hex key), or a name search. */
    suspend fun searchPeople(raw: String): List<String> {
        var q = raw.trim()
        if (q.lowercase().startsWith("nostr:")) q = q.drop(6)
        if (q.lowercase().startsWith("npub1")) {
            val hex = runCatching { Nip19.decode(q).let { (hrp, data) -> if (hrp == "npub") Nip19.bytesToHex(data) else null } }.getOrNull()
            if (hex != null) { loadProfiles(listOf(hex)); return listOf(hex) }
        }
        if (q.length == 64 && q.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            loadProfiles(listOf(q.lowercase())); return listOf(q.lowercase())
        }
        if (q.length < 2) return emptyList()
        val found = runCatching { profileService.searchProfiles(q, 12) }.getOrDefault(emptyList())
        profiles = profiles + found.associateBy { it.pubkeyHex }
        return found.map { it.pubkeyHex }.filter { it != myPubkey }
    }

    // ── Sending ──

    suspend fun sendVoiceNote(file: File, duration: Int, recipients: List<String>, subject: String? = null,
                              groupId: String? = null, replyTo: String? = null, aboutClip: String? = null, signer: PrivateSigner) {
        val peer = recipients.distinct().singleOrNull { it != myPubkey }
        val answering = if (groupId == null && peer != null && recipients.distinct().size == 1) inviteToAnswer(peer) else null
        // The first answer to someone's link goes the usual way, so their app can tell which link it was.
        if (groupId == null && aboutClip == null && peer != null && recipients.distinct().size == 1 && answering == null && goesByMarmot(peer)) {
            sendByMarmot(file, duration) { marmot.startDirect(peer) }
            return
        }
        val owner = myPubkey
        if (signer.publicKeyHex != owner) throw PrivateMessageService.SendError.UploadFailed
        val audio = file.readBytes()
        val message = service.sendVoiceNote(audio, "audio/mp4", duration, recipients, subject, groupId, replyTo, aboutClip, signer, invite = answering)
        // Sent. Kept here only for the account that sent it; another account in use by now never gets it.
        if (myPubkey != owner) return
        // Our own note plays straight from the recording; no need to download it again.
        runCatching { file.copyTo(localFile(message.id), overwrite = true) }
        messages = listOf(message) + messages
        heard = heard + message.id
        persist()
    }

    suspend fun toggleHeart(m: Nip17.Message, signer: PrivateSigner): Boolean {
        // Kept only on this phone: there's nothing to heart.
        if (m.fromInvite) return false
        if (signer.publicKeyHex != myPubkey) return false
        val owner = myPubkey
        val wasOn = hasHeart(m)
        fun set(on: Boolean) { hearts = hearts + (m.reactionKey to (hearts[m.reactionKey].orEmpty().let { if (on) it + myPubkey else it - myPubkey })) }
        set(!wasOn)
        val ok = if (m.via == Nip17.Transport.MARMOT) {
            val reaction = myMarmotHearts[m.id]
            if (wasOn && reaction != null) marmot.unreact(reaction, m.id) else if (wasOn) true else marmot.react(m.id, "❤️")
        } else runCatching { service.sendReaction(m, if (wasOn) "-" else "❤️", signer) }.getOrDefault(false)
        if (myPubkey != owner) return ok
        if (!ok) set(wasOn)
        return ok
    }

    fun hasHeart(m: Nip17.Message) = hearts[m.reactionKey]?.contains(myPubkey) ?: false

    // ── Zaps ──

    fun zapSats(m: Nip17.Message): Long = chatZaps.values.filter { it.target == m.reactionKey }.sumOf { it.sats }
    fun hasZapped(m: Nip17.Message) = chatZaps.values.any { it.target == m.reactionKey && it.sender == myPubkey }

    /** The Lightning address of the person who sent the note, from their public profile. */
    fun lightningAddress(pubkey: String): String? = profiles[pubkey]?.lud16?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Pays the note's sender (via [pay], which returns the paid invoice), then tells the room.
     * Returns false when it was paid but the chat couldn't be told.
     */
    suspend fun zap(m: Nip17.Message, sats: Long, signer: PrivateSigner, pay: suspend (address: String, sats: Long) -> String): Boolean {
        // Paid by, told as and shown for the account that tapped zap, never one switched to meanwhile.
        val payer = myPubkey
        if (signer.publicKeyHex != payer) throw IllegalStateException("You switched accounts while this was getting ready, so nothing was paid.")
        val address = lightningAddress(m.sender) ?: throw IllegalStateException("They haven't set up a lightning address")
        val invoice = pay(address, sats)
        if (myPubkey != payer) return true
        val sent = runCatching { service.sendZapNote(m, sats, invoice, signer) }.getOrNull()
        if (myPubkey != payer) return sent != null
        val zap = sent?.let { Nip17.parseZap(it) }
            ?: Nip17.parseZap(net.minipod.android.core.nostr.nips.Rumor(payer, Nip17.CHAT_MESSAGE_KIND,
                listOf(listOf("e", m.reactionKey), listOf(Nip17.ZAP_TAG, sats.toString()), listOf("bolt11", invoice)), ""))
        if (zap != null) chatZaps = chatZaps + (zap.id to zap)
        return sent != null
    }

    fun accept(peer: String) {
        accepted = accepted + peer
        persist()
        marmotScope.launch { syncMarmot() }   // joins their chat now, if it was an invite
    }
    fun toggleSaved(m: Nip17.Message) { saved = if (m.id in saved) saved - m.id else saved + m.id; persist() }
    fun markHeard(m: Nip17.Message) { if (m.id !in heard) { heard = heard + m.id; persist() } }

    // ── Voice note files ──

    /** The decrypted note on this phone, downloaded first only when the user plays it. */
    suspend fun audioFile(m: Nip17.Message): File {
        val f = localFile(m.id)
        if (f.exists()) return f
        if (m.via == Nip17.Transport.MARMOT) {
            val data = marmot.download(m.id)
            f.parentFile?.mkdirs()
            f.writeBytes(data)
            return f
        }
        val ref = m.file ?: throw Nip17.FileError("The voice note's key is missing or broken")
        val data = service.loadVoiceNote(ref)
        // A phone short of space may have removed the folder while the note downloaded.
        f.parentFile?.mkdirs()
        f.writeBytes(data)
        return f
    }

    fun localFile(id: String): File = File(File(context.cacheDir, "PrivateNotes").apply { mkdirs() }, "$id.m4a")

    // ── Persistence (per account, on this phone) ──

    private val storageKey get() = "minipod.private." + myPubkey.take(16)

    private data class Stored(
        val accepted: List<String> = emptyList(), val saved: List<String> = emptyList(), val heard: List<String> = emptyList(),
        val onlyFollow: Boolean = false, val acceptedGroups: List<String> = emptyList(), val leftGroups: List<String> = emptyList(),
        val mutedGroups: List<String> = emptyList(), val localGroups: Map<String, LocalGroup> = emptyMap(),
        val mutedPeers: List<String> = emptyList(),
        val marmotGroups: Map<String, String> = emptyMap(),
        val doneJoins: List<String> = emptyList(), val asked: Map<String, Asked> = emptyMap(), val linkNotes: List<LinkNote> = emptyList(),
        val deletedClips: List<String> = emptyList(), val newPeopleSeenAt: Long = 0L
    )

    private fun load() {
        val s = prefs.getString(storageKey, null)?.let { runCatching { gson.fromJson(it, Stored::class.java) }.getOrNull() } ?: Stored()
        accepted = s.accepted.orEmpty().toSet(); saved = s.saved.orEmpty().toSet(); heard = s.heard.orEmpty().toSet()
        onlyFollowState = s.onlyFollow
        acceptedGroups = s.acceptedGroups.orEmpty().toSet(); leftGroups = s.leftGroups.orEmpty().toSet(); mutedGroups = s.mutedGroups.orEmpty().toSet()
        localGroups = s.localGroups.orEmpty()
        mutedPeers = s.mutedPeers.orEmpty().toSet()
        marmotGroups = s.marmotGroups.orEmpty()
        doneJoins = s.doneJoins.orEmpty().toSet(); asked = s.asked.orEmpty(); linkNotes = s.linkNotes.orEmpty()
        deletedClips = s.deletedClips.orEmpty().toSet(); newPeopleSeenAt = s.newPeopleSeenAt
        messages = (messages.filter { !it.fromInvite } + linkNotes.map(::linkMessage)).sortedByDescending { it.createdAt }
    }

    /** Every account's chats and the decrypted notes, when everything on this phone is deleted. False
     *  when some group chats couldn't be removed. */
    suspend fun forgetAll(): Boolean {
        myPubkey = ""
        messages = emptyList(); hearts = emptyMap(); chatZaps = emptyMap(); profiles = emptyMap(); lastFetch = null; lastRefresh = 0L
        hasChecked = false; couldNotCheck = false
        prefs.edit().clear().apply()
        marmotFor = ""
        load()
        File(context.cacheDir, "PrivateNotes").deleteRecursively()
        return marmot.forgetAll()
    }

    /** One account's chats and the decrypted notes, after it signed out. False when some couldn't be deleted. */
    suspend fun forget(pubkey: String): Boolean {
        if (myPubkey == pubkey) configure("")
        prefs.edit().remove("minipod.private." + pubkey.take(16)).apply()
        File(context.cacheDir, "PrivateNotes").deleteRecursively()
        return marmot.forget(pubkey)
    }

    fun persist() {
        if (myPubkey.isEmpty()) return
        val s = Stored(accepted.toList(), saved.toList(), heard.toList().takeLast(2000), onlyFollowState,
            acceptedGroups.toList(), leftGroups.toList(), mutedGroups.toList(), localGroups, mutedPeers.toList(), marmotGroups,
            doneJoins.toList().takeLast(500), asked, linkNotes.takeLast(200), deletedClips.toList(), newPeopleSeenAt)
        prefs.edit().putString(storageKey, gson.toJson(s)).apply()
    }
}

/** "Voice note · 0:24", or the text itself. */
val Nip17.Message.summary: String
    get() = text ?: file?.durationSeconds?.let { "Voice note · ${it / 60}:%02d".format(it % 60) } ?: if (isVoiceNote) "Voice note" else "File"

val Nip17.Message.age: String get() = mpAge(createdAt)

