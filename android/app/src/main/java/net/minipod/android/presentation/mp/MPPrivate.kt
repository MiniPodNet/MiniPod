package net.minipod.android.presentation.mp

import androidx.compose.material.icons.outlined.Subject
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.LockOpen
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Group
import androidx.compose.ui.semantics.selected
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Pause
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.auth.LoginMethod
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.services.BlockList
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import net.minipod.android.presentation.recording.RecordingPhase
import net.minipod.android.presentation.recording.RecordingViewModel
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.io.File
import kotlin.math.roundToInt

// Private and Groups (NIP-17 voice notes) open on Listen, under the Follow | Groups |
// Private tabs: a list first, then one conversation. Mirrors the iOS ListenView private page,
// MPPrivateViews.swift and MPGroupViews.swift.

/** What the Private and Groups pages show, and the sheets they open. */
class MPPrivateArea(val store: PrivateChatStore, private val keyManager: KeyManager, val blockList: BlockList, private val scope: CoroutineScope) {
    var peer by mutableStateOf<String?>(null)
    var groupId by mutableStateOf<String?>(null)
    var currentId by mutableStateOf<String?>(null)
    var replyTarget by mutableStateOf<Nip17.Message?>(null)
    /** The note being zapped (paid from the connected wallet, told only to the chat). */
    var zapTarget by mutableStateOf<Nip17.Message?>(null)
    var deleteTarget by mutableStateOf<Nip17.Message?>(null)
    var sending by mutableStateOf(false)
    var loadingId by mutableStateOf<String?>(null)
    var showRequests by mutableStateOf(false)
    var showNewPrivate by mutableStateOf(false)
    var showNewGroup by mutableStateOf(false)
    /** Recorded on the list of chats: waits in "Send to" until it has somewhere to go. */
    data class PendingNote(val file: File, val seconds: Int)
    var sendToNote by mutableStateOf<PendingNote?>(null)
    /** Waits while someone new or a new group is picked from Send to. */
    var noteForNewChat by mutableStateOf<PendingNote?>(null)
    /** The group page (people and settings), by group id. */
    var groupInfo by mutableStateOf<String?>(null)
    var blocked by mutableStateOf<Set<String>>(emptySet())
    var follows by mutableStateOf<Set<String>>(emptySet())
    var scrollToBottomTick by mutableStateOf(0)
    /** "Catch up": new private notes, then new group notes, one chat after another. */
    var catchingUp by mutableStateOf(false)
    /** Plays a friend's clip in Follow (the app switches to Listen). */
    var onPlayFriendsClip: ((Nip17.Message) -> Unit)? = null
    /** Called when Catch up has played everything new (the app goes back to the feed). */
    var onCaughtUp: (() -> Unit)? = null
    /** Who a voice note is for, and what it answers. Decided when it's recorded. */
    data class NoteTarget(val groupId: String?, val peer: String?, val replyTo: String?, val aboutClip: String?)
    /** The open conversation, and the note being answered in it. */
    val openTarget get() = NoteTarget(groupId, peer, replyTarget?.id, replyTarget?.clipId)
    /** A note that couldn't be sent: kept on the phone until it's sent or deleted. */
    data class FailedNote(val file: File, val seconds: Int, val target: NoteTarget, val reason: String) {
        val groupId get() = target.groupId
        val peer get() = target.peer
    }
    var failedNote by mutableStateOf<FailedNote?>(null)

    val inConversation get() = peer != null || groupId != null

    fun signer() = keyManager.makePrivateSigner().getOrNull()
    /** Signed in through a signer app, which has to open each private note. */
    val usesSignerApp: Boolean get() = keyManager.loginMethod.value.let { it == LoginMethod.AMBER || it == LoginMethod.BUNKER }

    /** "Share with family": your own link. */
    var showShareMe by mutableStateOf(false)

    fun privateUnheard(follows: Set<String>, @Suppress("UNUSED_PARAMETER") blockList: BlockList) = store.unheardCount(follows, blocked)
    fun groupUnheard(follows: Set<String>, @Suppress("UNUSED_PARAMETER") blockList: BlockList) = store.groupUnheard(follows, blocked)

    fun refresh(force: Boolean = false) { scope.launch { signer()?.let { store.refresh(it, force) } } }

    private fun clear() { peer = null; groupId = null; currentId = null; replyTarget = null }

    /** Follow tab: back to the feed. */
    fun close(player: AudioPlayer) { if (isPlayingPrivate(player)) player.pause(); clear() }

    /** ‹ back: from a conversation to its list. */
    fun backToList(player: AudioPlayer) { catchingUp = false; close(player) }

    private fun hasNewVoice(list: List<Nip17.Message>) = list.any { it.isVoiceNote && store.isUnheard(it) }

    fun catchUpCount() = store.unheardCount(follows, blocked) + store.groupUnheard(follows, blocked)

    fun startCatchUp(player: AudioPlayer) { catchingUp = true; nextCatchUp(player) }

    /** Opens the next chat with new notes (private first, then groups); its new notes play in order. */
    fun nextCatchUp(player: AudioPlayer) {
        store.chats(follows, blocked).firstOrNull { it.peer !in store.mutedPeers && hasNewVoice(it.messages) }?.let { openChat(it.peer, player); return }
        store.groups(follows, blocked).firstOrNull { it.id !in store.mutedGroups && hasNewVoice(it.messages) }?.let { openGroup(it.id, player); return }
        catchingUp = false
        close(player)
        onCaughtUp?.invoke()
    }

    /** "3 NEW · PLAY ALL" in a chat. */
    fun playAllNew(player: AudioPlayer, onError: (String) -> Unit) {
        val firstNew = conversationMessages.firstOrNull { it.isVoiceNote && store.isUnheard(it) } ?: return
        play(firstNew, player, onError)
    }

    /** Opening the Private or Groups list. */
    fun openPage(player: AudioPlayer) {
        if (player.isFeedPlayback) player.pause()
        clear()
        refresh(force = true)
    }

    fun isPlayingPrivate(player: AudioPlayer) = player.state.value.currentPostId.startsWith(KEY)

    fun openChat(p: String, player: AudioPlayer, autoplay: Boolean = true) {
        if (player.isFeedPlayback) player.pause()
        groupId = null; replyTarget = null; peer = p
        start(store.conversation(p)?.messages.orEmpty(), player, autoplay)
    }

    /** `autoplay = false` when looking inside a group before joining: nothing plays until tapped. */
    fun openGroup(id: String, player: AudioPlayer, autoplay: Boolean = true) {
        if (player.isFeedPlayback) player.pause()
        peer = null; replyTarget = null; groupId = id
        start(store.group(id, blocked)?.messages.orEmpty(), player, autoplay)
    }

    /** The oldest unheard voice note goes in the cassette and plays; with nothing new, the newest waits there. */
    private fun start(newestFirst: List<Nip17.Message>, player: AudioPlayer, autoplay: Boolean = true) {
        val voice = newestFirst.filter { it.isVoiceNote }
        val firstNew = if (autoplay) voice.reversed().firstOrNull(store::isUnheard) else null
        if (firstNew != null) { currentId = firstNew.id; play(firstNew, player, null) } else currentId = voice.firstOrNull()?.id
    }

    /** The open conversation, oldest first (newest at the bottom, like a chat). */
    val conversationMessages: List<Nip17.Message>
        get() = groupId?.let { store.group(it, blocked)?.messages.orEmpty().reversed() }
            ?: peer?.let { store.conversation(it)?.messages.orEmpty().reversed() } ?: emptyList()

    /** Plays a private note: decrypted from this phone, downloaded first only when tapped. */
    fun play(m: Nip17.Message, player: AudioPlayer, onError: ((String) -> Unit)?) {
        currentId = m.id
        val key = KEY + m.id
        val local = store.localFile(m.id)
        if (player.state.value.currentPostId == key) { player.togglePlayPause(); return }
        loadingId = m.id
        scope.launch {
            try {
                val f = store.audioFile(m)
                player.toggle(Uri.fromFile(f).toString(), key)
                store.markHeard(m)
            } catch (e: Exception) {
                onError?.invoke("This note couldn't be played")
            } finally {
                if (loadingId == m.id) loadingId = null
            }
            @Suppress("UNUSED_EXPRESSION") local
        }
    }

    /** When a private note ends, the next unheard one in the same conversation plays. */
    fun playNextUnheard(player: AudioPlayer) {
        val current = currentId ?: return
        if (!inConversation) return
        val list = conversationMessages
        val i = list.indexOfFirst { it.id == current }
        if (i < 0) return
        val next = list.drop(i + 1).firstOrNull { it.isVoiceNote && store.isUnheard(it) }
        if (next != null) play(next, player, null) else if (catchingUp) nextCatchUp(player)
    }

    /** Opens the chat or group and sends the note there. */
    fun sendNote(note: PendingNote, peer: String?, groupId: String?, player: AudioPlayer, onResult: (String?) -> Unit) {
        if (groupId != null) openGroup(groupId, player, autoplay = false) else if (peer != null) openChat(peer, player, autoplay = false)
        sendRecorded(note.file, note.seconds, NoteTarget(groupId, peer, null, null), onResult)
    }

    /**
     * Encrypts, uploads and sends what was just recorded. Only ever to [target], never to whichever
     * chat is open by now.
     */
    fun sendRecorded(file: File, seconds: Int, target: NoteTarget, onResult: (String?) -> Unit) {
        failedNote = null
        sending = true
        var keep = false
        scope.launch {
            try {
                val signer = signer() ?: throw IllegalStateException("Sign in to send private notes.")
                val group = target.groupId?.let { store.group(it, blocked) }
                if (group != null) store.sendGroupNote(file, seconds, group, target.replyTo, signer)
                else if (target.groupId == null && target.peer != null) store.sendVoiceNote(file, seconds, listOf(target.peer), replyTo = target.replyTo, aboutClip = target.aboutClip, signer = signer)
                else throw IllegalStateException("This chat can't be found any more.")
                if (replyTarget?.id == target.replyTo) replyTarget = null
                scrollToBottomTick++
                onResult(null)
            } catch (e: Exception) {
                keep = true
                failedNote = FailedNote(file, seconds, target, e.message ?: "Check your connection.")
                onResult(null)
            } finally {
                sending = false
                if (!keep) file.delete()
            }
        }
    }

    companion object {
        /** Player key prefix for private notes, so the feed never mistakes them for its clips. */
        const val KEY = "pn:"
    }
}

@Composable
fun rememberMPPrivateArea(pubkey: String, signedIn: Boolean): MPPrivateArea {
    val store: PrivateChatStore = koinInject()
    val keyManager: KeyManager = koinInject()
    val blockList: BlockList = koinInject()
    val scope = rememberCoroutineScope()
    val area = remember { MPPrivateArea(store, keyManager, blockList, scope) }
    val blocked by blockList.blocked.collectAsState()
    area.blocked = blocked
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(pubkey, signedIn) {
        if (!signedIn || pubkey.isEmpty()) return@LaunchedEffect
        store.configure(pubkey)
        // New notes every 90 seconds while the app is on screen, and at once on coming back.
        // With another app in front an alert tells about them.
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (isActive) {
                area.signer()?.let { runCatching { store.refresh(it) } }
                delay(90_000)
            }
        }
    }
    return area
}

// ── The page ──

