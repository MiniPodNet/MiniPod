package net.minipod.android.presentation.mp

import androidx.compose.ui.draw.shadow
import androidx.compose.material.icons.filled.Mic

import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.MPDeletedClips
import net.minipod.android.core.nostr.NostrActions
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.services.BlockList
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import net.minipod.android.presentation.recording.RecordingPhase
import net.minipod.android.presentation.recording.RecordingViewModel
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.qualifier.named
import java.io.File

// Voice replies: a short thread inside the card, the full list, and the reply recorder.
// Mirrors iOS MPReplies.swift. Replies are kind 31338 events.

/** Loads the voice replies to one clip, showing the last copy kept on this phone first. */
class MPRepliesLoader(
    val post: AudioPost,
    context: Context,
    private val relayPool: RelayPool,
    private val feedService: FeedService,
    private val profileService: ProfileService,
    private val keyManager: KeyManager,
    private val blockList: BlockList,
    private val gson: Gson
) {
    var replies by mutableStateOf<List<AudioPost>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var likeCounts by mutableStateOf<Map<String, Int>>(emptyMap())
        private set
    var likedByMe by mutableStateOf<Set<String>>(emptySet())
        private set

    private val cache = File(context.cacheDir, "replies_${post.id}.json")
    val myPubkey: String get() = keyManager.publicKeyHex.value

    suspend fun load() {
        if (replies.isEmpty()) replies = withContext(Dispatchers.IO) {
            runCatching { gson.fromJson<List<AudioPost>>(cache.readText(), object : TypeToken<List<AudioPost>>() {}.type) }.getOrNull()
        }.orEmpty().filter(::shows)
        isLoading = replies.isEmpty()
        val events = relayPool.query(listOf(NostrFilter(kinds = listOf(NostrKind.VOICE_COMMENT), limit = 200, e = listOf(post.id))), 6_000, 0.8f)
            .distinctBy { it.id }
        val found = withContext(Dispatchers.Default) { events.mapNotNull { feedService.makeAudioPost(it) } }.filter(::shows)
        if (found.isNotEmpty()) {
            val profiles = profileService.fetchProfiles(found.map { it.pubkey }.distinct())
            replies = found.map { r ->
                profiles[r.pubkey]?.let { r.copy(username = it.displayNameOrName, avatarUrl = it.picture.ifBlank { null }) } ?: r
            }.sortedByDescending { it.timestamp }
            save()
        }
        isLoading = false
        loadLikes()
    }

    private fun shows(reply: AudioPost) = !MPDeletedClips.contains(reply.id) && !blockList.isBlocked(reply.pubkey)

    private suspend fun save() = withContext(Dispatchers.IO) {
        runCatching { cache.writeText(gson.toJson(replies.map { it.copy(nostrEvent = null) })) }
    }

    private suspend fun loadLikes() {
        val ids = replies.map { it.id }.toSet()
        if (ids.isEmpty()) return
        val counts = mutableMapOf<String, Int>()
        val mine = mutableSetOf<String>()
        val seen = HashSet<String>()
        relayPool.query(listOf(NostrFilter(kinds = listOf(NostrKind.REACTION), limit = 500, e = ids.toList())), 4_000, 0.8f).forEach { event ->
            // The reaction's target is its last e tag (NIP-25).
            val target = event.tags.lastOrNull { it.firstOrNull() == "e" }?.getOrNull(1) ?: return@forEach
            if (event.content.trim() == "-" || target !in ids || !seen.add(event.pubkey + target)) return@forEach
            counts[target] = (counts[target] ?: 0) + 1
            if (event.pubkey == myPubkey) mine += target
        }
        likeCounts = counts
        likedByMe = mine
    }

    /** Likes a reply; a second tap only clears it on this screen. */
    suspend fun toggleLike(reply: AudioPost) {
        val liked = reply.id !in likedByMe
        likedByMe = if (liked) likedByMe + reply.id else likedByMe - reply.id
        likeCounts = likeCounts + (reply.id to maxOf(0, (likeCounts[reply.id] ?: 0) + if (liked) 1 else -1))
        if (!liked) return
        val signer = keyManager.makeSigner().getOrNull() ?: return
        runCatching { relayPool.publish(NostrActions.reaction(reply.id, reply.pubkey, signer)) }
    }

    /** Deletes your own reply. Null when it couldn't be signed, else whether a relay confirmed. */
    suspend fun delete(reply: AudioPost): Boolean? {
        if (reply.pubkey != myPubkey) return null
        val signer = keyManager.makeSigner().getOrNull() ?: return null
        val event = runCatching { NostrActions.deletion(listOf(reply.id to NostrKind.VOICE_COMMENT), signer) }.getOrNull() ?: return null
        val confirmed = relayPool.publishConfirmed(event)
        MPDeletedClips.add(reply.id)
        replies = replies.filterNot { it.id == reply.id }
        save()
        return confirmed
    }
}

