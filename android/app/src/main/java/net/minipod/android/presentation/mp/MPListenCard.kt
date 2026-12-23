package net.minipod.android.presentation.mp

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.domain.models.AudioPost

/** Who can hear a clip: the badge on the playing card. */
sealed class MPAudience(val title: String, val icon: ImageVector, val isPublic: Boolean) {
    data object Public : MPAudience("Public", Icons.Outlined.Public, true)
    data object Private : MPAudience("Private", MPPrivateIcon, false)
    class Group(name: String) : MPAudience(name, MPGroupIcon, false)
    /** Your own clip, kept for yourself. */
    data object OnlyMe : MPAudience("Only me", MPPrivateIcon, false)
    /** A clip for Friends; your own also say how many friends got it. */
    class Friends(count: Int) : MPAudience(if (count > 0) "Friends · $count" else "Friends", MPPrivateIcon, false)
}

val AudioPost.audience: MPAudience get() = if (isOnlyMe) MPAudience.OnlyMe else friendsOnly?.let { MPAudience.Friends(it) } ?: MPAudience.Public

/**
 * The card. The clip that's playing is a cassette: a header panel, the cassette window, keys
 * (speed, play, Reply) with the actions, then the replies row. Every other clip is a slim row:
 * who, title, a small dot waveform, length and play, with its actions underneath.
 */
@Composable
fun MPListenCard(
    post: AudioPost, isCurrent: Boolean, player: AudioPlayer, isFollowing: Boolean, showFollow: Boolean,
    isHeard: Boolean, actions: List<MPAction>,
    onPlay: () -> Unit, onSeek: (Float) -> Unit, onProfile: () -> Unit, onFollow: () -> Unit, onExpand: () -> Unit,
    modifier: Modifier = Modifier, footer: (@Composable () -> Unit)? = null,
    isSilent: Boolean = false,
    /** The Reply key on the cassette: record a voice reply. Null hides it. */
    onReply: (() -> Unit)? = null,
    /** "01/07": where the playing clip sits in the list. */
    position: String? = null,
    /** The playing clip's voice replies, for the faces in the replies row. */
    replies: MPRepliesLoader? = null,
    /** Which clip the player must hold for this card to show progress (private notes use their file). */
    playerKey: String = post.id,
    audience: MPAudience = MPAudience.Public,
    onAudience: (() -> Unit)? = null,
    /** Home: a clip that isn't playing is a cassette case seen from the spine, stacked like on a shelf. */
    onShelf: Boolean = false
) {
    if (isCurrent) {
        PlayingCard(post, player, isFollowing, showFollow, actions, onPlay, onSeek, onProfile, onFollow, modifier, footer, isSilent, onReply, position, replies, playerKey, audience, onAudience)
    } else {
        RestingCard(post, isHeard, isSilent, actions, onPlay, onProfile, modifier, footer, onShelf)
    }
}

@Composable
private fun PlayingCard(
    post: AudioPost, player: AudioPlayer, isFollowing: Boolean, showFollow: Boolean, actions: List<MPAction>,
    onPlay: () -> Unit, onSeek: (Float) -> Unit, onProfile: () -> Unit, onFollow: () -> Unit,
    modifier: Modifier, footer: (@Composable () -> Unit)?, isSilent: Boolean, onReply: (() -> Unit)?,
    position: String?, replies: MPRepliesLoader?, playerKey: String, audience: MPAudience, onAudience: (() -> Unit)?
) {
    val palette = LocalMPPalette.current
    Column(
        modifier.fillMaxWidth().mpCassetteFrame().padding(9.dp).animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        HeaderPanel(post, isFollowing, showFollow, onProfile, onFollow, audience, onAudience)
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                .background(Brush.verticalGradient(listOf(palette.shellBottom, palette.shellTop)))
                .border(1.dp, palette.rim, RoundedCornerShape(20.dp))
                .padding(6.dp)
        ) { PlayingScreen(post, player, onSeek, position, isSilent, playerKey) }
        Column(Modifier.fillMaxWidth().mpCassettePanel(16.dp).padding(start = 10.dp, end = 10.dp, top = 7.dp)) {
            PlayingKeys(player, playerKey, onPlay, onReply)
            Box(Modifier.padding(top = 9.dp).fillMaxWidth().height(1.dp).background(palette.rim))
            MPActionRow(actions, quiet = false, compactHeight = true)
        }
        RepliesRow(post, actions, replies, onReply)
        if (post.isFriendsOnly && onReply != null) Text(
            "Only ${post.username} hears your reply.", fontSize = 13.sp, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
        )
        footer?.let { Box(Modifier.padding(top = 2.dp)) { it() } }
    }
}