@Composable
fun MPPrivatePage(
    area: MPPrivateArea, mode: String, top: Dp, player: AudioPlayer, follows: Set<String>,
    onPerson: (MPPerson) -> Unit, onReport: (MPReportTarget) -> Unit, onSignIn: () -> Unit
) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val store = area.store
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val listState = rememberLazyListState()

    // The next unheard note plays when one ends. Watched here, not drawn, so the page doesn't
    // redraw on every tick of the note's position.
    LaunchedEffect(player) {
        var wasPlayingKey: String? = null
        player.state.collect { playback ->
            val key = playback.currentPostId
            if (playback.isPlaying && key.startsWith(MPPrivateArea.KEY)) wasPlayingKey = key
            else if (!playback.isPlaying && wasPlayingKey == key && playback.progress >= 0.97f) {
                wasPlayingKey = null
                area.playNextUnheard(player)
            }
        }
    }
    val messages = area.conversationMessages
    LaunchedEffect(area.peer, area.groupId, messages.size, area.scrollToBottomTick) {
        if (area.inConversation) { delay(150); listState.scrollToItem(maxOf(0, listState.layoutInfo.totalItemsCount - 1)) }
        else listState.scrollToItem(0)
    }
    BackHandler(area.inConversation) { area.backToList(player) }

    Box(Modifier.fillMaxSize()) {
        // Looking inside a group before joining adds a Join / Leave bar under the title.
        val invite = area.groupId?.let { store.group(it, area.blocked) }?.takeIf { store.isGroupInvite(it, follows) }
        val barHeight = if (!area.inConversation) 0.dp else if (invite != null) 128.dp else 62.dp
        LazyColumn(
            Modifier.fillMaxSize(), listState,
            contentPadding = PaddingValues(top = top + barHeight + 8.dp, bottom = bottomInset + 200.dp)
        ) {
            when {
                area.inConversation -> conversationItems(area, messages, player, palette, onReport) { toasts.show(it, ToastType.Error) }
                else -> item("chats") { ChatsList(area, follows, player) }
            }
        }
        if (area.inConversation) {
            ConversationBar(area, player, invite, Modifier.padding(top = top).height(barHeight), onReport)
        }
        // Bottom of Private and Groups: hold to talk in a conversation, or start one from a list.
        Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp).padding(bottom = bottomInset + 100.dp)) {
            if (area.inConversation) {
                val name = area.groupId?.let { store.group(it, area.blocked)?.name } ?: area.peer?.let(store::firstName) ?: ""
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                area.failedNote?.takeIf { it.groupId == area.groupId && (it.groupId != null || it.peer == area.peer) }?.let { failed ->
                    // "Couldn't send · Delete · Retry", above the talk button of the chat it belongs to.
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(palette.background.copy(alpha = 0.95f))
                            .border(1.dp, Color(0xFFFF8A80).copy(alpha = 0.5f), RoundedCornerShape(14.dp)).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Outlined.ErrorOutline, null, tint = Color(0xFFFF8A80), modifier = Modifier.size(18.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Couldn't send your note", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
                            Text(failed.reason, fontSize = 12.sp, color = palette.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Box(Modifier.heightIn(min = 44.dp).mpTap(label = "Delete") { failed.file.delete(); area.failedNote = null }.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                            Text("Delete", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.secondaryText)
                        }
                        Box(Modifier.heightIn(min = 44.dp).mpTap(label = "Retry") { area.sendRecorded(failed.file, failed.seconds, failed.target) {} }.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                            Text("Retry", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = palette.signal)
                        }
                    }
                }
                // Fixed here, so a note always goes to the chat it was recorded in, even if you've left it.
                val to = area.openTarget
                key(area.groupId.orEmpty() + area.peer.orEmpty()) {
                    MPHoldToTalkBar(
                        title = "Hold to talk to $name",
                        replyingTo = area.replyTarget?.let { "${store.firstName(it.sender)} · ${if (it.clipId == null) it.summary else it.title ?: "Clip for friends"}" },
                        isSending = area.sending,
                        onStart = { if (player.state.value.isPlaying) player.pause() },
                        onCancelReply = { area.replyTarget = null },
                        onRecorded = { file, seconds -> area.sendRecorded(file, seconds, to) { err -> if (err != null) toasts.show(err, ToastType.Error) } },
                        onTooShort = { toasts.show("Keep holding the button while you talk", ToastType.Info) }
                    )
                }
                }
            } else {
                // Record first, then choose who gets it.
                key("chats-list") {
                    MPHoldToTalkBar(
                        title = "Hold to talk", replyingTo = null, isSending = area.sending, asksWho = true,
                        onStart = { if (player.state.value.isPlaying) player.pause() },
                        onCancelReply = {},
                        onRecorded = { file, seconds -> area.sendToNote = MPPrivateArea.PendingNote(file, seconds) },
                        onTooShort = { toasts.show("Keep holding the button while you talk", ToastType.Info) }
                    )
                }
            }
        }
    }
}

@Composable
private fun key(value: String, content: @Composable () -> Unit) = androidx.compose.runtime.key(value) { content() }

/** A dashed rounded outline. */
fun Modifier.dashedBorder(color: Color, radius: Dp, width: Dp = 1.5.dp): Modifier = this.then(
    Modifier.drawWithContentDashed(color, radius, width)
)

private fun Modifier.drawWithContentDashed(color: Color, radius: Dp, width: Dp) = this.drawBehind {
    val r = radius.toPx()
    drawRoundRect(
        color, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        style = Stroke(width.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
    )
}

// ── Lists ──

/** Speak → Chats: groups and private chats in one list, newest first. Requests and group invites sit at the top. */
@Composable
private fun ChatsList(area: MPPrivateArea, follows: Set<String>, player: AudioPlayer) {
    val palette = LocalMPPalette.current
    val store = area.store
    val chats = store.chats(follows, area.blocked)
    val groups = store.groups(follows, area.blocked)
    val invites = store.groupInvites(follows, area.blocked)
    val waiting = store.requests(follows, area.blocked).size
    val joins = store.joinRequests(area.blocked)
    val askedRows = store.waitingToJoin(area.blocked)
    val joined = store.joinedFromLinks(area.blocked)
    val noteLinks = store.waitingNoteLinks()
    val rows = (groups.map { Triple(it.latest?.createdAt ?: store.localGroups[it.id]?.updatedAt ?: 0L, it as Any, "g" + it.id) } + chats.map { Triple(it.latest.createdAt, it as Any, "p" + it.peer) })
        .sortedByDescending { it.first }
    val clips = store.friendsClips(area.blocked).filter(store::isUnheard)
    Column(Modifier.padding(horizontal = 14.dp)) {
        // Above everything, so an alert about a friend's clip never leads nowhere.
        TurnOnRow()
        clips.lastOrNull()?.let { FriendsClipsRow(store, it, clips.size) { area.onPlayFriendsClip?.invoke(it) } }
        if (clips.isEmpty() && rows.isEmpty() && invites.isEmpty() && waiting == 0 && joins.isEmpty() && askedRows.isEmpty() && joined.isEmpty() && noteLinks.isEmpty()) {
            // "No chats" only once the inbox was really read.
            if (store.isLoading && !store.hasChecked) Checking()
            else if (store.couldNotCheck && !store.hasChecked)
                Text(if (area.usesSignerApp) "Couldn't open your chats. Your signer app may need you to allow MiniPod to read private notes. MiniPod will try again in a moment."
                    else "Couldn't check your chats. MiniPod will try again in a moment.", fontSize = 14.5.sp, color = LocalMPPalette.current.secondaryText,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 60.dp))
            else Welcome(onShareMe = { area.showShareMe = true }) { area.noteForNewChat = null; area.showNewGroup = true }
            return@Column
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(Icons.Outlined.Lock, null, tint = palette.secondaryText, modifier = Modifier.size(13.dp))
            Text("Only the people in a chat can hear it.", fontSize = 12.5.sp, color = palette.secondaryText, modifier = Modifier.weight(1f))
            NewGroupButton(big = false) { area.noteForNewChat = null; area.showNewGroup = true }
        }
        if (waiting > 0) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(16.dp))
                    .background(palette.signal.copy(alpha = 0.08f)).border(1.dp, palette.signal.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                    .mpTap(label = "Requests, $waiting waiting") { area.showRequests = true }.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(Modifier.size(42.dp).dashedBorder(palette.signal, 21.dp, 1.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Inbox, null, tint = palette.signal, modifier = Modifier.size(19.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text("Requests", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
                    Text(if (waiting == 1) "1 new person sent you a note" else "$waiting new people sent you notes", fontSize = 13.5.sp, color = palette.secondaryText)
                }
                Icon(Icons.Outlined.ChevronRight, null, tint = palette.secondaryText, modifier = Modifier.size(18.dp))
            }
        }
        joins.forEach { JoinRequestCard(area, it) }
        joined.forEach { m -> key("joined" + m.id) { JoinedCard(area, m, player) } }
        noteLinks.forEach { l -> key("link" + l.id) { NoteLinkRow(area, l) } }
        askedRows.forEach { (id, a) ->
            key("asked$id") {
                ListRow(face = { MPGroupIconCircle(46.dp) }, title = a.name, summary = "Asked to join · ${store.firstName(a.from)} will add you",
                    time = "", unheard = false, isGroup = true) {}
            }
        }
        invites.forEach { invite ->
            Column(
                Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, palette.rim, RoundedCornerShape(16.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MPGroupIconCircle(42.dp)
                    Column {
                        Text(invite.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${store.firstName(invite.creator)} added you · ${invite.members.size} people", fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 1)
                    }
                }
                Row(Modifier.padding(start = 54.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("Join", primary = true) { store.joinGroup(invite) }
                    // See who's in it and play its notes first. Nobody is told you looked.
                    SmallButton("Look inside") { area.openGroup(invite.id, player, autoplay = false) }
                    SmallButton("Leave") { store.leave(invite) }
                }
            }
        }
        rows.forEach { (_, row, _) ->
            if (row is PrivateChatStore.Group) {
                val g = row
                val unheard = if (g.id in store.mutedGroups) 0 else g.messages.count(store::isUnheard)
                val last = g.latest?.let { "${store.firstName(it.sender)}: ${if (it.isVoiceNote) "voice note" else it.text.orEmpty()}" } ?: "No notes yet"
                ListRow(
                    face = { MPGroupIconCircle(46.dp) },
                    title = g.name, summary = "${peopleCount(g.members.size)} · $last", time = g.latest?.age.orEmpty(), unheard = unheard > 0, isGroup = true
                ) { area.openGroup(g.id, player) }
            } else if (row is PrivateChatStore.Conversation) {
                val chat = row
                val unheard = if (chat.peer in store.mutedPeers) 0 else chat.messages.count(store::isUnheard)
                ListRow(
                    face = { MPAvatar(store.name(chat.peer), store.avatar(chat.peer), size = 46.dp) },
                    title = store.name(chat.peer),
                    summary = if (unheard > 1) "$unheard new voice notes" else (if (chat.latest.sender == store.myPubkey) "You: " else "") + chat.latest.summary,
                    time = chat.latest.age, unheard = unheard > 0, isGroup = false
                ) { area.openChat(chat.peer, player) }
            }
        }
    }
}

/** "Sam wants to join Book club": from a link you made. Only someone in the group can add them. */
@Composable
private fun JoinRequestCard(area: MPPrivateArea, request: PrivateChatStore.JoinRequest) {
    val palette = LocalMPPalette.current
    val store = area.store
    val toasts = LocalToastStore.current
    val scope = rememberCoroutineScope()
    val m = request.message
    val g = request.group
    var askShare by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(m.sender) { store.loadProfiles(listOf(m.sender)) }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, palette.rim, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MPAvatar(store.name(m.sender), store.avatar(m.sender), size = 42.dp)
            Column {
                Text(store.name(m.sender), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Wants to join ${g.name} · from your link", fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.padding(start = 54.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallButton("Add", primary = true) {
                if (g.members.size >= Nip17.MAX_PARTICIPANTS) { store.doneWithJoin(m.id); toasts.show("This group is full.", ToastType.Error); return@SmallButton }
                val hasNotes = !g.id.startsWith("room:") && g.messages.any { it.isVoiceNote }
                store.addMembers(listOf(m.sender), g)
                if (hasNotes) askShare = listOf(m.sender) else { store.doneWithJoin(m.id); toasts.show("Added. They join with your next note", ToastType.Success) }
            }
            SmallButton("Not now") { store.doneWithJoin(m.id) }
        }
    }
    MPChoiceSheet(askShare, { askShare = null; store.doneWithJoin(m.id) }, { "Share earlier notes?" }, { "They'll see they came from you." }) { people ->
        fun share(last: Int?) {
            scope.launch {
                val signer = area.signer() ?: return@launch
                runCatching { store.shareEarlierNotes(g.id, people, last, signer, area.blocked) }
                    .onSuccess { n -> if (n > 0) toasts.show(if (n == 1) "Shared 1 earlier note" else "Shared $n earlier notes", ToastType.Success) }
                    .onFailure { toasts.show(it.message ?: "Couldn't share the earlier notes", ToastType.Error) }
            }
        }
        listOf(MPChoice("No") { toasts.show("Added. They join with your next note", ToastType.Success) }, MPChoice("Last 20") { share(20) }, MPChoice("All") { share(null) })
    }
}

private fun peopleCount(n: Int) = if (n == 1) "Only you" else "$n people"

/** "Amina joined from your link": the quickest moment to say hello or make them a friend. */
@Composable
private fun JoinedCard(area: MPPrivateArea, m: Nip17.Message, player: AudioPlayer) {
    val palette = LocalMPPalette.current
    val store = area.store
    val toasts = LocalToastStore.current
    val scope = rememberCoroutineScope()
    val friends: net.minipod.android.core.nostr.FriendList = org.koin.compose.koinInject()
    val person = m.sender
    LaunchedEffect(person) { store.loadProfiles(listOf(person)) }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, palette.rim, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MPAvatar(store.name(person), store.avatar(person), size = 42.dp)
            Column(Modifier.weight(1f)) {
                Text(store.name(person), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Joined from your link", fontSize = 13.5.sp, color = palette.secondaryText)
            }
            Box(Modifier.size(44.dp).mpTap(label = "Dismiss") { store.doneWithJoin(m.id) }, contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Close, null, tint = palette.secondaryText, modifier = Modifier.size(18.dp))
            }
        }
        Row(Modifier.padding(start = 54.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallButton("Say hello", primary = true) { store.doneWithJoin(m.id); store.acceptPerson(person); area.openChat(person, player) }
            if (person !in friends.friends) SmallButton("Add to Friends") {
                scope.launch {
                    runCatching { friends.add(listOf(person)) }
                        .onSuccess { store.acceptPerson(person); toasts.show("Added to Friends", ToastType.Success) }
                        .onFailure { toasts.show(it.message ?: "Couldn't save your friends. Try again.", ToastType.Error) }
                }
            }
        }
    }
}

/** A voice note sent as a link that nobody has answered yet. */
@Composable
private fun NoteLinkRow(area: MPPrivateArea, link: net.minipod.android.core.InviteBook.Made) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    var choosing by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, palette.rim, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.size(42.dp).clip(CircleShape).background(palette.signal.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Link, null, tint = palette.signal, modifier = Modifier.size(19.dp))
        }
        Column(Modifier.weight(1f)) {
            Text("Voice note link · ${mpClock(link.note?.duration ?: 0)}", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("No reply yet · ends in ${link.daysLeft} day${if (link.daysLeft == 1) "" else "s"}", fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 1)
        }
        SmallButton("Manage") { choosing = true }
    }
    MPChoiceSheet(true.takeIf { choosing }, { choosing = false }, { "Voice note link" }, { "It ends when they reply, or after 7 days." }) {
        listOf(
            MPChoice("Share again") { mpShare(context, link.message()) },
            MPChoice("Switch off") { area.store.stopLink(link.id); toasts.show("Link switched off", ToastType.Success) }
        )
    }
}