/** Keeps one loader per clip, so an open thread doesn't reload while the feed redraws. */
class MPThreadStore(private val make: (AudioPost) -> MPRepliesLoader) {
    private val loaders = mutableMapOf<String, MPRepliesLoader>()
    fun loader(post: AudioPost) = loaders.getOrPut(post.id) { make(post) }
    fun clear() = loaders.clear()
}

@Composable
fun rememberThreadStore(pubkey: String): MPThreadStore {
    val context = LocalContext.current.applicationContext
    val pool: RelayPool = koinInject()
    val feed: FeedService = koinInject()
    val profiles: ProfileService = koinInject()
    val keys: KeyManager = koinInject()
    val blocks: BlockList = koinInject()
    val gson: Gson = koinInject()
    return remember(pubkey) { MPThreadStore { MPRepliesLoader(it, context, pool, feed, profiles, keys, blocks, gson) } }
}

/** A small player of its own (replies, previews), released when the screen goes away. */
@Composable
fun rememberAuxPlayer(): AudioPlayer {
    val koin = org.koin.compose.getKoin()
    val player = remember { koin.get<AudioPlayer>(named("aux")) }
    DisposableEffect(player) { onDispose { player.release() } }
    return player
}

@Composable
fun MPReplyRow(
    reply: AudioPost, isPlaying: Boolean, progress: () -> Float, modifier: Modifier = Modifier, compact: Boolean = true,
    likes: Int, liked: Boolean, onLike: () -> Unit, onDelete: (() -> Unit)? = null, onPlay: () -> Unit
) {
    val palette = LocalMPPalette.current
    Row(modifier.heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        MPAvatar(reply.username, reply.avatarUrl, size = if (compact) 26.dp else 36.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Medium, color = palette.text)) { append(reply.username) }
                    withStyle(SpanStyle(color = palette.secondaryText)) { append(" · " + reply.relativeTimestamp) }
                },
                fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(
                    Modifier.size(34.dp).mpTap(label = "${if (isPlaying) "Pause" else "Play"} ${reply.username}'s reply", onClick = onPlay),
                    contentAlignment = Alignment.CenterStart
                ) { Icon(if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.text, modifier = Modifier.size(20.dp)) }
                MPWaveform(mpSeed(reply.id), Modifier.weight(1f).height(20.dp), progress = { if (isPlaying) progress() else 0f }, spacing = 2.5.dp)
                if (reply.duration > 0) Text(mpClock(reply.duration), style = MPFont.metaDigits, fontSize = 12.5.sp, color = palette.secondaryText)
            }
        }
        Row(
            Modifier.defaultMinSize(44.dp, 40.dp).mpTap(label = "Like reply, $likes", onClick = onLike),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
        ) {
            Icon(if (liked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder, null, tint = if (liked) palette.accent else palette.icon, modifier = Modifier.size(19.dp))
            if (likes > 0) Text("$likes", style = MPFont.count, color = palette.secondaryText)
        }
        if (onDelete != null) Box(Modifier.size(40.dp).mpTap(label = "Delete your reply", onClick = onDelete), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.DeleteOutline, null, tint = palette.secondaryText, modifier = Modifier.size(19.dp))
        }
    }
}