/** Who, when, Follow and who can listen on the right, then the title and one line of description. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeaderPanel(
    post: AudioPost, isFollowing: Boolean, showFollow: Boolean, onProfile: () -> Unit, onFollow: () -> Unit,
    audience: MPAudience, onAudience: (() -> Unit)?
) {
    val palette = LocalMPPalette.current
    var more by remember(post.id) { mutableStateOf(false) }
    val description = remember(post.description, post.tags) {
        if (post.tags.isEmpty()) post.description.trim()
        else post.description.replace(Regex("(^|\\s)#[\\p{L}\\p{N}_]+"), "").trim()
    }
    Column(Modifier.fillMaxWidth().mpCassettePanel().padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (post.replyToId != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = palette.secondaryText, modifier = Modifier.size(14.dp))
                    Text("Reply", fontSize = 12.5.sp, color = palette.secondaryText)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    MPAvatar(post.username, post.avatarUrl, Modifier.mpTap(label = "${post.username}'s profile", onClick = onProfile), size = 26.dp)
                    Text(
                        post.username, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).mpTap(onClick = onProfile)
                    )
                    Text("· " + post.relativeTimestamp, fontSize = 14.sp, color = palette.secondaryText, maxLines = 1)
                }
                Text(
                    post.title.ifBlank { "Voice note" }, fontSize = 18.5.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp,
                    color = palette.hiText, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (showFollow) {
                    val shape = RoundedCornerShape(9.dp)
                    Row(
                        Modifier.heightIn(min = 28.dp).clip(RoundedCornerShape(9.dp))
                            .background(if (isFollowing) Brush.verticalGradient(listOf(palette.keyTop, palette.keyBottom)) else Brush.verticalGradient(listOf(palette.text, palette.text)))
                            .border(1.dp, if (isFollowing) palette.rim else Color.Transparent, shape)
                            .mpTap(onClick = onFollow).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (isFollowing) Icon(Icons.Outlined.Check, null, tint = palette.signal, modifier = Modifier.size(13.dp))
                        Text(if (isFollowing) "Following" else "Follow", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (isFollowing) palette.text else palette.background)
                    }
                }
                Row(
                    Modifier.clip(CircleShape).background(palette.idleButton.copy(alpha = palette.idleButton.alpha * 0.25f))
                        .border(1.dp, if (audience.isPublic) palette.rim else palette.signal.copy(alpha = 0.5f), CircleShape)
                        .then(if (onAudience != null) Modifier.mpTap(label = "${audience.title}. Opens ${if (audience is MPAudience.Friends) "your friends" else "the group's people and settings"}", onClick = onAudience) else Modifier)
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(audience.icon, null, tint = if (audience.isPublic) palette.text else palette.signal, modifier = Modifier.size(13.dp))
                    Text(audience.title, fontSize = 12.sp, color = palette.text, maxLines = 1)
                }
            }
        }
        if (description.isNotEmpty()) {
            if (more) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(description, fontSize = 14.5.sp, lineHeight = 19.sp, color = palette.secondaryText)
                    if (post.tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        post.tags.take(8).forEach { tag ->
                            Box(
                                Modifier.heightIn(min = 30.dp).clip(CircleShape).background(palette.glassFill).border(1.dp, palette.rim, CircleShape).padding(horizontal = 11.dp),
                                contentAlignment = Alignment.Center
                            ) { Text("#$tag", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.text) }
                        }
                    }
                    Text("Less", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text, modifier = Modifier.mpTap { more = false })
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(description, fontSize = 14.sp, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Row(Modifier.mpTap(label = "More") { more = true }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("More", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.signal)
                        Icon(Icons.Outlined.KeyboardArrowDown, null, tint = palette.signal, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
    }
}

/** The cassette, following the player. Only this and the keys follow it, so the list stays still. */
@Composable
private fun PlayingScreen(post: AudioPost, player: AudioPlayer, onSeek: (Float) -> Unit, position: String?, isSilent: Boolean, playerKey: String) {
    val live by player.state.collectAsStateWithLifecycle()
    val loaded = live.currentPostId == playerKey
    val length = if (post.duration > 0 || !loaded) post.duration else (live.durationMs / 1000).toInt()
    MPCassetteScreen(
        seed = mpSeed(post.id),
        progress = if (loaded) live.progress else 0f,
        isPlaying = loaded && live.isPlaying,
        elapsed = if (loaded) (live.positionMs / 1000).toInt() else 0,
        length = length,
        rate = live.playbackRate,
        isLoading = loaded && live.isBuffering,
        isSilent = isSilent,
        counter = position,
        onSeek = onSeek
    )
}