/** "New clip from Amina · Plays in Follow". */
@Composable
private fun FriendsClipsRow(store: PrivateChatStore, first: Nip17.Message, count: Int, onPlay: () -> Unit) {
    val palette = LocalMPPalette.current
    val name = store.firstName(first.sender)
    val title = if (count == 1) "New clip from $name" else "$count new clips from friends"
    Row(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(16.dp))
            .background(palette.signal.copy(alpha = 0.08f)).border(1.dp, palette.signal.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .mpTap(label = "$title. Plays in Follow", onClick = onPlay).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        MPAvatar(store.name(first.sender), store.avatar(first.sender), size = 42.dp)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Plays in Follow", fontSize = 13.5.sp, color = palette.secondaryText)
        }
        Icon(Icons.Filled.PlayArrow, null, tint = palette.signal, modifier = Modifier.size(20.dp))
    }
}

/** A group's picture: the same group sign for every group, so it never looks like one person's chat. */
@Composable
fun MPGroupIconCircle(size: Dp) {
    val palette = LocalMPPalette.current
    Box(
        Modifier.size(size).clip(CircleShape).background(palette.signal.copy(alpha = 0.14f))
            .border(1.dp, palette.signal.copy(alpha = 0.35f), CircleShape),
        contentAlignment = Alignment.Center
    ) { Icon(Icons.Filled.Group, null, tint = palette.signal, modifier = Modifier.size(size * 0.44f)) }
}

@Composable
private fun ListRow(face: @Composable () -> Unit, title: String, summary: String, time: String, unheard: Boolean, isGroup: Boolean, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Column {
        Row(
            Modifier.fillMaxWidth().mpTap(label = "$title, $summary, $time${if (unheard) ", unheard" else ""}", onClick = onClick)
                .padding(vertical = 11.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.width(54.dp)) { face() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(if (isGroup) Icons.Outlined.Group else Icons.Outlined.MicNone, null, tint = if (unheard) palette.text else palette.secondaryText, modifier = Modifier.size(12.dp))
                    Text(summary, fontSize = 14.sp, color = if (unheard) palette.text else palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(time, fontSize = 12.5.sp, color = palette.secondaryText)
                Box(Modifier.size(10.dp).then(if (unheard) Modifier.shadow(4.dp, CircleShape, ambientColor = palette.signal, spotColor = palette.signal) else Modifier)
                    .clip(CircleShape).background(if (unheard) palette.signal else Color.Transparent))
            }
        }
        MPDivider()
    }
}

@Composable
private fun Checking() {
    val palette = LocalMPPalette.current
    Column(Modifier.fillMaxWidth().padding(top = 60.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), color = palette.signal, strokeWidth = 2.dp)
        Text("Checking for your chats…", fontSize = 14.5.sp, color = palette.secondaryText)
    }
}

/** First time: three short lines instead of an empty page. */
@Composable
private fun Welcome(onShareMe: () -> Unit, onNewGroup: () -> Unit) {
    val palette = LocalMPPalette.current
    val steps = listOf("Start a chat with one person or a group.", "Hold the button and talk. Let go to send.", "Notes from people you don't follow wait in Requests.")
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(66.dp).clip(CircleShape).background(palette.signal.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Lock, null, tint = palette.signal, modifier = Modifier.size(26.dp))
        }
        Text("Your chats", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = palette.hiText)
        Text("Voice notes for one person or a small group. Only they can hear them.", fontSize = 14.5.sp, color = palette.secondaryText, textAlign = TextAlign.Center)
        Column(Modifier.padding(top = 14.dp)) {
            steps.forEachIndexed { i, step ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(26.dp).clip(CircleShape).background(palette.signal), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = palette.onSignal)
                    }
                    Text(step, fontSize = 14.5.sp, color = palette.text, modifier = Modifier.weight(1f))
                }
                MPDivider()
            }
        }
        NewGroupButton(big = true, modifier = Modifier.padding(top = 10.dp), onClick = onNewGroup)
        MPGlassButton("Share with family", icon = Icons.Outlined.Share, onClick = onShareMe)
    }
}

/** Starts a group with just a name: no note to record first, people can come later. */
@Composable
private fun NewGroupButton(big: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(
        modifier.heightIn(min = 44.dp).clip(CircleShape).mpTap(label = "New group", onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.height(if (big) 44.dp else 32.dp).border(1.dp, palette.signal.copy(alpha = 0.6f), CircleShape)
                .padding(horizontal = if (big) 18.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(Icons.Outlined.People, null, tint = palette.signal, modifier = Modifier.size(if (big) 18.dp else 15.dp))
            Text("New group", fontSize = if (big) 15.5.sp else 13.sp, fontWeight = FontWeight.SemiBold, color = palette.signal)
        }
    }
}

/** Overlapping faces for a group. */
@Composable
fun MPGroupFaces(store: PrivateChatStore, members: List<String>, size: Dp = 26.dp) {
    Box(Modifier.width(if (members.size > 1) size * 1.7f else size)) {
        members.take(2).forEachIndexed { i, pk ->
            Box(Modifier.offset(x = size * 0.7f * i).clip(CircleShape).background(Color.Black).padding(2.dp)) {
                MPAvatar(store.name(pk), store.avatar(pk), size = size - 4.dp)
            }
        }
    }
}

@Composable
private fun SmallButton(title: String, primary: Boolean = false, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Box(
        Modifier.heightIn(min = 34.dp).clip(RoundedCornerShape(11.dp))
            .background(if (primary) palette.signal else palette.idleButton.copy(alpha = 0.25f))
            .mpTap(label = title, onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) { Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = if (primary) palette.onSignal else palette.text) }
}

// ── Conversation ──

/** Looking inside a group before joining: who added you, and Join or Leave. Nobody is told you looked. */
@Composable
private fun InviteBar(area: MPPrivateArea, invite: PrivateChatStore.Group, player: AudioPlayer) {
    val palette = LocalMPPalette.current
    Box(Modifier.fillMaxWidth().height(66.dp).background(palette.signal.copy(alpha = 0.08f))) {
        Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("${area.store.firstName(invite.creator)} added you", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1)
                Text("You haven't joined yet. Nobody is told you looked.", fontSize = 12.5.sp, color = palette.secondaryText, maxLines = 2)
            }
            SmallButton("Join", primary = true) { area.store.joinGroup(invite) }
            SmallButton("Leave") { area.store.leave(invite); area.backToList(player) }
        }
        MPDivider(Modifier.align(Alignment.BottomCenter))
    }
}

