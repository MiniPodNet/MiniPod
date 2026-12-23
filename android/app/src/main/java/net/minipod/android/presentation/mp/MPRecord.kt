package net.minipod.android.presentation.mp

import androidx.compose.ui.text.font.FontFamily

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.selected
import kotlinx.coroutines.launch
import net.minipod.android.core.services.PrivateMessageService.FriendsClip
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import net.minipod.android.presentation.feed.FeedViewModel
import net.minipod.android.presentation.recording.RecordingPhase
import net.minipod.android.presentation.recording.RecordingViewModel
import org.koin.androidx.compose.koinViewModel
import kotlin.math.abs
import kotlin.math.sin

// The Record tab, one step at a time: first only the big mic and Upload; once there's a clip, one
// panel to play it back, title it, tag it and post. Mirrors iOS MPRecordView.swift.

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MPRecordScreen(
    signedIn: Boolean, privateArea: MPPrivateArea, friendList: net.minipod.android.core.nostr.FriendList,
    /** The key is in a signer app, which may ask for every friend. */
    usesSignerApp: Boolean, onFriends: () -> Unit, onSignIn: () -> Unit, onPosted: () -> Unit, onBarHidden: (Boolean) -> Unit
) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val haptics = rememberHaptics()
    val vm: RecordingViewModel = koinViewModel(key = "record")
    val feedVM: FeedViewModel = koinViewModel()
    val state by vm.uiState.collectAsState()
    val preview = rememberAuxPlayer()
    val playback by preview.state.collectAsState()
    var holding by remember { mutableStateOf(false) }
    var importedName by rememberSaveable { mutableStateOf<String?>(null) }
    var hashtagText by rememberSaveable { mutableStateOf("") }
    var showHashtags by rememberSaveable { mutableStateOf(false) }
    var language by remember { mutableStateOf(MPLanguage.spoken) }
    val gate = rememberMicGate { toasts.show("Allow the microphone to record", ToastType.Error) }

    // "everyone", "friends" or "me": the last choice, or empty until the first one, so a first clip is
    // never public by accident.
    var audience by remember { mutableStateOf(MPStore.prefs.getString("mp.speakAudience", "").orEmpty()) }
    var friendsProblem by remember { mutableStateOf<String?>(null) }
    fun choose(value: String) { if (value != audience) friendsProblem = null; audience = value; MPStore.prefs.edit().putString("mp.speakAudience", value).apply() }
    // Someone blocked hears nothing, also when still on the list.
    val friends = friendList.friends - privateArea.blocked
    val scope = rememberCoroutineScope()
    // The clip on its way to Friends, kept while someone hasn't got it yet. [friendsClip] is set
    // again after each try, and [reached] counts along, so the screen follows.
    var friendsClip by remember { mutableStateOf<FriendsClip?>(null) }
    var sendingToFriends by remember { mutableStateOf(false) }
    var reached by remember { mutableStateOf(0) }
    // Part of the clip is already with friends: finish or delete it, don't switch.
    val partlySent = friendsClip?.takeIf { reached > 0 }

    val recording = state.phase == RecordingPhase.Recording
    val publishing = state.phase == RecordingPhase.Publishing
    val sending = publishing || sendingToFriends
    val hasClip = state.recordedFile != null && state.phase in setOf(RecordingPhase.Preview, RecordingPhase.Metadata, RecordingPhase.Publishing)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            importedName = mpFileName(context, uri)
            friendsClip = null; reached = 0; friendsProblem = null
            vm.importAudioFromDevice(context, uri)
        }
    }

    fun reset() {
        preview.stop()
        vm.discard()
        importedName = null
        hashtagText = ""
        showHashtags = false
        friendsClip = null; reached = 0; friendsProblem = null
    }
    fun sendToFriends() {
        val file = state.recordedFile ?: return
        if (friends.isEmpty() || sendingToFriends) return
        preview.stop()
        friendsProblem = null
        sendingToFriends = true
        val title = state.title.trim()
        val seconds = maxOf(1, state.finalDurationSeconds)
        scope.launch {
            try {
                val signer = privateArea.signer() ?: throw IllegalStateException("Sign in to send this clip.")
                // Trying again after some people got it: the same clip, only to the others.
                val clip = friendsClip?.takeIf { it.delivered.isNotEmpty() && it.sender == signer.publicKeyHex }?.also { it.keepOnly(friends.toSet()) }
                    ?: FriendsClip(title, mpMimeType(file), seconds, signer.publicKeyHex, friends)
                friendsClip = clip
                reached = clip.delivered.size
                if (clip.waiting.isNotEmpty()) privateArea.store.sendToFriends(clip, file, signer) { if (friendsClip === clip) reached = it }
                // Another account was chosen, or the clip was deleted, meanwhile.
                if (friendsClip !== clip) return@launch
                val missed = clip.waiting
                if (missed.isEmpty()) {
                    haptics.medium()
                    toasts.show(if (clip.delivered.size == 1) "Sent to 1 friend" else "Sent to ${clip.delivered.size} friends", ToastType.Success)
                    reset()
                } else {
                    val names = missed.take(3).joinToString(", ") { privateArea.store.firstName(it) }
                    friendsProblem = "${clip.delivered.size} of ${clip.friends.size} got it. Not yet: $names${if (missed.size > 3) " and ${missed.size - 3} more" else ""}."
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                friendsProblem = when (e) {
                    is net.minipod.android.core.services.PrivateMessageService.SendError.NotDelivered -> "It didn't reach anyone. Check your connection and try again."
                    is java.io.FileNotFoundException -> "This recording isn't on your phone any more. Record it again."
                    is java.io.IOException -> "Couldn't send it. Check your connection and try again."
                    else -> e.message ?: "Couldn't send it. Try again."
                }
            } finally { sendingToFriends = false }
        }
    }
    fun keepForMe() {
        val file = state.recordedFile ?: return
        if (sendingToFriends) return
        preview.stop()
        friendsProblem = null
        reached = 0
        sendingToFriends = true
        val title = state.title.trim()
        val seconds = maxOf(1, state.finalDurationSeconds)
        scope.launch {
            try {
                val signer = privateArea.signer() ?: throw IllegalStateException("Sign in to save this clip.")
                // Trying again: the same clip, so its audio isn't uploaded twice.
                val clip = friendsClip?.takeIf { it.onlyMe && it.sender == signer.publicKeyHex }?.also { it.title = title }
                    ?: FriendsClip(title, mpMimeType(file), seconds, signer.publicKeyHex, emptyList(), onlyMe = true)
                friendsClip = clip
                privateArea.store.sendToFriends(clip, file, signer) {}
                if (friendsClip !== clip) return@launch
                haptics.medium()
                toasts.show("Saved for you. It's on Home, under Follow.", ToastType.Success)
                reset()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                friendsProblem = if (e is java.io.FileNotFoundException) "This recording isn't on your phone any more. Record it again."
                    else "Couldn't save it. Check your connection and try again."
            } finally { sendingToFriends = false }
        }
    }
    fun stop() { if (vm.uiState.value.phase == RecordingPhase.Recording) { haptics.medium(); vm.stopRecording() } }
    fun addHashtags(new: List<String>) {
        var tags = vm.uiState.value.tags
        for (tag in new) {
            if (tag in tags) continue
            if (tags.size >= MPHashtags.LIMIT) { toasts.show("Up to ${MPHashtags.LIMIT} hashtags", ToastType.Info); break }
            tags = tags + tag
        }
        vm.setTags(tags)
    }
    fun addTyped() { addHashtags(MPHashtags.parse(hashtagText)); hashtagText = "" }

    LaunchedEffect(state.elapsedSeconds) { if (recording && state.elapsedSeconds >= MP_MAX_SECONDS) stop() }
    LaunchedEffect(state.phase) {
        if (state.phase == RecordingPhase.Done) { toasts.show("Posted", ToastType.Success); reset(); onPosted() }
    }
    // Leaving the tab mid-recording ends it; the clip is kept.
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { stop() } }

    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val full = maxHeight
        Column(
            Modifier.fillMaxWidth().nestedScroll(rememberBarScroll(onBarHidden)).verticalScroll(rememberScrollState())
                .heightIn(min = full).navigationBarsPadding().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!signedIn) {
                Column(Modifier.fillMaxWidth().recordPanel().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Icon(Icons.Outlined.MicNone, null, tint = palette.icon, modifier = Modifier.size(38.dp))
                    Text("Share your voice", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = palette.text)
                    Text("Talk to everyone, or only to your friends.", fontSize = 16.sp, color = palette.secondaryText, textAlign = TextAlign.Center)
                    MPPrimaryButton("Get started", onClick = onSignIn)
                }
                return@Column
            }
            val showPanel = hasClip && !recording
            if (!showPanel) {
                Heading(recording)
                Spacer(Modifier.weight(1f).heightIn(min = 12.dp))
            }
            fun startRecording(): Boolean = if (sending) false else gate {
                if (hasClip) vm.discard()
                friendsClip = null; reached = 0; friendsProblem = null
                preview.stop()
                importedName = null
                feedVM.audioPlayer.pause()
                haptics.medium()
                vm.startRecording(context)
            }
            val clipUri = state.recordedFile?.let { Uri.fromFile(it).toString() }.orEmpty()
            val previewLoaded = clipUri.isNotEmpty() && playback.currentUrl == clipUri
            val previewPlaying = previewLoaded && playback.isPlaying
            fun togglePreview() { feedVM.audioPlayer.pause(); preview.toggle(clipUri, "preview") }
            if (showPanel) {
                // Once there's a clip, the screen plays it back before anything is posted:
                // listen, tap or drag the dots to jump, then send it below, delete it, or record again.
                Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    MPDotScreen(
                        seed = state.recordedFile?.name.orEmpty().fold(7) { a, ch -> (a * 31 + ch.code) and 0x7fffffff },
                        progress = if (previewLoaded) playback.progress else 0f, isPlaying = previewPlaying,
                        elapsed = if (previewLoaded) (playback.positionMs / 1000).toInt() else 0, length = state.finalDurationSeconds,
                        trailing = "PREVIEW", modifier = Modifier.padding(horizontal = 4.dp),
                        onSeek = { f -> if (previewLoaded) preview.seekTo(f) else togglePreview() }
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                        PreviewSideButton(Icons.Outlined.DeleteOutline, "Delete") { if (!sending) { haptics.light(); reset() } }
                        MPRingPlayButton(previewPlaying, if (previewLoaded) playback.progress else 0f, size = 58.dp) { togglePreview() }
                        PreviewSideButton(Icons.Outlined.MicNone, "Record again") { haptics.light(); startRecording() }
                    }
                    Text(
                        (importedName?.let { "$it · Listen, then send" } ?: "Listen back, then send").uppercase(),
                        fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, letterSpacing = 1.4.sp,
                        color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 8.dp)
                    )
                    state.errorMessage?.let { Text(it, fontSize = 14.sp, color = Color(0xFFFF8A80), textAlign = TextAlign.Center) }
                }
            } else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                // A small meter and clock, so the mic stays the main thing on the screen.
                Column(
                    Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {
                        contentDescription = if (recording) "Recording, ${mpClock(state.elapsedSeconds)} of 2 minutes" else "Up to 2 minutes"
                    },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(Modifier.width(180.dp)) { LiveBars(state.amplitudeBars, recording, hasClip, height = 30.dp) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (recording) Box(Modifier.size(7.dp).clip(CircleShape).background(MPRecordRed))
                        Text(
                            "${mpClock(if (recording) state.elapsedSeconds else state.finalDurationSeconds)} / 2:00",
                            fontSize = 14.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace,
                            color = if (recording) palette.text else palette.secondaryText
                        )
                    }
                }
                MPMicButton(recording, 130.dp, "Record", onHolding = { holding = it }, onStart = ::startRecording, onStop = ::stop, cassette = true)
                Text(
                    if (recording) (if (holding) "Let go to finish" else "Tap the button to stop") else "Hold to talk, or tap to start",
                    fontSize = 15.sp, color = palette.secondaryText, modifier = Modifier.padding(top = 2.dp)
                )
                state.errorMessage?.let { Text(it, fontSize = 14.sp, color = palette.destructive, textAlign = TextAlign.Center) }
            }
            if (!showPanel) {
                // Upload: a quiet link under the mic, the second way to make a clip. Kept in place
                // while recording, so the mic doesn't jump under the finger.
                Row(
                    Modifier.alpha(if (recording) 0f else 1f).fillMaxWidth().heightIn(min = 44.dp)
                        .mpTap(label = "Upload an audio file. MP3, M4A, WAV or AAC") { if (!recording) picker.launch("audio/*") },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.FileUpload, null, tint = palette.signal, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Upload an audio file", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.signal)
                }
                Spacer(Modifier.weight(1f).heightIn(min = 12.dp))
                return@Column
            }

            // Everything needed to post the clip, in one place.
            Column(Modifier.fillMaxWidth().recordPanel().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MPTextField(
                    state.title, vm::updateTitle, "Add a title (optional)", minHeight = 48,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done)
                )
                Text("Who can hear this?", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = palette.hiText, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
                AudienceChoice(audience == "everyone", Icons.Outlined.Public, "Everyone", "On Home. Anyone can play and share it.", enabled = !sending && partlySent == null) {
                    haptics.light(); choose("everyone")
                }
                AudienceChoice(
                    audience == "friends", Icons.Outlined.Lock, "Friends",
                    when (friends.size) {
                        0 -> "Only people you pick. You have none yet."
                        1 -> "Only ${privateArea.store.firstName(friends[0])}."
                        else -> "Only the ${friends.size} people you picked."
                    }, enabled = !sending
                ) { haptics.light(); choose("friends"); if (friends.isEmpty()) onFriends() }
                AudienceChoice(audience == "me", Icons.Outlined.Person, "Only me", "On your Home, under Follow. Nobody else can hear it.", enabled = !sending && partlySent == null) {
                    haptics.light(); choose("me")
                }
                if (audience == "everyone") {
                    // Hashtags decide which topics the clip shows under. Closed, it's one row.
                    Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 40.dp).mpTap(label = if (state.tags.isEmpty()) "Hashtags, none" else "Hashtags: " + state.tags.joinToString(", ")) { showHashtags = !showHashtags },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Hashtags", fontSize = 15.sp, color = palette.secondaryText)
                            Text(
                                if (state.tags.isEmpty()) "Help people find it" else state.tags.joinToString(" ") { "#$it" }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                color = if (state.tags.isEmpty()) palette.secondaryText else palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.End, modifier = Modifier.weight(1f)
                            )
                            Icon(Icons.Outlined.KeyboardArrowDown, null, tint = palette.text, modifier = Modifier.size(18.dp).rotate(if (showHashtags) 180f else 0f))
                        }
                        if (MPClipFilters.isNews(state.tags)) Text("News leaves the feeds after ${MPClipFilters.NEWS_DAYS} days. It stays on your profile.", style = MPFont.meta, color = palette.secondaryText)
                        if (showHashtags) {
                            // What was picked, then the topics; a picked topic is followed by its sub-topics.
                            val offered = MPClipFilters.topicList.flatMap { (name, subs) ->
                                val topic = name.lowercase()
                                val lower = subs.map { it.lowercase() }
                                listOf(topic) + if (topic in state.tags || lower.any { it in state.tags }) lower else emptyList()
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                (state.tags.filter { it !in offered } + offered).distinct().forEach { tag ->
                                    val on = tag in state.tags
                                    MPChip("#$tag", on) { if (on) vm.setTags(state.tags - tag) else addHashtags(listOf(tag)) }
                                }
                            }
                            MPTextField(
                                // A space or comma finishes a hashtag, as people expect.
                                hashtagText, { hashtagText = it; if (it.endsWith(" ") || it.endsWith(",")) addTyped() }, "Add your own", minHeight = 46,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { addTyped() }),
                                leading = { Text("#", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.secondaryText) }
                            )
                        }
                    }
                    PickerRow("Spoken in", MPLanguage.name(language), null, MPLanguage.spokenChoices.map { it.second }) { i ->
                        language = MPLanguage.spokenChoices[i].first
                        MPLanguage.spoken = language
                    }
                } else if (audience == "friends") {
                    if (friends.isNotEmpty()) Box(Modifier.fillMaxWidth().heightIn(min = 40.dp).mpTap(onClick = onFriends), contentAlignment = Alignment.Center) {
                        Text("Change friends", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
                    }
                    val note = friendsProblem ?: "Your signer app may ask you once for each friend.".takeIf { usesSignerApp && friends.size > 1 }
                    note?.let {
                        Text(it, fontSize = 14.sp, color = if (friendsProblem != null) palette.destructive else palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                    }
                } else if (audience == "me") friendsProblem?.let {
                    Text(it, fontSize = 14.sp, color = palette.destructive, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
                MPPrimaryButton(
                    when {
                        sendingToFriends && audience == "me" -> "Saving…"
                        sendingToFriends -> if (reached == 0) "Sending…" else "Sent to $reached of ${friendsClip?.friends?.size ?: friends.size}"
                        publishing -> if (state.uploadProgress > 0f && state.uploadProgress < 1f) "Uploading ${(state.uploadProgress * 100).toInt()}%" else "Posting…"
                        audience == "everyone" -> "Post for everyone"
                        audience == "me" -> if (friendsProblem == null) "Save for only me" else "Try again"
                        audience != "friends" -> "Choose who can hear it"
                        friends.isEmpty() -> "Choose friends"
                        partlySent != null -> "Try again"
                        friends.size == 1 -> "Send to ${privateArea.store.firstName(friends[0])}"
                        else -> "Send to ${friends.size} friends"
                    }, enabled = audience.isNotEmpty(), busy = sending, signal = true,
                    icon = Icons.Outlined.Lock.takeIf { audience == "me" || audience == "friends" && friends.isNotEmpty() }
                ) {
                    when {
                        audience == "everyone" -> { addTyped(); preview.stop(); vm.publishPost(language = language) }
                        audience == "me" -> keepForMe()
                        friends.isEmpty() -> onFriends()
                        else -> sendToFriends()
                    }
                }
                if (audience == "everyone" && state.errorMessage != null && !publishing) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    MPTextButton("Save as draft instead", size = 15, weight = FontWeight.SemiBold) {
                        vm.saveDraft(onSaved = { toasts.show("Saved to drafts", ToastType.Success); reset() }, onError = { toasts.show("Couldn't save the draft", ToastType.Error) })
                    }
                }
            }
        }
    }
}