/** The cassette's keys: speed, a wide play/pause in the signal colour, and Reply with your voice. */
@Composable
private fun PlayingKeys(player: AudioPlayer, playerKey: String, onPlay: () -> Unit, onReply: (() -> Unit)?) {
    val palette = LocalMPPalette.current
    val live by player.state.collectAsStateWithLifecycle()
    val playing = live.currentPostId == playerKey && live.isPlaying
    val haptics = net.minipod.android.presentation.components.rememberHaptics()
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MPKey("Playback speed ${mpRateLabel(live.playbackRate)}", Modifier.width(84.dp), onClick = { player.cyclePlaybackRate() }) {
            Text("%.1f×".format(live.playbackRate), fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
        }
        MPKey(if (playing) "Pause" else "Play", Modifier.weight(1f), glow = true, onClick = { haptics.light(); onPlay() }) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = palette.signal, modifier = Modifier.size(26.dp))
        }
        if (onReply != null) MPKey("Reply with your voice", Modifier.width(108.dp), onClick = { haptics.light(); onReply() }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Icon(Icons.Outlined.MicNone, null, tint = palette.text, modifier = Modifier.size(18.dp))
                Text("Reply", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            }
        }
    }
}

/** "6 voice replies ›" under the actions; opens the same thread as the replies button. */
@Composable
private fun RepliesRow(post: AudioPost, actions: List<MPAction>, replies: MPRepliesLoader?, onReply: (() -> Unit)?) {
    val palette = LocalMPPalette.current
    val replyAction = actions.firstOrNull { it.id == "replies" } ?: return
    val none = post.commentsCount == 0
    val shape = RoundedCornerShape(14.dp)
    val label = when {
        none -> "Reply with your voice"
        replyAction.isActive -> "Hide voice replies"
        else -> "Show ${post.commentsCount} voice replies"
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 1.dp).heightIn(min = 30.dp).clip(shape)
            .background(palette.idleButton.copy(alpha = palette.idleButton.alpha * 0.28f)).border(1.dp, palette.rim, shape)
            .mpTap(label = label) { if (none && onReply != null) onReply() else replyAction.onClick() }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!none && replies != null) MPReplierFaces(replies)
        else Box(Modifier.size(22.dp).clip(CircleShape).background(palette.idleButton), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.GraphicEq, null, tint = palette.text, modifier = Modifier.size(13.dp))
        }
        Row(Modifier.weight(1f).clearAndSetSemantics { }) {
            if (none) Text("Be the first to reply with your voice", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            else {
                Text(if (post.commentsCount == 1) "1 voice reply" else "${post.commentsCount} voice replies", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 1)
                if (replies != null) {
                    val names = mpUniqueRepliers(replies.replies).take(2).map { it.username }
                    if (names.isNotEmpty()) Text(
                        " · " + names.joinToString(", ") + if (post.commentsCount > names.size) " and others" else "",
                        fontSize = 11.5.sp, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Icon(if (replyAction.isActive) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.ChevronRight, null, tint = palette.secondaryText, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun RestingCard(
    post: AudioPost, isHeard: Boolean, isSilent: Boolean, actions: List<MPAction>,
    onPlay: () -> Unit, onProfile: () -> Unit, modifier: Modifier, footer: (@Composable () -> Unit)?,
    onShelf: Boolean = false
) {
    val palette = LocalMPPalette.current
    val title = post.title.ifBlank { "Voice note" }
    Column(
        modifier.fillMaxWidth()
            // Heard clips step back a little, but stay readable.
            .graphicsLayer { alpha = if (isHeard) 0.62f else 1f; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha }
            .then(if (onShelf) Modifier.mpCassetteCase() else Modifier.mpCard())
            .then(if (onShelf) Modifier.padding(start = 10.dp, end = 7.dp, top = 9.dp, bottom = 1.dp)
                  else Modifier.padding(start = 13.dp, end = 9.dp, top = 11.dp, bottom = 2.dp))
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MPAvatar(
                post.username, post.avatarUrl,
                Modifier.border(1.dp, Color.White.copy(alpha = 0.10f), CircleShape).mpTap(label = "${post.username}'s profile", onClick = onProfile),
                size = 36.dp
            )
            Column(Modifier.weight(1f).mpTap(label = title, onClick = onPlay), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    val meta = androidx.compose.ui.text.TextStyle(fontSize = 12.5.sp, color = palette.secondaryText)
                    if (post.isFriendsOnly) Icon(Icons.Filled.Lock, if (post.isOnlyMe) "Only me" else "Friends only", tint = palette.signal, modifier = Modifier.size(11.dp))
                    if (post.replyToId != null) Text("Reply ·", style = meta, maxLines = 1)
                    Text(post.username, style = meta, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Text("· " + post.relativeTimestamp, style = meta, maxLines = 1)
                    // Heard clips are skipped when the one playing ends, so they say so.
                    if (isSilent) Tag(Icons.Outlined.VolumeOff, "NO AUDIO")
                    else if (isHeard) Tag(Icons.Outlined.Check, "HEARD")
                }
            }
            MPMiniDots(mpSeed(post.id), columns = if (onShelf) 9 else 14)
            if (post.duration > 0) Text(mpClock(post.duration), style = MPFont.readout, color = palette.icon, maxLines = 1)
            MPPlayButton(isPlaying = false, isCurrent = false, size = 32.dp, onClick = onPlay)
        }
        // On a cassette case the row spans the label, as on the playing cassette.
        if (onShelf) Box(Modifier.padding(horizontal = 2.dp)) { MPActionRow(actions, quiet = false, compactHeight = true) }
        else Box(Modifier.padding(start = 40.dp, top = 2.dp)) { MPActionRow(actions, quiet = true, compactHeight = true) }
        footer?.let { Box(Modifier.padding(top = 2.dp)) { it() } }
    }
}

@Composable
private fun Tag(icon: ImageVector, text: String) {
    val palette = LocalMPPalette.current
    Row(Modifier.padding(start = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(icon, null, tint = palette.secondaryText, modifier = Modifier.size(11.dp))
        Text(text, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp, color = palette.secondaryText, maxLines = 1)
    }
}

/**
 * Home's up-next clips: a cassette case seen from the spine, stacked like on a shelf. Clear plastic
 * around the card, which sits inside as the printed label in its own colours, with everything it
 * always has. Hinge caps with a pin at each end, a shine along the top. Only a few dp taller.
 */
@Composable
private fun Modifier.mpCassetteCase(): Modifier {
    val palette = LocalMPPalette.current
    val cardTop = palette.cardTop; val cardBottom = palette.cardBottom; val ground = palette.background
    return this
        // The plastic box, with its hinge caps drawn over it at each end.
        .drawWithContent {
            val r = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx())
            drawRoundRect(Color.Black.copy(alpha = 0.8f), topLeft = androidx.compose.ui.geometry.Offset(0f, 3.dp.toPx()), size = size, cornerRadius = r)
            drawRoundRect(Color(0xFF09090A), cornerRadius = r)
            drawRoundRect(Brush.verticalGradient(0f to Color.White.copy(alpha = 0.34f), 0.02f to Color.White.copy(alpha = 0.10f),
                0.05f to Color.White.copy(alpha = 0.03f), 0.5f to Color.Transparent, 0.95f to Color.White.copy(alpha = 0.04f), 1f to Color.White.copy(alpha = 0.20f)), cornerRadius = r)
            drawRoundRect(Color.White.copy(alpha = 0.20f), cornerRadius = r, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            drawContent()
            val w = 6.dp.toPx(); val inset = 1.dp.toPx(); val top = 2.dp.toPx(); val h = size.height - 2 * top
            for (x in listOf(inset, size.width - inset - w)) {
                val cr = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx())
                drawRoundRect(Brush.horizontalGradient(listOf(Color(0xFF161618), Color(0xFF2C2C30), Color(0xFF1C1C1F), Color(0xFF0F0F10)), startX = x, endX = x + w),
                    topLeft = androidx.compose.ui.geometry.Offset(x, top), size = androidx.compose.ui.geometry.Size(w, h), cornerRadius = cr)
                var y = top
                while (y < top + h) { drawRect(Color.White.copy(alpha = 0.07f), androidx.compose.ui.geometry.Offset(x, y), androidx.compose.ui.geometry.Size(w, 1.dp.toPx())); y += 3.dp.toPx() }
                drawRoundRect(Color.White.copy(alpha = 0.45f), topLeft = androidx.compose.ui.geometry.Offset(x + w / 2 - 0.8.dp.toPx(), size.height / 2 - 5.dp.toPx()),
                    size = androidx.compose.ui.geometry.Size(1.6.dp.toPx(), 10.dp.toPx()), cornerRadius = androidx.compose.ui.geometry.CornerRadius(0.8.dp.toPx()))
                drawRoundRect(Color.White.copy(alpha = 0.08f), topLeft = androidx.compose.ui.geometry.Offset(x, top), size = androidx.compose.ui.geometry.Size(w, h),
                    cornerRadius = cr, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            }
        }
        .padding(horizontal = 8.dp, vertical = 3.dp)
        // The card inside as the label, in its own colours, and the shine of the plastic over it.
        .drawWithContent {
            val r = androidx.compose.ui.geometry.CornerRadius(1.5.dp.toPx())
            drawRoundRect(ground, cornerRadius = r)
            drawRoundRect(Brush.verticalGradient(listOf(cardTop, cardBottom)), cornerRadius = r)
            drawRoundRect(Color.Black.copy(alpha = 0.5f), cornerRadius = r, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            drawContent()
            drawRoundRect(Brush.verticalGradient(0f to Color.White.copy(alpha = 0.11f), 0.22f to Color.Transparent,
                0.82f to Color.Transparent, 1f to Color.White.copy(alpha = 0.05f)), cornerRadius = r)
        }
}