/** ‹ back, who it's with (Private or Group), and ··· for the rest. */
@Composable
private fun ConversationBar(area: MPPrivateArea, player: AudioPlayer, invite: PrivateChatStore.Group?, modifier: Modifier, onReport: (MPReportTarget) -> Unit) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val store = area.store
    val g = area.groupId?.let { store.group(it, area.blocked) }
    var menu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().background(palette.background)) {
    Box(Modifier.fillMaxWidth().height(62.dp)) {
        Row(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(40.dp).mpTap(label = "Back to chats") { area.backToList(player) }, contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, tint = palette.text, modifier = Modifier.size(22.dp))
            }
            // A group's name opens its people and settings.
            val title = Modifier.weight(1f).then(if (g != null && invite == null) Modifier.mpTap(label = "${g.name}, people and settings") { area.groupInfo = g.id } else Modifier)
            Row(title, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (g != null) MPGroupIconCircle(38.dp)
                else area.peer?.let { MPAvatar(store.name(it), store.avatar(it), size = 38.dp) }
                Column(Modifier.weight(1f)) {
                    Text(g?.name ?: area.peer?.let(store::name).orEmpty(), fontSize = 17.sp, fontWeight = FontWeight.Bold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(if (g == null) Icons.Filled.Lock else Icons.Outlined.Group, null, tint = palette.signal, modifier = Modifier.size(11.dp))
                        Text(g?.let { "Group · ${peopleCount(it.members.size)}" } ?: "Only you two can hear this", fontSize = 12.5.sp, color = palette.secondaryText)
                    }
                }
            }
            // Playback speed for voice notes (1×, 1.25×, 1.5×, 2×).
            val rate = player.state.collectAsState().value.playbackRate
            val rateText = if (rate == 1f) "1×" else if (rate == 2f) "2×" else "${rate}×"
            Box(
                Modifier.heightIn(min = 36.dp).widthIn(min = 44.dp).clip(CircleShape)
                    .border(1.dp, if (rate == 1f) palette.rim else palette.signal, CircleShape)
                    .mpTap(label = "Playback speed $rateText") { player.cyclePlaybackRate() },
                contentAlignment = Alignment.Center
            ) { Text(rateText, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (rate == 1f) palette.text else palette.signal) }
            Box(Modifier.size(36.dp).clip(CircleShape).border(1.dp, palette.rim, CircleShape).mpTap(label = "More") { menu = !menu }, contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.MoreHoriz, null, tint = palette.text, modifier = Modifier.size(18.dp))
            }
        }
        MPDivider(Modifier.align(Alignment.BottomCenter))
    }
    if (invite != null) InviteBar(area, invite, player)
    }
    if (menu) {
        val items = if (g != null) listOf(
            MPMenuItem("People and settings", Icons.Outlined.Group) { menu = false; area.groupInfo = g.id },
            MPMenuItem(if (g.id in store.mutedGroups) "Unmute" else "Mute", Icons.Outlined.NotificationsOff) { menu = false; store.toggleMute(g) }
        ) else area.peer?.let { peer ->
            listOf(
                MPMenuItem(if (peer in store.mutedPeers) "Unmute" else "Mute", Icons.Outlined.NotificationsOff) { menu = false; store.toggleMute(peer) },
                MPMenuItem("Block", Icons.Outlined.Block, destructive = true) {
                    menu = false
                    area.blockList.block(peer)
                    toasts.show("Blocked ${store.name(peer)}", ToastType.Info)
                    area.backToList(player)
                },
                MPMenuItem("Report", Icons.Outlined.Flag, destructive = true) { menu = false; onReport(MPReportTarget(peer, store.name(peer), null)) }
            )
        }.orEmpty()
        Box(Modifier.fillMaxSize().mpTap(label = "Close menu", role = null) { menu = false }) {
            MPDropdownMenu(items, Modifier.align(Alignment.TopEnd).padding(top = 120.dp, end = 12.dp), width = 240.dp)
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.conversationItems(
    area: MPPrivateArea, messages: List<Nip17.Message>, player: AudioPlayer, palette: MPPalette,
    onReport: (MPReportTarget) -> Unit, onError: (String) -> Unit
) {
    val store = area.store
    val g = area.groupId?.let { store.group(it, area.blocked) }
    if (messages.isEmpty()) {
        item("empty") {
            Column(Modifier.fillMaxWidth().padding(top = 70.dp, start = 30.dp, end = 30.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(if (g == null) Icons.Outlined.Lock else Icons.Outlined.Group, null, tint = palette.signal, modifier = Modifier.size(24.dp))
                val nobody = (g?.members?.size ?: 2) < 2
                Text(if (nobody) "Nobody here yet" else "No notes yet", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
                Text(if (nobody) "Tap the group's name to add people or invite them by link." else if (g == null) "Hold the button below and say hello." else "Hold the button below. Everyone in the group hears it.",
                    fontSize = 14.5.sp, color = palette.secondaryText, textAlign = TextAlign.Center)
            }
        }
        return
    }
    val firstNewId = messages.firstOrNull(store::isUnheard)?.id
    messages.forEach { m ->
        g?.lines?.filter { it.beforeMessageId == m.id }?.forEach { line ->
            item("line-${m.id}-${line.text}") {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Group, null, tint = palette.secondaryText, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(line.text + " · " + mpAge(line.createdAt), fontSize = 13.sp, color = palette.secondaryText)
                }
            }
        }
        if (m.id == firstNewId && m.id != area.currentId) item("new-${m.id}") {
            val newCount = messages.count { it.isVoiceNote && store.isUnheard(it) }
            if (newCount > 1 && !area.isPlayingPrivate(player)) {
                // "3 NEW · PLAY ALL": plays the new notes one after another.
                Box(Modifier.fillMaxWidth().padding(bottom = 8.dp), contentAlignment = Alignment.Center) {
                    Row(
                        Modifier.heightIn(min = 34.dp).clip(CircleShape).background(palette.signal)
                            .mpTap(label = "Play all $newCount new notes") { area.playAllNew(player, onError) }.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Filled.PlayArrow, null, tint = palette.onSignal, modifier = Modifier.size(14.dp))
                        Text("$newCount NEW · PLAY ALL", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                            letterSpacing = 1.2.sp, color = palette.onSignal)
                    }
                }
            } else {
                Text("● NEW", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, letterSpacing = 1.4.sp,
                    color = palette.signal, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
            }
        }
        item(m.id) {
            NoteBubble(area, m, messages, player, onReport, onError)
        }
    }
    // "Amina added Sam and shared earlier notes", after the last note.
    g?.lines?.filter { it.beforeMessageId == "end" }?.forEach { line ->
        item("line-end-${line.text}-${line.createdAt}") {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Group, null, tint = palette.secondaryText, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(5.dp))
                Text(line.text + " · " + mpAge(line.createdAt), fontSize = 13.sp, color = palette.secondaryText)
            }
        }
    }
}

/** Heart, Zap and Save for a private note or a friend's clip: only its people hear of them. */
fun mpPrivateActions(area: MPPrivateArea, m: Nip17.Message, scope: CoroutineScope, toasts: net.minipod.android.presentation.components.ToastStore): List<MPAction> {
    val store = area.store
    val hearts = store.hearts[m.reactionKey]?.size ?: 0
    val liked = store.hasHeart(m)
    val saved = m.id in store.saved
    val actions = listOf(
        MPAction("like", MPIcons.like, MPIcons.liked, hearts, liked, if (liked) "Remove heart" else "Heart") {
            // Your own Friends clip went to each friend apart, so there's nobody to tell.
            if (m.clipId != null && m.sender == store.myPubkey) toasts.show("Hearts from your friends show here", ToastType.Info)
            else scope.launch {
                val signer = area.signer() ?: return@launch
                if (!store.toggleHeart(m, signer)) toasts.show("The heart couldn't be sent", ToastType.Error)
            }
        },
        MPAction("zap", MPIcons.zap, MPIcons.zapped, store.zapSats(m).toInt(), store.hasZapped(m), "Zap, ${store.zapSats(m)} sats") {
            if (m.sender == store.myPubkey) toasts.show("You can't zap your own note", ToastType.Info) else area.zapTarget = m
        },
        MPAction("save", MPIcons.save, MPIcons.saved, 0, saved, if (saved) "Saved on this phone" else "Save on this phone") {
            store.toggleSaved(m)
            toasts.show(if (saved) "Removed from saved" else "Saved on this phone only", ToastType.Success)
        }
    )
    if (m.clipId == null || m.sender != store.myPubkey) return actions
    // Nobody else can heart or zap a clip that's only yours.
    return (if (store.isOnlyMe(m)) actions.filter { it.id == "save" } else actions) + MPAction("delete", Icons.Outlined.DeleteOutline, label = "Delete clip") { area.deleteTarget = m }
}

/** Reply, Heart, Save and Report for one note (hold a note to open it). */
@Composable
private fun NoteMenu(area: MPPrivateArea, m: Nip17.Message, onReport: (MPReportTarget) -> Unit, onDismiss: () -> Unit) {
    val store = area.store
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val scope = rememberCoroutineScope()
    val mine = m.sender == store.myPubkey
    val items = buildList {
        add(MPMenuItem("Reply", Icons.AutoMirrored.Outlined.Reply) { onDismiss(); area.replyTarget = m })
        if (!m.fromInvite) add(MPMenuItem(if (store.hasHeart(m)) "Remove heart" else "Heart", MPIcons.like) {
            onDismiss()
            scope.launch {
                val signer = area.signer() ?: return@launch
                if (!store.toggleHeart(m, signer)) toasts.show("The heart couldn't be sent", ToastType.Error)
            }
        })
        if (!mine && !m.fromInvite) add(MPMenuItem("Zap", MPIcons.zap) { onDismiss(); area.zapTarget = m })
        add(MPMenuItem(if (m.id in store.saved) "Remove from saved" else "Save on this phone", MPIcons.save) { onDismiss(); store.toggleSaved(m) })
        if (m.isVoiceNote) {
            val noteText = net.minipod.android.core.audio.VoiceNoteText
            if (noteText.texts.containsKey(m.id)) add(MPMenuItem("Hide text", Icons.Outlined.Subject) { onDismiss(); noteText.hide(m.id) })
            else add(MPMenuItem("Show text", Icons.Outlined.Subject) {
                onDismiss()
                // Made on this phone; nothing is sent anywhere.
                scope.launch {
                    runCatching { noteText.make(context, m.id, store.audioFile(m)) }
                        .onFailure { toasts.show(it.message ?: "The text couldn't be made.", ToastType.Info) }
                }
            })
        }
        if (!mine) add(MPMenuItem("Report", Icons.Outlined.Flag, destructive = true) { onDismiss(); onReport(MPReportTarget(m.sender, store.name(m.sender), null)) })
    }
    androidx.compose.ui.window.Popup(alignment = Alignment.Center, onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.PopupProperties(focusable = true)) {
        MPDropdownMenu(items, width = 240.dp)
    }
}

/** A note in the chat: theirs on the left with face and name, yours orange on the right. */
@Composable
private fun NoteBubble(
    area: MPPrivateArea, m: Nip17.Message, messages: List<Nip17.Message>, player: AudioPlayer,
    onReport: (MPReportTarget) -> Unit, onError: (String) -> Unit
) {
    val palette = LocalMPPalette.current
    val store = area.store
    val mine = m.sender == store.myPubkey
    val repliedTo = m.replyTo?.let { id -> messages.firstOrNull { it.id == id } }
    val unheard = store.isUnheard(m)
    var menu by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    // The position is read only while drawing the progress line, so a playing note doesn't
    // redraw every bubble in the chat.
    val livePlayback = player.state.collectAsState()
    val playback by player.rememberPlaybackKeys()
    val loaded = playback.currentPostId == MPPrivateArea.KEY + m.id
    val playingThis = loaded && playback.isPlaying
    val heartScope = rememberCoroutineScope()
    val toasts = LocalToastStore.current
    val heart: () -> Unit = {
        if (!m.fromInvite) heartScope.launch {
            val signer = area.signer() ?: return@launch
            if (!store.toggleHeart(m, signer)) toasts.show("The heart couldn't be sent", ToastType.Error)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 8.dp), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        if (mine) Spacer(Modifier.width(54.dp))
        Column(Modifier.weight(1f, fill = false), horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val aboutClip = store.clipTitle(m)
        if (aboutClip != null) Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = palette.signal, modifier = Modifier.size(13.dp))
            Text("About “$aboutClip”", fontSize = 12.5.sp, color = palette.signal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(
            Modifier.clip(shape)
                .background(if (mine) Brush.verticalGradient(listOf(palette.signal.copy(alpha = 0.16f), palette.signal.copy(alpha = 0.16f)))
                    else Brush.verticalGradient(listOf(palette.cardTop, palette.cardBottom)))
                .border(1.dp, if (mine) palette.signal.copy(alpha = 0.4f) else palette.rim, shape)
                .combinedClickable(
                    interactionSource = null, indication = null,
                    onClickLabel = if (m.isVoiceNote) "Play" else null,
                    onLongClick = { menu = true },
                    onDoubleClick = heart,
                    onClick = { if (m.isVoiceNote) area.play(m, player, onError) }
                )
                .semantics { contentDescription = "${store.firstName(m.speaker)}${if (m.sharedFrom != null) ", shared by ${store.firstName(m.sender)}" else ""}, ${m.summary}, ${m.age}${if (unheard) ", new" else ""}${if (playingThis) ", playing" else ""}" }
                // How far the note has played, while it's the one in the player.
                .drawBehind {
                    if (loaded && m.id == area.currentId) {
                        val h = 3.dp.toPx(); val inset = 14.dp.toPx()
                        val w = maxOf(4.dp.toPx(), (size.width - inset * 2) * livePlayback.value.progress.coerceIn(0f, 1f))
                        drawRoundRect(palette.signal, Offset(inset, size.height - h - 3.dp.toPx()), androidx.compose.ui.geometry.Size(w, h),
                            androidx.compose.ui.geometry.CornerRadius(h / 2))
                    }
                }
                .padding(horizontal = 11.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            if (!mine) MPAvatar(store.name(m.speaker), store.avatar(m.speaker), size = 32.dp)
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                repliedTo?.takeIf { aboutClip == null }?.let {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = palette.signal, modifier = Modifier.size(12.dp))
                        Text("replying to ${store.firstName(it.sender)}", fontSize = 11.5.sp, color = palette.signal)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(store.firstName(m.speaker), Modifier.weight(1f, fill = false), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text("· " + m.age + (if (m.sharedFrom != null) " · shared by ${store.firstName(m.sender)}" else ""), fontSize = 12.sp, color = palette.secondaryText, maxLines = 1, softWrap = false)
                }
                m.text?.let { Text(it, fontSize = 15.sp, color = palette.hiText) }
                val noteText = net.minipod.android.core.audio.VoiceNoteText
                noteText.texts[m.id]?.let { Text(it, fontSize = 14.5.sp, color = palette.hiText, modifier = Modifier.padding(top = 2.dp)) }
                    ?: if (m.id in noteText.working) Text("Making text on this phone…", fontSize = 12.5.sp, color = palette.secondaryText) else Unit
            }
            if (m.isVoiceNote) {
                MPBubbleDots(m.id, Modifier.width(52.dp).height(18.dp))
                Text(m.file?.durationSeconds?.let { "${it / 60}:%02d".format(it % 60) }.orEmpty(), fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = palette.secondaryText)
                Box(
                    Modifier.size(30.dp).then(if (playingThis) Modifier.clip(CircleShape).background(palette.signal) else Modifier.mpKeyCircle()),
                    contentAlignment = Alignment.Center
                ) {
                    if (area.loadingId == m.id) CircularProgressIndicator(Modifier.size(14.dp), color = palette.text, strokeWidth = 1.5.dp)
                    else Icon(if (playingThis) Icons.Filled.Pause else Icons.Filled.PlayArrow, null,
                        tint = if (playingThis) palette.onSignal else palette.text, modifier = Modifier.size(15.dp))
                }
            }
            if (unheard) Box(Modifier.size(8.dp).clip(CircleShape).background(palette.signal))
        }
        // A note from a link is kept only on this phone: nothing to heart or zap.
        if (!m.fromInvite) NoteReactions(area, m, mine, heart)
        }
        if (!mine) Spacer(Modifier.width(54.dp))
    }
    if (menu) NoteMenu(area, m, onReport) { menu = false }
}

/**
 * The heart and zap under a note in the chat. Tap the heart (or double-tap the note) to heart it;
 * tap the bolt to zap. Zaps on your own notes only show their total.
 */
@Composable
private fun NoteReactions(area: MPPrivateArea, m: Nip17.Message, mine: Boolean, onHeart: () -> Unit) {
    val palette = LocalMPPalette.current
    val store = area.store
    val hearts = store.hearts[m.reactionKey]?.size ?: 0
    val liked = store.hasHeart(m)
    val sats = store.zapSats(m)
    val zapped = store.hasZapped(m)
    @Composable
    fun Pill(icon: androidx.compose.ui.graphics.vector.ImageVector, count: String?, on: Boolean, label: String, enabled: Boolean, onClick: () -> Unit) {
        Row(
            Modifier.heightIn(min = 26.dp).clip(CircleShape).background(palette.cardBottom).border(1.dp, palette.rim, CircleShape)
                .clickable(enabled = enabled, onClickLabel = label, onClick = onClick)
                .semantics { contentDescription = label }
                .padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val tint = if (on) palette.signal else palette.secondaryText
            Icon(icon, null, tint = tint, modifier = Modifier.size(14.dp))
            count?.let { Text(it, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = tint) }
        }
    }
    Row(Modifier.padding(start = if (mine) 0.dp else 44.dp, end = if (mine) 4.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Pill(if (liked) MPIcons.liked else MPIcons.like, hearts.takeIf { it > 0 }?.toString(), liked,
            if (liked) "Remove heart, $hearts" else "Heart, $hearts", true, onHeart)
        if (!mine || sats > 0) {
            Pill(if (zapped) MPIcons.zapped else MPIcons.zap, sats.takeIf { it > 0 }?.let { "%,d".format(it) }, zapped || (mine && sats > 0),
                if (mine) "Zapped $sats sats" else "Zap, $sats sats", !mine) { area.zapTarget = m }
        }
    }
}

// ── Hold to talk ──

private sealed interface TalkStage {
    data object Idle : TalkStage
    data object Holding : TalkStage
    data object Locked : TalkStage
    data class Review(val file: File, val seconds: Int) : TalkStage
    data class Undo(val file: File, val seconds: Int, val left: Int) : TalkStage
}

/**
 * The one way to send in a private chat or group. Hold, speak, let go to send. Slide left to cancel,
 * slide up to lock (keep recording without holding). A quick tap also records hands-free. A locked
 * recording can be stopped to listen first. Every send waits three seconds with Undo, because a
 * private note can't be taken back once it reaches the relays. Mirrors iOS MPHoldToTalkBar.
 */
@Composable
fun MPHoldToTalkBar(
    title: String, replyingTo: String?, isSending: Boolean,
    /** On the list of chats: no Undo, the note goes to "Send to" instead. */
    asksWho: Boolean = false,
    onStart: () -> Unit, onCancelReply: () -> Unit, onRecorded: (File, Int) -> Unit, onTooShort: () -> Unit
) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val toasts = LocalToastStore.current
    val vm: RecordingViewModel = koinViewModel(key = "hold-to-talk")
    val state by vm.uiState.collectAsState()
    val gate = rememberMicGate { toasts.show("Allow the microphone to record", ToastType.Error) }
    var stage by remember { mutableStateOf<TalkStage>(TalkStage.Idle) }
    var dragX by remember { mutableStateOf(0f) }
    var dragY by remember { mutableStateOf(0f) }
    val cancelPx = with(LocalDensity.current) { 90.dp.toPx() }
    val lockPx = with(LocalDensity.current) { 70.dp.toPx() }
    val scope = rememberCoroutineScope()
    var undoJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val review = remember { MPReviewPlayer() }
    val recording = stage == TalkStage.Holding || stage == TalkStage.Locked
    // The newest one: a timer or leaving the chat would otherwise use the one from when the bar first appeared.
    val deliver by androidx.compose.runtime.rememberUpdatedState(onRecorded)

    fun start(locked: Boolean): Boolean = gate {
        review.stop()
        stage = if (locked) TalkStage.Locked else TalkStage.Holding
        onStart()
        haptics.medium()
        if (vm.uiState.value.phase != RecordingPhase.Idle) vm.discard()
        vm.startRecording(context)
    }

    fun beginUndo(file: File, seconds: Int) {
        undoJob?.cancel()
        stage = TalkStage.Undo(file, seconds, 3)
        undoJob = scope.launch {
            for (left in 2 downTo 0) {
                kotlinx.coroutines.delay(1000)
                if (left > 0) stage = TalkStage.Undo(file, seconds, left)
            }
            stage = TalkStage.Idle
            deliver(file, seconds)
        }
    }

    /** then: "send", "review" or "delete". */
    fun stop(then: String) {
        if (vm.uiState.value.phase != RecordingPhase.Recording) { stage = TalkStage.Idle; return }
        val wasHolding = stage == TalkStage.Holding
        stage = TalkStage.Idle
        dragX = 0f; dragY = 0f
        vm.stopRecording()
        val s = vm.uiState.value
        val file = s.recordedFile
        if (then == "delete" || file == null) { vm.discard(); haptics.light(); return }
        if (s.finalDurationSeconds < 1) { vm.discard(); if (wasHolding) onTooShort(); return }
        // Keep a copy: discard() deletes the recording.
        val copy = File(context.cacheDir, "pn-send-${System.nanoTime()}.m4a")
        runCatching { file.copyTo(copy, overwrite = true) }
        val seconds = s.finalDurationSeconds
        vm.discard()
        haptics.medium()
        if (then == "review") stage = TalkStage.Review(copy, seconds)
        else if (asksWho) deliver(copy, seconds)
        else beginUndo(copy, seconds)
    }

    LaunchedEffect(state.elapsedSeconds) { if (recording && state.elapsedSeconds >= MP_MAX_SECONDS) stop("send") }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            undoJob?.cancel()
            review.stop()
            if (vm.uiState.value.phase == RecordingPhase.Recording) vm.discard()
            when (val st = stage) {
                is TalkStage.Undo -> deliver(st.file, st.seconds)   // leaving the chat still sends
                is TalkStage.Review -> st.file.delete()
                else -> {}
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (replyingTo != null && stage == TalkStage.Idle) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 38.dp).clip(RoundedCornerShape(14.dp)).background(palette.background.copy(alpha = 0.92f))
                    .border(1.dp, palette.rim, RoundedCornerShape(14.dp)).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = palette.signal, modifier = Modifier.size(14.dp))
                Text("Replying to $replyingTo", fontSize = 13.sp, color = palette.signal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Box(Modifier.size(36.dp).mpTap(label = "Cancel reply", onClick = onCancelReply), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Close, null, tint = palette.secondaryText, modifier = Modifier.size(14.dp))
                }
            }
        }
        val pressable = !isSending && (stage == TalkStage.Idle || stage == TalkStage.Holding)
        val press = Modifier.pointerInput(pressable) {
            if (!pressable) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                val startedAt = System.currentTimeMillis()
                if (!start(false)) return@awaitEachGesture
                var up = false
                while (!up) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    dragX = minOf(0f, change.position.x - down.position.x)
                    dragY = minOf(0f, change.position.y - down.position.y)
                    if (!change.pressed) up = true
                }
                val held = System.currentTimeMillis() - startedAt
                when {
                    dragX < -cancelPx -> stop("delete")
                    dragY < -lockPx || held < 350 -> { stage = TalkStage.Locked; dragX = 0f; dragY = 0f; haptics.light() }
                    else -> stop("send")
                }
            }
        }
        val a11y = if (stage == TalkStage.Idle) Modifier.semantics {
            contentDescription = title
            onClick(label = "Start recording") { start(true); true }
        } else Modifier
        Box(Modifier.fillMaxWidth().heightIn(min = 58.dp).then(press).then(a11y), contentAlignment = Alignment.Center) {
            val st = stage
            when {
                isSending -> Row(
                    Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(CircleShape).background(palette.signal.copy(alpha = 0.75f)),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = palette.onSignal, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Sending privately…", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = palette.onSignal)
                }
                recording -> RecordingBar(state.elapsedSeconds, state.amplitudeBars, st == TalkStage.Locked, dragX, cancelPx,
                    onDelete = { stop("delete") }, onReview = { stop("review") }, onSend = { stop("send") })
                st is TalkStage.Review -> ReviewBar(review, st.file, st.seconds,
                    onDelete = { review.stop(); st.file.delete(); stage = TalkStage.Idle; haptics.light() },
                    onSend = { review.stop(); if (asksWho) { stage = TalkStage.Idle; deliver(st.file, st.seconds) } else beginUndo(st.file, st.seconds) })
                st is TalkStage.Undo -> UndoBar(st.left) {
                    undoJob?.cancel()
                    stage = TalkStage.Review(st.file, st.seconds)
                    haptics.light()
                }
                // A small mic: the conversation keeps the space.
                else -> Box(
                    Modifier.size(58.dp).shadow(8.dp, CircleShape, ambientColor = palette.signal.copy(alpha = 0.35f), spotColor = palette.signal.copy(alpha = 0.35f))
                        .clip(CircleShape).background(Color(0xFF1A1A1C)).border(2.5.dp, palette.signal, CircleShape),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Outlined.MicNone, null, tint = Color.White, modifier = Modifier.size(26.dp)) }
            }
            // While holding: the lock waits above the button.
            if (stage == TalkStage.Holding) {
                Box(
                    Modifier.align(Alignment.TopEnd).offset { IntOffset(-30, (-150 + maxOf(dragY, -lockPx) * 0.3f).roundToInt()) }
                        .size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = if (dragY < -lockPx) 0.35f else 0.15f)),
                    contentAlignment = Alignment.Center
                ) { Icon(if (dragY < -lockPx) Icons.Filled.Lock else Icons.Outlined.LockOpen, null, tint = Color.White, modifier = Modifier.size(16.dp)) }
            }
        }
        Text(
            when {
                isSending -> "Encrypting and sending"
                stage == TalkStage.Holding && dragX < -cancelPx -> "Let go to cancel"
                stage == TalkStage.Holding && dragY < -lockPx -> "Let go to keep recording"
                stage == TalkStage.Holding -> "Let go to send · ↑ lock · ← cancel"
                stage == TalkStage.Locked -> "■ to listen first · ↑ to send · ✕ to delete"
                stage is TalkStage.Review -> "Listen, then send or delete"
                stage is TalkStage.Undo -> "Not sent yet"
                else -> title
            },
            fontSize = 12.sp, color = palette.secondaryText
        )
    }
}