/** Up to three replies under a card, with "View all" and "Reply with your voice". */
@Composable
fun MPReplyThread(loader: MPRepliesLoader, player: AudioPlayer, requireLogin: (() -> Unit) -> Unit, onViewAll: () -> Unit, onReply: () -> Unit) {
    val palette = LocalMPPalette.current
    val playback by player.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(loader) { loader.load() }
    Column(
        Modifier.padding(start = 18.dp, top = 5.dp, bottom = 8.dp)
            .drawBehind { drawRect(palette.rim, Offset.Zero, Size(1.5.dp.toPx(), size.height)) }
            .padding(start = 14.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (loader.isLoading && loader.replies.isEmpty()) Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.CenterStart) { MPSpinner(size = 20.dp) }
        else if (loader.replies.isEmpty()) Box(Modifier.heightIn(min = 34.dp), contentAlignment = Alignment.CenterStart) {
            Text("No replies yet. Be the first.", style = MPFont.meta, color = palette.secondaryText)
        }
        loader.replies.take(3).forEach { reply ->
            MPReplyRow(
                reply, playback.currentPostId == reply.id && playback.isPlaying, { playback.progress },
                likes = loader.likeCounts[reply.id] ?: 0, liked = reply.id in loader.likedByMe,
                onLike = { requireLogin { scope.launch { loader.toggleLike(reply) } } }
            ) { player.toggle(reply.audioUrl, reply.id) }
        }
        if (loader.replies.size > 3) Box(Modifier.heightIn(min = 34.dp).mpTap(onClick = onViewAll), contentAlignment = Alignment.CenterStart) {
            Text("View all ${loader.replies.size} replies", style = MPFont.meta, color = palette.secondaryText)
        }
        MPGlassButton("Reply with your voice", Modifier.padding(top = 2.dp), Icons.Outlined.MicNone, 38.dp, 14, onClick = onReply)
    }
}

/** All the replies to a clip. */
@Composable
fun MPRepliesPage(loader: MPRepliesLoader, requireLogin: (() -> Unit) -> Unit, onReply: () -> Unit, onDeleted: () -> Unit, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val player = rememberAuxPlayer()
    val playback by player.state.collectAsState()
    val scope = rememberCoroutineScope()
    var deleting by remember { mutableStateOf<AudioPost?>(null) }
    LaunchedEffect(loader) { loader.load() }
    val count = loader.replies.size
    Box(Modifier.fillMaxSize()) {
        MPSheetPage(if (count == 0) "Voice replies" else if (count == 1) "1 voice reply" else "$count voice replies", trailing = "Done", onTrailing = onDone) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 22.dp, end = 16.dp, top = 8.dp, bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text("On: " + loader.post.title.ifBlank { "Voice note" }, fontSize = 15.sp, color = palette.secondaryText, maxLines = 2)
                    Spacer(Modifier.height(10.dp))
                    MPPrimaryButton("Reply with your voice", icon = Icons.Outlined.MicNone, height = 50.dp, onClick = onReply)
                }
                if (loader.replies.isEmpty()) item {
                    Box(Modifier.fillMaxWidth().padding(top = 30.dp), contentAlignment = Alignment.Center) {
                        if (loader.isLoading) MPSpinner() else Text("No replies yet. Be the first.", fontSize = 15.sp, color = palette.secondaryText)
                    }
                }
                items(loader.replies, key = { it.id }) { reply ->
                    val playing = playback.currentPostId == reply.id
                    MPReplyRow(
                        reply, playing && playback.isPlaying, { playback.progress },
                        Modifier.mpCard(playing).padding(horizontal = 12.dp, vertical = 6.dp), compact = false,
                        likes = loader.likeCounts[reply.id] ?: 0, liked = reply.id in loader.likedByMe,
                        onLike = { requireLogin { scope.launch { loader.toggleLike(reply) } } },
                        onDelete = if (reply.pubkey == loader.myPubkey && reply.pubkey.isNotEmpty()) ({ deleting = reply }) else null
                    ) { player.toggle(reply.audioUrl, reply.id) }
                }
            }
        }
        MPChoiceSheet(
            deleting, { deleting = null }, { "Delete your reply?" },
            { "MiniPod asks every relay to remove it. Most do, but some may keep a copy." }
        ) { reply ->
            listOf(MPChoice("Delete", destructive = true) {
                if (playback.currentPostId == reply.id) player.stop()
                scope.launch {
                    when (loader.delete(reply)) {
                        true -> { toasts.show("Reply deleted", ToastType.Success); onDeleted() }
                        false -> { toasts.show("Deleted here. Some relays may keep a copy", ToastType.Info); onDeleted() }
                        null -> toasts.show("Couldn't delete this reply. Try again", ToastType.Error)
                    }
                }
            })
        }
    }
}

