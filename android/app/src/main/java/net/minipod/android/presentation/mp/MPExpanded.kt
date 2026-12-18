package net.minipod.android.presentation.mp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.domain.models.AudioPost

// The clip fills the screen: a big waveform to scrub, the title, description and hashtags with the
// actions in a rail on the right, and at the bottom who posted it, play, and reply.
// Mirrors iOS MPExpandedView.swift.

private val hashtagWords = Regex("(^|\\s)#[\\p{L}\\p{N}_]+")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MPExpandedView(
    post: AudioPost, isCurrent: Boolean, player: AudioPlayer, actions: List<MPAction>,
    onCollapse: () -> Unit, onPlay: () -> Unit, onSeek: (Float) -> Unit,
    onProfile: () -> Unit, onReply: () -> Unit, onTag: (String) -> Unit, modifier: Modifier = Modifier,
    /** Your own clip for friends has nobody to answer. */
    showReply: Boolean = true
) {
    val palette = LocalMPPalette.current
    val live by player.state.collectAsStateWithLifecycle()
    val playing = isCurrent && live.currentPostId == post.id && live.isPlaying
    val loaded = isCurrent && live.currentPostId == post.id
    // The hashtags already show as chips below.
    val description = if (post.tags.isEmpty()) post.description else hashtagWords.replace(post.description, "").trim()
    val length = if (post.duration > 0) post.duration else if (loaded) (live.durationMs / 1000).toInt() else 0
    val time = when {
        length <= 0 -> post.relativeTimestamp
        loaded && live.durationMs > 0 -> mpClock((live.positionMs / 1000).toInt()) + " / " + mpClock(length)
        else -> mpClock(length) + " · " + post.relativeTimestamp
    }

    Column(modifier.fillMaxSize().background(palette.background).statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 22.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            MPCircleButton(Icons.Outlined.KeyboardArrowDown, "Collapse", size = 46.dp, onClick = onCollapse)
            post.audience.let { MPAudienceLabel(it.title, it.icon) }
        }
        MPWaveform(
            mpSeed(post.id), Modifier.padding(vertical = 8.dp).height(190.dp), progress = { if (loaded) live.progress else 0f },
            barWidth = 2.4.dp, spacing = 3.dp, dragToSeek = true, onSeek = onSeek
        )
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f).align(Alignment.Top).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(post.title.ifBlank { "Voice note" }, fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, color = palette.text, modifier = Modifier.semantics { heading() })
                if (description.isNotEmpty()) Text(description, fontSize = 16.sp, lineHeight = 22.sp, color = palette.secondaryText)
                if (post.tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    post.tags.take(8).forEach { tag -> MPChip("#$tag", false) { onTag(tag) } }
                }
            }
            Column(Modifier.align(Alignment.Top), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                actions.forEach { action ->
                    val tint = if (action.isActive) palette.accent else palette.icon
                    Column(
                        Modifier.size(56.dp).semantics { selected = action.isActive }.mpTap(label = action.label, onClick = action.onClick),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
                    ) {
                        Icon(if (action.isActive) action.activeIcon ?: action.icon else action.icon, null, tint = tint, modifier = Modifier.size(24.dp))
                        if (action.count > 0) Text(mpShortCount(action.count), style = MPFont.count, color = tint)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MPAvatar(post.username, post.avatarUrl, Modifier.mpTap(onClick = onProfile).semantics { contentDescription = "${post.username}'s profile" })
            Column(Modifier.weight(1f)) {
                Text(post.username, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(time, style = MPFont.metaDigits, color = palette.secondaryText)
            }
            Box(
                Modifier.size(62.dp).clip(CircleShape).background(palette.accent).mpTap(label = if (playing) "Pause" else "Play", onClick = onPlay),
                contentAlignment = Alignment.Center
            ) { Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.onAccent, modifier = Modifier.size(34.dp)) }
            if (showReply) MPCircleButton(Icons.Outlined.MicNone, "Reply with your voice", size = 62.dp, onClick = onReply)
        }
    }
}