@Composable
private fun RoundAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, fill: Color, size: Int = 44, onClick: () -> Unit) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(fill).mpTap(label = label, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size((size * 0.38f).dp))
    }
}

@Composable
private fun RecordingBar(elapsed: Int, bars: List<Float>, locked: Boolean, dragX: Float, cancelPx: Float,
                         onDelete: () -> Unit, onReview: () -> Unit, onSend: () -> Unit) {
    val red = Color(0xFFFF4D40)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(CircleShape).background(Color(0xFF1D0F0E)).border(1.dp, Color(0xFF5A1F1A), CircleShape)
            .alpha(if (!locked && dragX < -cancelPx) 0.55f else 1f).padding(start = 16.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(red))
        Text(mpClock(elapsed), fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = Color.White)
        Row(Modifier.weight(1f).height(30.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            bars.takeLast(if (locked) 12 else 22).forEach { level -> Box(Modifier.width(3.dp).height((level * 28).coerceAtLeast(4f).dp).clip(CircleShape).background(Color(0xFFFF8A7A))) }
        }
        if (locked) {
            RoundAction(Icons.Outlined.Close, "Delete recording", Color.White.copy(alpha = 0.15f), 36, onDelete)
            RoundAction(Icons.Filled.Stop, "Stop and listen", Color.White.copy(alpha = 0.15f), 36, onReview)
            RoundAction(Icons.Outlined.ArrowUpward, "Send", red, 52, onSend)
        } else {
            Text("◀ cancel", fontSize = 12.sp, color = Color(0xFFD9A09A), maxLines = 1)
            Box(
                Modifier.offset { IntOffset(maxOf(dragX, -400f).roundToInt(), 0) }.size(56.dp).clip(CircleShape).background(red),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Filled.Mic, null, tint = Color.White, modifier = Modifier.size(22.dp)) }
        }
    }
}