/**
 * The big round mic: hold to talk, or tap to start and stop. [onStart] returns false when the
 * recording couldn't start (the microphone permission is being asked for).
 */
@Composable
fun MPMicButton(isRecording: Boolean, size: Dp, label: String, modifier: Modifier = Modifier, onHolding: (Boolean) -> Unit = {}, onStart: () -> Boolean, onStop: () -> Unit, cassette: Boolean = false) {
    val palette = LocalMPPalette.current
    var holding by remember { mutableStateOf(false) }
    val recording by rememberUpdatedState(isRecording)
    val start by rememberUpdatedState(onStart)
    val stop by rememberUpdatedState(onStop)
    val pulse = rememberInfiniteTransition(label = "pulse")
    val ring by pulse.animateFloat(0f, 1f, infiniteRepeatable(tween(1200), RepeatMode.Restart), label = "ring")
    Box(
        modifier.size(size * 1.36f).semantics {
            contentDescription = if (isRecording) "Stop recording" else label
            role = Role.Button
            onClick { if (recording) stop() else start(); true }
        }.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown().consume()
                val startedAt = System.currentTimeMillis()
                val wasRecording = recording
                val started = !wasRecording && start()
                if (started) { holding = true; onHolding(true) }
                waitForUpOrCancellation()
                val held = System.currentTimeMillis() - startedAt
                if (holding) { holding = false; onHolding(false) }
                // Held: letting go stops. Tapped: it keeps recording until the next tap.
                if (wasRecording || (started && held >= 500)) stop()
            }
        },
        contentAlignment = Alignment.Center
    ) {
        if (isRecording) Box(
            Modifier.size(size).scale(1f + ring * 0.32f).border(3.dp, MPRecordRed.copy(alpha = 0.35f * (1 - ring)), CircleShape)
        )
        if (cassette) {
            // The one thing to press is the one orange thing on the screen; a red stop square on
            // graphite while recording.
            Box(
                Modifier.size(size).scale(if (holding) 0.94f else 1f)
                    .shadow(12.dp, CircleShape).clip(CircleShape)
                    .background(androidx.compose.ui.graphics.Brush.verticalGradient(if (isRecording) listOf(palette.playingSlabTop, palette.playingSlabBottom) else listOf(palette.signal, palette.signal)))
                    .border(1.dp, palette.rim, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (isRecording) Box(Modifier.size(size * 0.32f).clip(androidx.compose.foundation.shape.RoundedCornerShape(size * 0.08f)).background(androidx.compose.ui.graphics.Color(0xFFFF3B30)))
                else Icon(Icons.Filled.Mic, null, tint = palette.onSignal, modifier = Modifier.size(size * 0.32f))
            }
            Box(
                Modifier.size(size + (if (isRecording) 14.dp else 22.dp)).scale(if (holding) 0.94f else 1f)
                    .border(if (isRecording) 3.dp else 7.dp, palette.signal.copy(alpha = if (isRecording) 1f else 0.35f), CircleShape)
            )
            return@Box
        }
        Box(Modifier.size(size + 20.dp).clip(CircleShape).background(if (isRecording) MPRecordRed.copy(alpha = 0.2f) else palette.glassSelected))
        Box(
            Modifier.size(size).scale(if (holding) 0.94f else 1f).clip(CircleShape).background(if (isRecording) MPRecordRed else palette.accent),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (isRecording) Icons.Filled.Stop else Icons.Outlined.MicNone, null,
                tint = if (isRecording) androidx.compose.ui.graphics.Color.White else palette.onAccent, modifier = Modifier.size(size * 0.42f)
            )
        }
    }
}

/** Runs [granted] once the microphone may be used; asks the first time. Returns true if it ran. */
@Composable
fun rememberMicGate(onDenied: () -> Unit): (granted: () -> Unit) -> Boolean {
    val context = LocalContext.current
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { ok -> if (!ok) onDenied() }
    return remember {
        { granted ->
            val ok = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (ok) granted() else launcher.launch(android.Manifest.permission.RECORD_AUDIO)
            ok
        }
    }
}

const val MP_MAX_SECONDS = 120