/** One of the answers to "Who can hear this?". */
@Composable
private fun AudienceChoice(on: Boolean, icon: ImageVector, title: String, detail: String, enabled: Boolean, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier.fillMaxWidth().alpha(if (enabled || on) 1f else 0.5f).clip(shape).background(if (on) palette.signal.copy(alpha = 0.12f) else palette.glassFill)
            .border(if (on) 2.dp else 1.dp, if (on) palette.signal else palette.rim, shape)
            .semantics(mergeDescendants = true) { selected = on }
            .mpTap(enabled = enabled, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick).padding(horizontal = 15.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, null, tint = if (on) palette.signal else palette.text, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText)
            Text(detail, fontSize = 14.sp, color = palette.secondaryText)
        }
        Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
            tint = if (on) palette.signal else palette.secondaryText, modifier = Modifier.size(24.dp))
    }
}

/** The type named in the private note, so other apps know how to play it. */
private fun mpMimeType(file: java.io.File) = when (file.extension.lowercase()) {
    "mp3" -> "audio/mpeg"
    "wav" -> "audio/wav"
    "ogg", "oga" -> "audio/ogg"
    "opus" -> "audio/opus"
    "aac" -> "audio/aac"
    else -> "audio/mp4"
}

@Composable
private fun PreviewSideButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Column(Modifier.mpTap(label = label, onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(46.dp).mpGlass(CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = palette.text, modifier = Modifier.size(19.dp))
        }
        Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = palette.secondaryText)
    }
}