@Composable
private fun ReviewBar(player: MPReviewPlayer, file: File, seconds: Int, onDelete: () -> Unit, onSend: () -> Unit) {
    val palette = LocalMPPalette.current
    LaunchedEffect(player.playing) {
        while (player.playing) { player.tick(); kotlinx.coroutines.delay(100) }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(CircleShape).background(Color(0xFF1D1A22)).border(1.dp, palette.rim, CircleShape)
            .padding(start = 8.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        RoundAction(Icons.Outlined.DeleteOutline, "Delete recording", Color.White.copy(alpha = 0.15f), 40, onDelete)
        Row(
            Modifier.weight(1f).heightIn(min = 44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.12f))
                .mpTap(label = if (player.playing) "Pause" else "Listen to your note") { player.toggle(file) }.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(if (player.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.onSignal, modifier = Modifier.size(18.dp))
            LinearProgressIndicator(progress = { player.progress }, modifier = Modifier.weight(1f), color = palette.onSignal, trackColor = Color.White.copy(alpha = 0.2f))
            Text(mpClock(seconds), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = palette.onSignal)
        }
        RoundAction(Icons.Outlined.ArrowUpward, "Send", palette.signal, 52, onSend)
    }
}

@Composable
private fun UndoBar(left: Int, onUndo: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(CircleShape).background(palette.signal.copy(alpha = 0.85f)).padding(start = 20.dp, end = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        CircularProgressIndicator(Modifier.size(18.dp), color = palette.onSignal, strokeWidth = 2.dp)
        Text("Sending in $left…", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = palette.onSignal, modifier = Modifier.weight(1f))
        Box(
            Modifier.heightIn(min = 44.dp).clip(CircleShape).background(palette.onSignal).mpTap(label = "Undo", onClick = onUndo).padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center
        ) { Text("Undo", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = palette.signal) }
    }
}

/** Plays back a recording before it's sent. */
class MPReviewPlayer {
    var playing by mutableStateOf(false); private set
    var progress by mutableStateOf(0f); private set
    private var player: android.media.MediaPlayer? = null
    private var file: File? = null

    fun toggle(f: File) {
        val p = player
        if (playing && p != null) { p.pause(); playing = false; return }
        if (p == null || file != f) {
            stop()
            file = f
            player = runCatching {
                android.media.MediaPlayer().apply {
                    setDataSource(f.absolutePath); prepare()
                    setOnCompletionListener { playing = false; progress = 0f }
                }
            }.getOrNull()
        }
        if (player != null) net.minipod.android.core.audio.AudioPlayer.pauseOthers(null)
        player?.start()
        playing = player != null
    }

    fun tick() {
        val p = player ?: return
        runCatching { if (p.duration > 0) progress = p.currentPosition.toFloat() / p.duration }
    }

    fun stop() {
        runCatching { player?.release() }
        player = null; file = null
        playing = false; progress = 0f
    }
}

// ── Sheets: Requests, new private note, new group, group page ──

/** Drawn over everything (above the bottom bar), from MPRoot. */
@Composable
fun MPPrivateSheets(area: MPPrivateArea, follows: Set<String>, player: AudioPlayer, listenMode: String?, onReport: (MPReportTarget) -> Unit) {
    val toasts = LocalToastStore.current
    val sent: (String?) -> Unit = { err -> if (err != null) toasts.show(err, ToastType.Error) }
    /** Picking someone new was cancelled: the note isn't sent anywhere. */
    fun dropNote() {
        val note = area.noteForNewChat ?: return
        area.noteForNewChat = null
        note.file.delete()
        toasts.show("Not sent", ToastType.Info)
    }
    MPSheet(true.takeIf { area.showRequests }, { area.showRequests = false }) {
        MPRequestsPage(area, follows, onReport) { area.showRequests = false }
    }
    MPSheet(true.takeIf { area.showNewPrivate }, { area.showNewPrivate = false }) {
        MPPeoplePicker(area, follows, existing = null, newGroup = false, onCancel = { area.showNewPrivate = false; dropNote() }) { picked, _ ->
            area.showNewPrivate = false
            val note = area.noteForNewChat
            area.noteForNewChat = null
            picked.firstOrNull()?.let { if (note != null) area.sendNote(note, it, null, player, sent) else area.openChat(it, player) }
        }
    }
    MPSheet(true.takeIf { area.showNewGroup }, { area.showNewGroup = false }) {
        MPPeoplePicker(area, follows, existing = null, newGroup = true, onCancel = { area.showNewGroup = false; dropNote() }) { picked, name ->
            area.showNewGroup = false
            val id = area.store.createGroup(name, picked)
            val note = area.noteForNewChat
            area.noteForNewChat = null
            if (note != null) area.sendNote(note, null, id, player, sent) else area.openGroup(id, player)
        }
    }
    MPSheet(area.sendToNote, {
        // Closed without sending: the recording is thrown away.
        area.sendToNote?.file?.delete(); area.sendToNote = null
    }) { note ->
        MPSendToPage(area, note, follows,
            onCancel = { note.file.delete(); area.sendToNote = null },
            onSend = { peer, group -> area.sendToNote = null; area.sendNote(note, peer, group, player, sent) },
            onFindSomeone = { area.noteForNewChat = note; area.sendToNote = null; area.showNewPrivate = true },
            onNewGroup = { area.noteForNewChat = note; area.sendToNote = null; area.showNewGroup = true },
            onLinkSent = { note.file.delete(); area.sendToNote = null; toasts.show("Link shared. They join, hear your note and reply.", ToastType.Success) })
    }
    MPSheet(true.takeIf { area.showShareMe }, { area.showShareMe = false }) { MPShareMePage(area.store.myPubkey) { area.showShareMe = false } }
    MPSheet(area.groupInfo, { area.groupInfo = null }) { id ->
        MPGroupInfoPage(area, id, follows, onDone = { area.groupInfo = null }) { area.groupInfo = null; area.backToList(player) }
    }
}

/** Notes from people you don't follow. Nothing plays or downloads until tapped. */
@Composable
private fun MPRequestsPage(area: MPPrivateArea, follows: Set<String>, onReport: (MPReportTarget) -> Unit, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val store = area.store
    val player = rememberAuxPlayer()
    val playback by player.rememberPlaybackKeys()
    val scope = rememberCoroutineScope()
    var loadingId by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val requests = store.requests(follows, area.blocked)
    val invites = store.groupInvites(follows, area.blocked)
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { player.pause() } }

    MPSheetPage("Requests", leading = "Done", onLeading = onDone) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text(
                "These people sent you a private note but you don't follow them. Nothing plays until you tap it.",
                fontSize = 13.5.sp, color = palette.secondaryText,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(palette.idleButton.copy(alpha = 0.12f))
                    .border(1.dp, palette.rim, RoundedCornerShape(18.dp)).padding(14.dp)
            )
            Section(if (requests.isEmpty() && invites.isEmpty()) "NOTHING WAITING" else "${requests.size + invites.size} WAITING")
            if (requests.isNotEmpty() || invites.isNotEmpty()) Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                invites.forEachIndexed { i, invite ->
                    if (i > 0) MPDivider()
                    val creator = store.name(invite.creator)
                    Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            MPGroupFaces(store, (invite.members - store.myPubkey).sorted(), 30.dp)
                            Column {
                                Text("Group invite · ${invite.name}", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1)
                                Text("$creator added you · ${invite.members.size} people · ${invite.latest?.age.orEmpty()}", fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 2)
                            }
                        }
                        Row(Modifier.padding(start = 49.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SmallButton("Join", primary = true) { store.joinGroup(invite) }
                            SmallButton("Leave") { store.leave(invite) }
                            SmallButton("Block") { area.blockList.block(invite.creator) }
                            SmallButton("Report") { onReport(MPReportTarget(invite.creator, creator, null)) }
                        }
                    }
                }
                if (invites.isNotEmpty() && requests.isNotEmpty()) MPDivider()
                requests.forEachIndexed { i, request ->
                    if (i > 0) MPDivider()
                    val latest = request.latest
                    val name = store.name(request.peer)
                    val key = MPPrivateArea.KEY + latest.id
                    val isThis = playback.currentPostId == key
                    Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            MPAvatar(name, store.avatar(request.peer), size = 38.dp)
                            Column(Modifier.weight(1f)) {
                                Text(name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1)
                                Text(latest.summary + " · " + latest.age, fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 2)
                            }
                            if (latest.isVoiceNote) Box(
                                Modifier.size(34.dp).mpKeyCircle().mpTap(label = if (isThis && playback.isPlaying) "Pause" else "Play $name's note") {
                                    if (isThis) { player.togglePlayPause(); return@mpTap }
                                    loadingId = latest.id; error = null
                                    scope.launch {
                                        try { player.toggle(Uri.fromFile(store.audioFile(latest)).toString(), key) }
                                        catch (e: Exception) { error = "This note couldn't be played." }
                                        finally { loadingId = null }
                                    }
                                },
                                contentAlignment = Alignment.Center
                            ) {
                                if (loadingId == latest.id) CircularProgressIndicator(Modifier.size(14.dp), color = palette.text, strokeWidth = 1.5.dp)
                                else Icon(if (isThis && playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.text, modifier = Modifier.size(15.dp))
                            }
                        }
                        Row(Modifier.padding(start = 49.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SmallButton("Accept", primary = true) { store.accept(request.peer) }
                            SmallButton("Block") { player.pause(); area.blockList.block(request.peer) }
                            SmallButton("Report") { onReport(MPReportTarget(request.peer, name, null)) }
                        }
                    }
                }
            }
            error?.let { Text(it, fontSize = 13.5.sp, color = Color(0xFFFF8A80), modifier = Modifier.padding(top = 8.dp)) }
            Section("WHO CAN SEND YOU NOTES")
            Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Choice("Everyone (strangers go to Requests)", !store.onlyPeopleIFollow) { store.onlyPeopleIFollow = false }
                MPDivider()
                Choice("Only people I follow", store.onlyPeopleIFollow) { store.onlyPeopleIFollow = true }
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.3.sp, color = LocalMPPalette.current.secondaryText,
        modifier = Modifier.padding(top = 18.dp, bottom = 7.dp, start = 6.dp))
}