/** "Your voice reply": what you're replying to, the mic, then preview and Send, then "Reply sent". */
@Composable
fun MPReplyRecordPage(post: AudioPost, onSent: () -> Unit, onClose: () -> Unit) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val toasts = LocalToastStore.current
    val vm: RecordingViewModel = koinViewModel(key = "reply-${post.id}")
    val state by vm.uiState.collectAsState()
    val preview = rememberAuxPlayer()
    val playback by preview.state.collectAsState()
    var holding by remember { mutableStateOf(false) }
    val gate = rememberMicGate { toasts.show("Allow the microphone to record", ToastType.Error) }
    val recording = state.phase == RecordingPhase.Recording
    val busy = state.phase == RecordingPhase.Publishing
    val hasClip = state.recordedFile != null && (state.phase == RecordingPhase.Preview || state.phase == RecordingPhase.Metadata || busy)

    fun stop() { if (vm.uiState.value.phase == RecordingPhase.Recording) { haptics.medium(); vm.stopRecording() } }
    fun close() { if (!busy) { vm.discard(); onClose() } }

    LaunchedEffect(Unit) { if (vm.uiState.value.phase == RecordingPhase.Done) vm.discard() }
    LaunchedEffect(state.elapsedSeconds) { if (recording && state.elapsedSeconds >= MP_MAX_SECONDS) stop() }
    LaunchedEffect(state.phase) { if (state.phase == RecordingPhase.Done) onSent() }
    androidx.activity.compose.BackHandler { close() }

    MPSheetPage(
        if (state.phase == RecordingPhase.Done) "" else "Your voice reply",
        leading = if (state.phase == RecordingPhase.Done) null else "Cancel", onLeading = ::close
    ) {
        Column(
            Modifier.fillMaxSize().navigationBarsPadding().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            if (state.phase == RecordingPhase.Done) {
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(84.dp).clip(CircleShape).background(palette.accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Check, null, tint = palette.onAccent, modifier = Modifier.size(44.dp))
                }
                Text("Reply sent", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = palette.text)
                Text("${post.username} and other listeners can hear it under the clip.", fontSize = 15.sp, color = palette.secondaryText, textAlign = TextAlign.Center)
                Spacer(Modifier.weight(1f))
                MPPrimaryButton("Back to listening") { vm.discard(); onClose() }
                return@Column
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp).mpCard().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MPAvatar(post.username, post.avatarUrl)
                Column {
                    Text("Replying to ${post.username}", style = MPFont.meta, color = palette.secondaryText)
                    Text(post.title.ifBlank { "Voice note" }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 2)
                }
            }
            Spacer(Modifier.weight(1f))
            MPMicButton(recording, 120.dp, "Record your reply", onHolding = { holding = it }, onStart = {
                if (busy) false else gate {
                    preview.stop()
                    if (hasClip) vm.discard()
                    haptics.medium()
                    vm.startRecording(context)
                }
            }, onStop = ::stop)
            Text(mpClock(if (recording) state.elapsedSeconds else state.finalDurationSeconds), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = palette.text, style = MPFont.metaDigits.copy(fontSize = 30.sp))
            Text(
                when {
                    recording && holding -> "Let go to preview it"
                    recording -> "Tap to stop · up to 2 minutes"
                    hasClip -> "Listen back, then send. Hold the mic to record again."
                    else -> "Hold to talk, or tap to start"
                },
                fontSize = 15.sp, color = palette.secondaryText, textAlign = TextAlign.Center
            )
            state.errorMessage?.let { Text(it, fontSize = 14.sp, color = palette.destructive, textAlign = TextAlign.Center) }
            Spacer(Modifier.weight(1f))
            if (hasClip) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val uri = state.recordedFile?.let { android.net.Uri.fromFile(it).toString() }.orEmpty()
                    val playing = playback.isPlaying && playback.currentUrl == uri
                    MPGlassButton(if (playing) "Pause" else "Play preview", Modifier.weight(1f), if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, 50.dp, 16, FontWeight.SemiBold) {
                        preview.toggle(uri, "preview")
                    }
                    MPCircleButton(Icons.Outlined.DeleteOutline, "Discard and record again", size = 50.dp) { preview.stop(); vm.discard() }
                }
                MPPrimaryButton(if (busy) "Sending…" else "Send reply", busy = busy) { preview.stop(); vm.publishPost(replyTo = post) }
            }
        }
    }
}