@Composable
private fun Modifier.recordPanel(): Modifier {
    val palette = LocalMPPalette.current
    val shape = RoundedCornerShape(28.dp)
    return clip(shape).background(Brush.verticalGradient(listOf(palette.cardTop, palette.cardBottom))).border(1.dp, palette.rim, shape)
}

@Composable
private fun Heading(recording: Boolean) {
    val palette = LocalMPPalette.current
    val blink = rememberInfiniteTransition(label = "blink")
    val dot by blink.animateFloat(1f, 0.35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "dot")
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) { heading() }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (recording) Box(Modifier.size(10.dp).alpha(dot).clip(CircleShape).background(MPRecordRed))
            Text(if (recording) "Recording" else "Share your voice", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = palette.text)
        }
        Text(if (recording) "Speak naturally. Up to 2 minutes." else "Record first. You choose who hears it after.", fontSize = 16.sp, color = palette.secondaryText)
    }
}

/** While recording, the bars follow the voice and also ripple gently, so a pause looks alive. */
@Composable
private fun LiveBars(levels: List<Float>, recording: Boolean, hasClip: Boolean, height: androidx.compose.ui.unit.Dp = 44.dp) {
    val palette = LocalMPPalette.current
    val ripple = rememberInfiniteTransition(label = "ripple")
    val t by ripple.animateFloat(0f, (Math.PI * 2).toFloat(), infiniteRepeatable(tween(1256, easing = LinearEasing)), label = "t")
    Canvas(Modifier.fillMaxWidth().height(height).padding(horizontal = 10.dp)) {
        val gap = 2.dp.toPx()
        val width = (size.width - gap * 29) / 30
        for (i in 0 until 30) {
            val level = when {
                recording -> maxOf(levels.getOrElse(i) { 0f }.coerceIn(0f, 1f), 0.18f + 0.2f * (sin(t + i * 0.55f) + 1))
                hasClip -> 0.18f + abs(sin((i + 2) * 1.7f)) * 0.82f
                else -> 0.12f
            }
            val h = maxOf(4.dp.toPx(), size.height * level.coerceAtMost(1f))
            drawRoundRect(if (recording) palette.accent else palette.wave, Offset(i * (width + gap), (size.height - h) / 2), Size(width, h), CornerRadius(2.dp.toPx()))
        }
    }
}

/** One row with a menu: a label, and the choice as a glass pill. */
@Composable
private fun PickerRow(label: String, value: String, icon: ImageVector?, choices: List<String>, onPick: (Int) -> Unit) {
    val palette = LocalMPPalette.current
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 15.sp, color = palette.secondaryText, modifier = Modifier.weight(1f))
        Box {
            Row(
                Modifier.heightIn(min = 38.dp).mpGlass(CircleShape).semantics { contentDescription = "$label: $value" }.mpTap { open = true }.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (icon != null) Icon(icon, null, tint = palette.text, modifier = Modifier.size(16.dp))
                Text(value, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
                Icon(Icons.Outlined.KeyboardArrowDown, null, tint = palette.text, modifier = Modifier.size(16.dp))
            }
            DropdownMenu(open, { open = false }, containerColor = if (palette.isLight) Color.White else Color(0xFF1E1E20), shape = RoundedCornerShape(18.dp)) {
                choices.forEachIndexed { i, choice ->
                    DropdownMenuItem(
                        { Text(choice, fontSize = 16.sp, color = palette.text) },
                        onClick = { open = false; onPick(i) }
                    )
                }
            }
        }
    }
}

fun mpFileName(context: android.content.Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "Audio file"