@Composable
private fun Choice(title: String, on: Boolean, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(Modifier.fillMaxWidth().mpTap(label = title, onClick = onClick).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 15.5.sp, color = palette.hiText, modifier = Modifier.weight(1f))
        Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, tint = if (on) palette.signal else palette.rim, modifier = Modifier.size(22.dp))
    }
}

/**
 * Pick people: one for a new private note, a new group (with a name), or more people
 * for an existing group. People you follow first; others by name or npub.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MPPeoplePicker(
    area: MPPrivateArea, follows: Set<String>, existing: PrivateChatStore.Group?, newGroup: Boolean,
    onCancel: () -> Unit, onDone: (List<String>, String) -> Unit
) {
    val palette = LocalMPPalette.current
    val store = area.store
    val single = !newGroup && existing == null
    var name by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(listOf<String>()) }
    var query by remember { mutableStateOf("") }
    var others by remember { mutableStateOf(listOf<String>()) }
    LaunchedEffect(Unit) { store.loadProfiles(follows.take(300)) }
    LaunchedEffect(query) {
        others = emptyList()
        if (query.trim().length < 2) return@LaunchedEffect
        delay(400)
        others = store.searchPeople(query)
    }
    val alreadyIn = existing?.members ?: setOf(store.myPubkey)
    val total = alreadyIn.size + picked.size
    val full = total >= Nip17.MAX_PARTICIPANTS
    // Adding needs someone; a new group needs only a name: people can be added or invited by link later.
    val canFinish = if (existing != null) picked.isNotEmpty() else name.isNotBlank()
    val q = query.trim().lowercase()
    val pool = (follows - area.blocked - alreadyIn).sortedBy { store.name(it).lowercase() }
    val matching = if (q.isEmpty()) pool else pool.filter { store.name(it).lowercase().contains(q) || store.profiles[it]?.username?.lowercase()?.contains(q) == true }
    val people = matching + others.filter { it !in matching && it !in area.blocked && it !in alreadyIn }

    MPSheetPage(
        when { single -> "New private note"; existing == null -> "New group"; else -> "Add people" },
        leading = "Cancel", onLeading = onCancel,
        trailing = if (single) null else if (existing == null) "Create" else "Add",
        onTrailing = { if (canFinish) onDone(picked, name.trim()) }
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (newGroup) {
                Column(Modifier.mpPanel().padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Text("NAME", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, letterSpacing = 1.3.sp, color = palette.secondaryText)
                    MPTextField(name, { name = it }, "Book club", panel = false, fontSize = 17, minHeight = 40)
                }
            }
            if (!single) Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 8.dp, start = 6.dp, end = 6.dp)) {
                Text("PEOPLE", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.3.sp, color = palette.secondaryText, modifier = Modifier.weight(1f))
                Text(if (full) "FULL" else "$total", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = palette.signal,
                    modifier = Modifier.semantics { contentDescription = if (full) "This group is full" else "$total people, you included" })
            }
            if (picked.isNotEmpty()) FlowRow(Modifier.padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                picked.forEach { pk ->
                    Row(
                        Modifier.clip(CircleShape).background(palette.idleButton.copy(alpha = 0.25f))
                            .mpTap(label = "Remove ${store.name(pk)}") { picked = picked - pk }.padding(start = 4.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        MPAvatar(store.name(pk), store.avatar(pk), size = 22.dp)
                        Text(store.firstName(pk), fontSize = 14.sp, color = palette.text)
                        Icon(Icons.Outlined.Close, null, tint = palette.secondaryText, modifier = Modifier.size(11.dp))
                    }
                }
            }
            MPTextField(query, { query = it }, "Name, or paste a Nostr address", modifier = Modifier.padding(top = if (single) 0.dp else 0.dp),
                leading = { Icon(Icons.Outlined.Search, null, tint = palette.secondaryText, modifier = Modifier.size(18.dp)) })
            Text(if (query.isEmpty()) "PEOPLE YOU FOLLOW" else "PEOPLE", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.3.sp,
                color = palette.secondaryText, modifier = Modifier.padding(top = 16.dp, bottom = 7.dp, start = 6.dp))
            if (people.isEmpty()) Text("Search a name or paste an npub to find someone.", fontSize = 14.sp, color = palette.secondaryText, modifier = Modifier.padding(horizontal = 6.dp))
            else Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                people.forEach { pk ->
                    val on = pk in picked
                    val disabled = !single && !on && full
                    Row(
                        Modifier.fillMaxWidth().alpha(if (disabled) 0.35f else 1f)
                            .mpTap(enabled = !disabled, label = store.name(pk)) {
                                if (single) onDone(listOf(pk), "")
                                else picked = if (on) picked - pk else picked + pk
                            }.padding(vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)
                    ) {
                        MPAvatar(store.name(pk), store.avatar(pk), size = 38.dp)
                        Column(Modifier.weight(1f)) {
                            Text(store.name(pk), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1)
                            store.profiles[pk]?.username?.takeIf { it != store.name(pk) }?.let { Text("@$it", fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 1) }
                        }
                        if (single) Icon(Icons.Outlined.ChevronRight, null, tint = palette.secondaryText, modifier = Modifier.size(16.dp))
                        else Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, tint = if (on) palette.signal else palette.rim, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }
    }
}

/** A group's people and settings. */
@Composable
private fun MPGroupInfoPage(area: MPPrivateArea, id: String, follows: Set<String>, onDone: () -> Unit, onLeft: () -> Unit) {
    val palette = LocalMPPalette.current
    val store = area.store
    val g = store.group(id, area.blocked)
    var showAdd by remember { mutableStateOf(false) }
    /** People just added to a group with notes: share earlier notes with them? */
    var askShare by remember { mutableStateOf<List<String>?>(null) }
    val shareScope = rememberCoroutineScope()
    val toasts = LocalToastStore.current
    var renaming by remember { mutableStateOf<String?>(null) }
    var confirmLeave by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var makingLink by remember { mutableStateOf(false) }
    val linkOn = store.groupLink(id) != null
    if (g == null) {
        MPSheetPage("Group", leading = "Done", onLeading = onDone) { MPEmptyState("This group is gone.") }
        return
    }
    val members = listOf(store.myPubkey) + (g.members - store.myPubkey).sortedBy { store.name(it) }
    MPSheetPage(g.name, leading = "Done", onLeading = onDone) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MPGroupFaces(store, members.drop(1), 40.dp)
                Text(g.name, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = palette.hiText)
                Text("${peopleCount(g.members.size)} · end-to-end encrypted", fontSize = 13.5.sp, color = palette.secondaryText)
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 7.dp, start = 6.dp, end = 6.dp)) {
                Text("PEOPLE", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.3.sp, color = palette.secondaryText, modifier = Modifier.weight(1f))
                Text(if (g.members.size >= Nip17.MAX_PARTICIPANTS) "FULL" else "${g.members.size}", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = palette.secondaryText)
            }
            Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                if (g.members.size < Nip17.MAX_PARTICIPANTS) {
                    Row(Modifier.fillMaxWidth().mpTap(label = "Add people") { showAdd = true }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                        Box(Modifier.size(38.dp).dashedBorder(palette.signal, 19.dp, 1.dp), contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.Add, null, tint = palette.signal, modifier = Modifier.size(18.dp))
                        }
                        Text("Add people", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.signal)
                    }
                    MPDivider()
                }
                members.forEachIndexed { i, pk ->
                    if (i > 0) MPDivider()
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                        MPAvatar(store.name(pk), store.avatar(pk), size = 38.dp)
                        Column {
                            Text(store.name(pk), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
                            if (pk == g.creator && pk != store.myPubkey) Text("Started the group", fontSize = 13.5.sp, color = palette.secondaryText)
                        }
                    }
                }
            }
            if (!g.id.startsWith("room:") && g.members.size < Nip17.MAX_PARTICIPANTS) {
                Column(Modifier.padding(top = 10.dp).mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().mpTap(label = "Invite by link") {
                        if (makingLink) return@mpTap
                        makingLink = true
                        shareScope.launch {
                            runCatching { store.makeGroupLink(g, checkNotNull(area.signer())) }
                                .onSuccess { mpShare(context, it.message(g.name.ifEmpty { "Group" })) }
                                .onFailure { toasts.show("Couldn't make a link. Try again.", ToastType.Error) }
                            makingLink = false
                        }
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                        Icon(Icons.Outlined.Link, null, tint = palette.signal, modifier = Modifier.size(20.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Invite by link", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.signal)
                            Text("Anyone with the link can ask to join. You choose who's added.", fontSize = 12.5.sp, color = palette.secondaryText)
                        }
                        if (makingLink) CircularProgressIndicator(Modifier.size(18.dp), color = palette.signal, strokeWidth = 2.dp)
                    }
                    if (linkOn) {
                        MPDivider()
                        Row(Modifier.fillMaxWidth().mpTap(label = "Switch off the invite link") {
                            store.switchOffGroupLink(g.id)
                            toasts.show("Link switched off", ToastType.Success)
                        }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Switch off the invite link", fontSize = 15.5.sp, color = palette.hiText, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            Text("When you add people, you can share earlier notes with them. Changes go out with the next note.", fontSize = 12.5.sp,
                color = palette.secondaryText, modifier = Modifier.padding(horizontal = 6.dp).padding(top = 8.dp))
            Section("SETTINGS")
            Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth().mpTap(label = "Rename group") { renaming = g.name }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Rename group", fontSize = 15.5.sp, color = palette.hiText, modifier = Modifier.weight(1f))
                    Icon(Icons.Outlined.ChevronRight, null, tint = palette.secondaryText, modifier = Modifier.size(16.dp))
                }
                MPDivider()
                Row(Modifier.fillMaxWidth().mpTap(label = "Mute", role = androidx.compose.ui.semantics.Role.Switch) { store.toggleMute(g) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Mute", fontSize = 15.5.sp, color = palette.hiText, modifier = Modifier.weight(1f))
                    MPToggleKnob(g.id in store.mutedGroups)
                }
            }
            Box(
                Modifier.padding(top = 16.dp).fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(15.dp)).border(1.dp, palette.rim, RoundedCornerShape(15.dp))
                    .mpTap(label = "Leave group") { confirmLeave = true },
                contentAlignment = Alignment.Center
            ) { Text("Leave group", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFFF5A52)) }
        }
    }
    MPSheet(true.takeIf { showAdd }, { showAdd = false }) {
        MPPeoplePicker(area, follows, existing = g, newGroup = false, onCancel = { showAdd = false }) { picked, _ ->
            store.addMembers(picked, g); showAdd = false
            // A group with voice notes: ask whether the new people hear the earlier ones.
            if (!g.id.startsWith("room:") && g.messages.any { it.isVoiceNote }) askShare = picked
        }
    }
    MPChoiceSheet(askShare, { askShare = null }, { "Share earlier notes?" }, { "They'll see they came from you." }) { people ->
        fun share(last: Int?) {
            shareScope.launch {
                val signer = area.signer() ?: return@launch
                runCatching { store.shareEarlierNotes(g.id, people, last, signer, area.blocked) }
                    .onSuccess { n -> if (n > 0) toasts.show(if (n == 1) "Shared 1 earlier note" else "Shared $n earlier notes", ToastType.Success) }
                    .onFailure { toasts.show(it.message ?: "Couldn't share the earlier notes", ToastType.Error) }
            }
        }
        listOf(MPChoice("No") {}, MPChoice("Last 20") { share(20) }, MPChoice("All") { share(null) })
    }
    renaming?.let { current ->
        var text by remember(current) { mutableStateOf(current) }
        androidx.compose.ui.window.Dialog(onDismissRequest = { renaming = null }) {
            Column(Modifier.clip(RoundedCornerShape(24.dp)).background(palette.background).border(1.dp, palette.rim, RoundedCornerShape(24.dp)).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Rename group", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
                Text("Everyone sees the new name with your next note.", fontSize = 13.5.sp, color = palette.secondaryText)
                MPTextField(text, { text = it }, "Name")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    MPTextButton("Cancel") { renaming = null }
                    Spacer(Modifier.width(12.dp))
                    MPTextButton("Save", weight = FontWeight.SemiBold, color = palette.signal) {
                        if (text.isNotBlank()) store.rename(g, text.trim())
                        renaming = null
                    }
                }
            }
        }
    }
    MPChoiceSheet(true.takeIf { confirmLeave }, { confirmLeave = false }, { "Leave ${g.name}?" },
        { "The group disappears from MiniPod on this phone and its notes are ignored." }) {
        listOf(MPChoice("Leave group", destructive = true) { store.leave(g); onLeft() })
    }
}

