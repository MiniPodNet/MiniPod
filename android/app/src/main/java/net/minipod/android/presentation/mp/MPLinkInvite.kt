package net.minipod.android.presentation.mp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.minipod.android.core.InviteLink
import java.io.File

/**
 * Someone's invite link opened: who sent it, their voice note to play, and Reply (or, for a group,
 * Ask to join). Signed out, the button makes a profile first. Mirrors iOS MPLinkInviteView.
 */
@Composable
fun MPLinkInvitePage(
    link: InviteLink, store: PrivateChatStore, signedIn: Boolean,
    onClose: () -> Unit, onGetStarted: () -> Unit, onReply: () -> Unit, onJoin: suspend () -> Unit
) {
    val palette = LocalMPPalette.current
    val name = store.name(link.from).takeUnless { it.startsWith("New person") } ?: "Someone"
    val mine = signedIn && link.from == store.myPubkey
    val group = link.group
    val note = link.note
    val review = remember { MPReviewPlayer() }
    DisposableEffect(Unit) { onDispose { review.stop() } }
    LaunchedEffect(review.playing) { while (review.playing) { review.tick(); kotlinx.coroutines.delay(100) } }
    LaunchedEffect(link.from) { store.loadProfiles(listOf(link.from)) }
    var audio by remember { mutableStateOf<File?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var joining by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    MPSheetPage("", leading = "Close", onLeading = { review.stop(); onClose() }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(0.4f))
            MPAvatar(name, store.avatar(link.from), size = 76.dp)
            Spacer(Modifier.height(16.dp))
            Text(
                when {
                    group != null -> "$name invited you to “${group.name}”"
                    note != null -> "$name sent you a voice note"
                    else -> "$name invited you to MiniPod"
                },
                fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    mine -> "This is your own link. Send it to someone who isn't on MiniPod yet."
                    group != null -> "A private voice group. Only the people in it can hear it."
                    else -> "Only you two can hear it."
                },
                fontSize = 15.sp, color = palette.secondaryText, textAlign = TextAlign.Center
            )
            if (note != null) {
                Spacer(Modifier.height(22.dp))
                Row(
                    Modifier.fillMaxWidth().mpPanel().mpTap(label = if (review.playing) "Pause" else "Play the voice note") {
                        val ready = audio
                        if (ready != null) { review.toggle(ready); return@mpTap }
                        if (loading) return@mpTap
                        loading = true; failed = false
                        scope.launch {
                            runCatching { store.linkAudio(link) }
                                .onSuccess { audio = it; review.toggle(it) }
                                .onFailure { failed = true }
                            loading = false
                        }
                    }.padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (loading) CircularProgressIndicator(Modifier.size(20.dp), color = palette.signal, strokeWidth = 2.dp)
                    else Icon(if (review.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.signal, modifier = Modifier.size(22.dp))
                    LinearProgressIndicator(progress = { review.progress }, modifier = Modifier.weight(1f), color = palette.signal, trackColor = palette.rim)
                    Text(mpClock(note.duration), fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = palette.secondaryText)
                }
                if (failed) Text("The voice note couldn't be loaded. It may have expired, or the connection dropped. Tap to try again.",
                    fontSize = 13.sp, color = palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
            }
            Spacer(Modifier.weight(1f))
            if (!mine) {
                when {
                    !signedIn -> MPPrimaryButton(if (group != null) "Join" else "Reply with your voice", Modifier.fillMaxWidth(), signal = true) {
                        review.stop(); onGetStarted()
                    }
                    group != null -> MPPrimaryButton("Ask to join", Modifier.fillMaxWidth(), busy = joining, signal = true) {
                        if (joining) return@MPPrimaryButton
                        joining = true
                        scope.launch { onJoin(); joining = false }
                    }
                    else -> MPPrimaryButton("Reply with your voice", Modifier.fillMaxWidth(), signal = true) { review.stop(); onReply() }
                }
                Text(
                    if (signedIn) (if (group != null) "$name chooses who joins. You'll hear the group once you're added." else "Your reply goes only to $name.")
                    else "Free. No email, no phone number. You'll make a profile first.",
                    fontSize = 13.sp, color = palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 10.dp)
                )
            }
        }
    }
}