/** While notifications are off: without them, a note is only found by opening MiniPod. */
@Composable
private fun TurnOnRow() {
    val palette = LocalMPPalette.current
    val push = net.minipod.android.core.push.PushNotifications
    var hidden by remember { mutableStateOf(push.rowHidden) }
    var ask by remember { mutableStateOf(false) }
    if (ask) MPPushQuestion(onDone = { ask = false })
    if (push.enabled || !push.available || hidden) return
    Row(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, palette.rim, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(Modifier.weight(1f).mpTap(label = "Turn on notifications") { ask = true }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(42.dp).clip(CircleShape).background(palette.signal.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Notifications, null, tint = palette.signal, modifier = Modifier.size(19.dp))
            }
            Column {
                Text("Turn on notifications", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
                Text("Know when a voice note arrives", fontSize = 13.5.sp, color = palette.secondaryText)
            }
        }
        Box(Modifier.size(40.dp).mpTap(label = "Dismiss") { push.rowHidden = true; hidden = true }, contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Close, null, tint = palette.secondaryText, modifier = Modifier.size(16.dp))
        }
    }
}

// ── Send to ──

/**
 * After recording on the list of chats: who gets the note. One chat or group, someone new, or a link
 * for someone who isn't on MiniPod yet. Nothing is sent until Send. Mirrors iOS MPSendToView.
 */
@Composable
private fun MPSendToPage(
    area: MPPrivateArea, note: MPPrivateArea.PendingNote, follows: Set<String>,
    onCancel: () -> Unit, onSend: (peer: String?, group: String?) -> Unit, onFindSomeone: () -> Unit, onNewGroup: () -> Unit,
    onLinkSent: () -> Unit = {}
) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val store = area.store
    val review = remember { MPReviewPlayer() }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { review.stop() } }
    LaunchedEffect(review.playing) { while (review.playing) { review.tick(); kotlinx.coroutines.delay(100) } }
    // "p<pubkey>" or "g<group id>".
    var picked by remember { mutableStateOf<String?>(null) }
    // A link carrying this note, for someone not on MiniPod. Made once; sharing can be tried again.
    var link by remember { mutableStateOf<net.minipod.android.core.InviteBook.Made?>(null) }
    var makingLink by remember { mutableStateOf(false) }
    val linkScope = rememberCoroutineScope()
    val toasts = LocalToastStore.current
    data class Choice(val id: String, val title: String, val subtitle: String, val avatar: String?, val isGroup: Boolean, val time: Long)
    val choices = remember(store.messages, follows, area.blocked) {
        (store.chats(follows, area.blocked).map { Choice("p" + it.peer, store.name(it.peer), "", store.avatar(it.peer), false, it.latest.createdAt) } +
            store.groups(follows, area.blocked).map { Choice("g" + it.id, it.name, peopleCount(it.members.size), null, true, it.latest?.createdAt ?: 0) })
            .sortedByDescending { it.time }
    }
    // Friends and people you follow that you have no chat with yet, by name.
    val people = (follows + store.friendsAndFollows - store.chats(follows, area.blocked).map { it.peer }.toSet() - area.blocked - store.myPubkey)
        .map { Choice("p$it", store.name(it), "", store.avatar(it), false, 0L) }
        .sortedWith(compareBy({ it.title.lowercase() }, { it.id }))
    LaunchedEffect(follows) { store.loadProfiles((follows + store.friendsAndFollows).take(300)) }
    MPSheetPage("Send to", leading = if (link != null) "Take back" else "Cancel", onLeading = {
        // Leaving without Done: the link they just made stops working.
        link?.let { store.stopLink(it.id) }
        onCancel()
    }, trailing = if (link != null) "Done" else if (picked != null) "Send" else null, onTrailing = {
        if (link != null) { review.stop(); onLinkSent(); return@MPSheetPage }
        val id = picked ?: return@MPSheetPage
        review.stop()
        if (id.startsWith("g")) onSend(null, id.drop(1)) else onSend(id.drop(1), null)
    }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                Modifier.fillMaxWidth().mpPanel().mpTap(label = if (review.playing) "Pause" else "Listen to your note") { review.toggle(note.file) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(if (review.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.signal, modifier = Modifier.size(22.dp))
                LinearProgressIndicator(progress = { review.progress }, modifier = Modifier.weight(1f), color = palette.signal, trackColor = palette.rim)
                Text(mpClock(note.seconds), fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = palette.secondaryText)
            }
            @Composable
            fun rows(list: List<Choice>) = Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                list.forEachIndexed { i, c ->
                    if (i > 0) MPDivider()
                    val on = picked == c.id
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { selected = on }.mpTap(label = c.title) { picked = c.id },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (c.isGroup) Box(Modifier.size(36.dp).clip(CircleShape).background(palette.signal.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.Group, null, tint = palette.signal, modifier = Modifier.size(18.dp))
                        } else MPAvatar(c.title, c.avatar, size = 36.dp)
                        Column(Modifier.weight(1f)) {
                            Text(c.title, fontSize = 16.sp, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (c.subtitle.isNotEmpty()) Text(c.subtitle, fontSize = 13.sp, color = palette.secondaryText, maxLines = 1)
                        }
                        Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.Circle, null, tint = if (on) palette.signal else palette.secondaryText, modifier = Modifier.size(24.dp))
                    }
                }
            }
            if (choices.isNotEmpty()) rows(choices)
            Column(Modifier.mpPanel().padding(horizontal = 12.dp, vertical = 4.dp)) {
                SendToRow(Icons.Outlined.Search, "Someone else", onFindSomeone)
                MPDivider()
                SendToRow(Icons.Outlined.Group, "New group", onNewGroup)
                MPDivider()
                val made = link
                if (made != null) SendToRow(Icons.Outlined.Share, "Link made. Share it again") { mpShare(context, made.message()) }
                else Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).mpTap(label = "Not on MiniPod? Send a link") {
                        if (makingLink) return@mpTap
                        review.stop(); makingLink = true
                        linkScope.launch {
                            runCatching { store.makeNoteLink(note.file, note.seconds, checkNotNull(area.signer())) }
                                .onSuccess { link = it; mpShare(context, it.message()) }
                                .onFailure { toasts.show("Couldn't make a link. Check your connection and try again.", ToastType.Error) }
                            makingLink = false
                        }
                    },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Outlined.Link, null, tint = palette.signal, modifier = Modifier.size(20.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (makingLink) "Making a private link…" else "Not on MiniPod? Send a link", fontSize = 16.sp, color = palette.hiText)
                        Text("They join, hear this note and reply", fontSize = 12.5.sp, color = palette.secondaryText)
                    }
                    if (makingLink) CircularProgressIndicator(Modifier.size(18.dp), color = palette.signal, strokeWidth = 2.dp)
                }
            }
            Text("Anyone with the link can listen until they reply, so send it only to who it's for. It ends after 7 days.", fontSize = 13.sp, color = palette.secondaryText, modifier = Modifier.padding(horizontal = 6.dp))
            if (people.isNotEmpty()) {
                Text("People you follow", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.secondaryText, modifier = Modifier.padding(horizontal = 6.dp))
                rows(people)
            }
        }
    }
}

@Composable
private fun SendToRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).mpTap(label = title, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, null, tint = palette.signal, modifier = Modifier.size(20.dp))
        Text(title, fontSize = 16.sp, color = palette.hiText)
    }
}
