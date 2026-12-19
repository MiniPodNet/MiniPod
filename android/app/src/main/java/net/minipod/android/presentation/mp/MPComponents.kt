package net.minipod.android.presentation.mp

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import net.minipod.android.presentation.components.rememberHaptics
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// MiniPod design kit: components. Mirrors iOS MPComponents.swift, MPGlass.swift and the
// shared parts of MPChrome.swift. They only draw; callers pass data and actions.

// region Taps

/** A tap with no ripple, as in the iOS design (the press shows as a slight fade). */
fun Modifier.mpTap(enabled: Boolean = true, label: String? = null, role: Role? = Role.Button, onClick: () -> Unit): Modifier =
    composed {
        val source = remember { MutableInteractionSource() }
        this
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = role, onClick = onClick)
    }

// endregion

// region Glass

/**
 * The glass look for floating controls: a soft fill, a light catch along the top and a thin rim.
 * [floating] glass sits over moving content (menus, the bottom bar), so it's less see-through.
 */
fun Modifier.mpGlass(shape: Shape, selected: Boolean = false, floating: Boolean = false): Modifier = composed {
    val palette = LocalMPPalette.current
    val fill = if (floating) palette.glassFill.copy(alpha = 0.985f) else palette.glassFill
    this
        .then(
            if (floating) Modifier.shadow(10.dp, shape, ambientColor = Color.Black.copy(alpha = 0.35f), spotColor = Color.Black.copy(alpha = 0.35f))
            else Modifier
        )
        .clip(shape)
        .background(fill)
        .then(if (selected) Modifier.background(palette.glassSelected) else Modifier)
        .background(
            Brush.verticalGradient(0f to palette.highlight.copy(alpha = palette.highlight.alpha * 0.35f), 0.5f to Color.Transparent)
        )
        .border(1.dp, palette.rim, shape)
}

// endregion

// region Speech-bubble card

/** A rounded card with a small tail at the bottom left, because every clip is a voice message. */
class MPBubbleShape(private val corner: Dp = 28.dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        with(density) {
            val w = size.width
            val h = size.height
            val r = min(corner.toPx(), min(h / 2, w / 2))
            val u = 1.dp.toPx()
            Outline.Generic(Path().apply {
                moveTo(r, 0f)
                lineTo(w - r, 0f)
                arcTo(Rect(w - 2 * r, 0f, w, 2 * r), -90f, 90f, false)
                lineTo(w, h - r)
                arcTo(Rect(w - 2 * r, h - 2 * r, w, h), 0f, 90f, false)
                // The bottom edge runs past the left side into the tail tip, then curves back up.
                lineTo(18 * u, h)
                lineTo(-8 * u, h)
                quadraticTo(-1 * u, h - 3 * u, 0f, h - 20 * u)
                lineTo(0f, r)
                arcTo(Rect(0f, 0f, 2 * r, 2 * r), 180f, 90f, false)
                close()
            })
        }
}

private val bubble = MPBubbleShape()

private val cardShape = RoundedCornerShape(22.dp)
private val playingCardShape = RoundedCornerShape(28.dp)

/**
 * Card background. A plain rounded card; the playing card is a larger-radius solid
 * graphite slab. The edge catches light at the top and fades to almost nothing, so cards look
 * machined rather than boxed.
 */
fun Modifier.mpCard(isPlaying: Boolean = false): Modifier = composed {
    val palette = LocalMPPalette.current
    val shape = if (isPlaying) playingCardShape else cardShape
    this
        .then(
            if (palette.cardShadow != Color.Transparent)
                Modifier.shadow(5.dp, shape, clip = false, ambientColor = palette.cardShadow, spotColor = palette.cardShadow)
            else Modifier
        )
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val fill = Brush.verticalGradient(
                if (isPlaying) listOf(palette.playingSlabTop, palette.playingSlabBottom)
                else listOf(palette.cardTop, palette.cardBottom)
            )
            val edge = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.11f), Color.White.copy(alpha = 0.03f), Color.White.copy(alpha = 0.015f)))
            val stroke = Stroke(1.dp.toPx())
            onDrawBehind {
                drawOutline(outline, palette.background)
                drawOutline(outline, fill)
                drawOutline(outline, edge, style = stroke)
            }
        }
}

/** A plain rounded panel (settings groups, banners). */
fun Modifier.mpPanel(radius: Dp = 18.dp): Modifier = composed {
    val palette = LocalMPPalette.current
    val shape = RoundedCornerShape(radius)
    clip(shape).background(palette.glassFill).border(1.dp, palette.rim, shape)
}

// endregion

// region Waveform

/**
 * The thin, quiet waveform: hairline bars, mostly low with a few peaks. The played part is in the
 * accent colour. Tap to seek; in the expanded player also drag sideways.
 */
@Composable
fun MPWaveform(
    seed: Int,
    modifier: Modifier = Modifier,
    progress: () -> Float = { 0f },
    barWidth: Dp = 1.5.dp,
    spacing: Dp = 2.2.dp,
    dragToSeek: Boolean = false,
    onSeek: ((Float) -> Unit)? = null
) {
    val palette = LocalMPPalette.current
    val seek by rememberUpdatedState(onSeek)
    var gestures = modifier
    if (onSeek != null) {
        gestures = gestures.pointerInput(Unit) {
            detectTapGestures { seek?.invoke((it.x / size.width).coerceIn(0f, 0.99f)) }
        }
        if (dragToSeek) {
            // Only sideways drags seek; an up or down swipe is left to the page.
            gestures = gestures.pointerInput(Unit) {
                val x = mutableFloatStateOf(0f)
                detectHorizontalDragGestures(
                    onDragStart = { x.floatValue = it.x },
                    onDragEnd = { seek?.invoke((x.floatValue / size.width).coerceIn(0f, 0.99f)) }
                ) { change, _ -> change.consume(); x.floatValue = change.position.x }
            }
        }
    }
    Canvas(gestures.fillMaxWidth().clearAndSetSemantics { }) {
        val bar = barWidth.toPx()
        val gap = spacing.toPx()
        val count = max(1, ((size.width + gap) / (bar + gap)).toInt())
        val played = progress()
        for (i in 0 until count) {
            val height = size.height * mpWaveLevel(i, seed)
            drawRoundRect(
                color = if (i.toFloat() / count < played) palette.signal else palette.wave,
                topLeft = Offset(i * (bar + gap), (size.height - height) / 2),
                size = Size(bar, height),
                cornerRadius = CornerRadius(bar / 2)
            )
        }
    }
}

/** Bar height as a fraction: mostly 18–52%, with an occasional peak. */
fun mpWaveLevel(index: Int, seed: Int): Float {
    val wave = abs(sin((index + 3) * ((seed % 97) * 0.13 + 2.4) * 0.61))
    val isPeak = (index * 7L + seed * 3L) % 11L == 0L
    return (if (isPeak) 0.62 + wave * 0.30 else 0.18 + wave * 0.34).toFloat()
}

/** Same clip, same waveform, on every screen (and on iPhone). */
fun mpSeed(id: String): Int = id.take(12).fold(0L) { acc, c -> (acc * 31 + c.code) and 0x7fff_ffff }.toInt()

fun mpClock(seconds: Int): String = "%d:%02d".format(seconds / 60, seconds % 60)

fun mpRateLabel(rate: Float): String =
    (if (rate == rate.toInt().toFloat()) rate.toInt().toString() else rate.toString().trimEnd('0')) + "x"

fun mpShortCount(n: Int): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
    n >= 10_000 -> "${n / 1000}k"
    n >= 1_000 -> "%.1fk".format(n / 1000.0)
    else -> "$n"
}

// endregion

// region Avatar

private val avatarTints = listOf(0xFF3C3489, 0xFF0F6E56, 0xFF993C1D, 0xFF993556, 0xFF185FA5, 0xFF854F0B, 0xFF3B6D11, 0xFF5F5E5A)

/** A muted colour picked from the name, so people without a photo don't all look the same. */
fun mpTint(name: String): Color {
    val hash = name.codePoints().toArray().fold(0L) { acc, c -> (acc * 31 + c) and 0x7fff_ffff }
    return Color(avatarTints[(hash % avatarTints.size).toInt()])
}

/** A round profile picture, or the first letter while there is no picture. */
@Composable
fun MPAvatar(name: String, imageUrl: String?, modifier: Modifier = Modifier, size: Dp = 34.dp) {
    val palette = LocalMPPalette.current
    val hasImage = !imageUrl.isNullOrBlank()
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(if (hasImage) palette.avatarFill else mpTint(name))
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        Text(
            name.take(1).uppercase(),
            fontSize = (size.value * 0.44f).sp,
            fontWeight = FontWeight.SemiBold,
            color = if (hasImage) palette.avatarText else Color.White.copy(alpha = 0.85f)
        )
        if (hasImage) {
            AsyncImage(model = imageUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

// endregion

// region Audience

/** Who can hear a clip: an icon plus a word, never colour alone. */
@Composable
fun MPAudienceLabel(title: String = "Public", icon: ImageVector = Icons.Outlined.Public) {
    val palette = LocalMPPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null, tint = palette.secondaryText, modifier = Modifier.size(14.dp))
        Text(title, style = MPFont.meta, color = palette.secondaryText)
    }
}

val MPPrivateIcon = Icons.Outlined.Lock
val MPGroupIcon = Icons.Outlined.Group

// endregion

// region Buttons

@Composable
fun MPPlayButton(isPlaying: Boolean, isCurrent: Boolean, modifier: Modifier = Modifier, size: Dp = 38.dp, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    val haptics = rememberHaptics()
    Box(
        modifier
            .size(maxOf(size, 40.dp))
            .mpTap(label = if (isPlaying) "Pause" else "Play") { haptics.light(); onClick() },
        contentAlignment = Alignment.Center
    ) {
        // A small raised key, like the cassette's.
        Box(
            Modifier.size(size).mpKeyCircle(),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, null,
                tint = if (isCurrent) palette.signal else palette.hiText,
                modifier = Modifier.size(size * 0.52f)
            )
        }
    }
}

/** A raised round key, filled with a soft top-to-bottom gradient and a light edge. */
fun Modifier.mpKeyCircle(shadow: Dp = 3.dp): Modifier = composed {
    val palette = LocalMPPalette.current
    this
        .shadow(shadow, CircleShape, ambientColor = Color.Black.copy(alpha = 0.45f), spotColor = Color.Black.copy(alpha = 0.45f))
        .clip(CircleShape)
        .background(Brush.verticalGradient(listOf(palette.keyTop, palette.keyBottom)))
        .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.04f))), CircleShape)
}

/** A round raised button, used for search and settings. */
@Composable
fun MPCircleButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, size: Dp = 48.dp, unread: Boolean = false, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Box(modifier.size(size)) {
        Box(
            Modifier.fillMaxSize().mpKeyCircle(shadow = 6.dp)
                .semantics { if (unread) stateDescription = "Unread notifications" }
                .mpTap(label = label, onClick = onClick),
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, tint = palette.text, modifier = Modifier.size(size * 0.48f)) }
        if (unread) MPUnreadDot(Modifier.align(Alignment.TopEnd).offset(x = (-1).dp, y = 2.dp))
    }
}

/** The main button of a screen: a full-width accent capsule. */
@Composable
fun MPPrimaryButton(
    text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false,
    icon: ImageVector? = null, height: Dp = 54.dp,
    /** The signal orange (Post), instead of the accent. */
    signal: Boolean = false, onClick: () -> Unit
) {
    val palette = LocalMPPalette.current
    val fill = if (signal) palette.signal else palette.accent
    val on = if (signal) palette.onSignal else palette.onAccent
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = height)
            .alpha(if (enabled || busy) 1f else 0.45f)
            .clip(CircleShape)
            .background(fill)
            .mpTap(enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = on, strokeWidth = 2.dp)
        else if (icon != null) Icon(icon, null, tint = on, modifier = Modifier.size(20.dp))
        Text(text, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = on)
    }
}

/** A quieter glass capsule with an optional icon. */
@Composable
fun MPGlassButton(
    text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, height: Dp = 42.dp,
    fontSize: Int = 15, weight: FontWeight = FontWeight.Medium, destructive: Boolean = false, enabled: Boolean = true, onClick: () -> Unit
) {
    val palette = LocalMPPalette.current
    val tint = if (destructive) palette.destructive else palette.text
    Row(
        modifier
            .heightIn(min = height)
            .alpha(if (enabled) 1f else 0.45f)
            .mpGlass(CircleShape)
            .mpTap(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
        Text(text, fontSize = fontSize.sp, fontWeight = weight, color = tint, maxLines = 1)
    }
}

/** A chip that can be on or off (topics, languages, hashtags). */
@Composable
fun MPChip(text: String, on: Boolean, modifier: Modifier = Modifier, height: Dp = 36.dp, fontSize: Float = 14f, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(
        modifier
            .heightIn(min = height)
            .clip(CircleShape)
            .background(if (on) palette.accent else palette.glassFill)
            .then(if (on) Modifier else Modifier.border(1.dp, palette.rim, CircleShape))
            .semantics { selected = on }
            .mpTap(onClick = onClick)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(text, fontSize = fontSize.sp, fontWeight = FontWeight.Medium, color = if (on) palette.onAccent else palette.text, maxLines = 1)
        trailing?.invoke()
    }
}

// endregion

// region Action row

class MPAction(
    val id: String,
    val icon: ImageVector,
    val activeIcon: ImageVector? = null,
    val count: Int = 0,
    val isActive: Boolean = false,
    val label: String,
    val onClick: () -> Unit
)

/** Like, replies, repost, zap, save, share: icons with quiet counts, spread across the card. */
@Composable
fun MPActionRow(actions: List<MPAction>, quiet: Boolean, compactHeight: Boolean = false) {
    val palette = LocalMPPalette.current
    val haptics = rememberHaptics()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        actions.forEach { item ->
            Row(
                Modifier
                    .defaultMinSize(minWidth = 40.dp, minHeight = if (quiet) (if (compactHeight) 24.dp else 32.dp) else (if (compactHeight) 28.dp else 42.dp))
                    .semantics { selected = item.isActive }
                    .mpTap(label = item.label) { haptics.light(); item.onClick() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
            ) {
                Icon(
                    if (item.isActive) item.activeIcon ?: item.icon else item.icon, null,
                    tint = if (item.isActive) mpOnColor(item.id, palette) else if (quiet) palette.secondaryText else palette.icon,
                    modifier = Modifier.size(if (quiet) 18.dp else if (compactHeight) 19.dp else 20.dp)
                )
                // Zero counts are noise; only real numbers are shown.
                if (item.count > 0) Text(
                    mpShortCount(item.count), style = MPFont.count,
                    color = if (item.isActive) mpOnColor(item.id, palette).copy(alpha = 0.85f) else palette.secondaryText,
                    modifier = Modifier.clearAndSetSemantics { }
                )
            }
        }
    }
}

/**
 * Each action has its own colour once you've done it: like red, repost green, zap amber, save
 * orange (in every theme), the rest in the theme's signal colour. Other people's counts stay grey.
 */
fun mpOnColor(id: String, palette: MPPalette): Color = when (id) {
    "like" -> Color(0xFFFF4D6D)
    "repost" -> Color(0xFF2FD16F)
    "zap" -> Color(0xFFFFB020)
    "save" -> Color(0xFFFF6A1A)
    else -> palette.signal
}

// endregion

// region Dropdown menu

sealed interface MPAccessory {
    data object None : MPAccessory
    data object Check : MPAccessory
    data object Soon : MPAccessory
    data class Toggle(val on: Boolean) : MPAccessory
    /** A tick circle that's its own button, to add the row to others. */
    data class Mix(val on: Boolean, val onMix: () -> Unit) : MPAccessory
}

class MPMenuItem(
    val title: String,
    val icon: ImageVector? = null,
    val accessory: MPAccessory = MPAccessory.None,
    val destructive: Boolean = false,
    val onClick: () -> Unit
)

/** The glass menu that drops from a pill. A null item draws a divider. */
@Composable
fun MPDropdownMenu(items: List<MPMenuItem?>, modifier: Modifier = Modifier, width: Dp = 262.dp, note: String? = null) {
    val palette = LocalMPPalette.current
    Column(modifier.width(width).mpGlass(RoundedCornerShape(22.dp), floating = true).padding(6.dp)) {
        // A short line at the top that says how the menu works.
        if (note != null) Text(note, fontSize = 12.5.sp, color = palette.secondaryText, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 4.dp))
        items.forEach { item ->
            if (item == null) {
                MPDivider(Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            } else {
                val tint = if (item.destructive) palette.destructive else palette.text
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).heightIn(min = 46.dp)
                            .mpTap(onClick = item.onClick)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item.icon?.let { Icon(it, null, tint = tint, modifier = Modifier.size(20.dp)) }
                        Text(item.title, fontSize = 16.sp, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        when (val a = item.accessory) {
                            MPAccessory.Check -> Icon(Icons.Outlined.Check, "Selected", tint = palette.signal, modifier = Modifier.size(18.dp))
                            MPAccessory.Soon -> Text("Soon", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.secondaryText)
                            is MPAccessory.Toggle -> MPToggleKnob(a.on)
                            else -> Unit
                        }
                    }
                    (item.accessory as? MPAccessory.Mix)?.let { mix ->
                        Box(
                            Modifier.size(48.dp, 46.dp).mpTap(
                                label = if (mix.on) "Remove ${item.title} from the mix" else "Add ${item.title} to the mix",
                                onClick = mix.onMix
                            ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (mix.on) Icons.Filled.CheckCircle else Icons.Outlined.AddCircleOutline, null,
                                tint = if (mix.on) palette.signal else palette.secondaryText, modifier = Modifier.size(23.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MPDivider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(LocalMPPalette.current.rim))
}

/** A small switch drawn to match the glass menus. */
@Composable
fun MPToggleKnob(on: Boolean) {
    val palette = LocalMPPalette.current
    Box(
        Modifier.size(46.dp, 28.dp).clip(CircleShape).background(if (on) palette.signal else palette.idleButton)
            .semantics { role = Role.Switch; stateDescription = if (on) "On" else "Off" }
            .padding(3.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart
    ) { Box(Modifier.size(22.dp).clip(CircleShape).background(if (on) Color.White else palette.text)) }
}

// endregion

// region Bottom bar and top bar

/** A bottom-bar tab. A null [icon] draws the Talk face ([MPTalkIcon]). */
class MPTab(val id: String, val title: String, val icon: ImageVector?, val unread: Boolean = false)

/** The Talk tab: a circle with two eyes, like the Talk page's face. */
@Composable
fun MPTalkIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.clearAndSetSemantics { }) {
        val s = min(size.width, size.height)
        val c = Offset(size.width / 2, size.height / 2)
        val line = s * 0.075f
        drawCircle(color, radius = s / 2 - line / 2, center = c, style = Stroke(line))
        val eye = s * 0.13f / 2
        drawCircle(color, eye, Offset(c.x - s * 0.15f, c.y - s * 0.04f))
        drawCircle(color, eye, Offset(c.x + s * 0.15f, c.y - s * 0.04f))
    }
}

@Composable
fun MPUnreadDot(modifier: Modifier = Modifier) {
    val palette = LocalMPPalette.current
    Box(modifier.size(9.dp).clip(CircleShape).background(Color.Red).border(1.dp, palette.background, CircleShape))
}

/**
 * The bottom bar: flat tabs on a solid bar with a short fade above it, so cards never show
 * through. The current tab is in the signal colour with a short glow line above it.
 */
@Composable
fun MPBottomBar(tabs: List<MPTab>, selection: String, modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    val palette = LocalMPPalette.current
    val haptics = rememberHaptics()
    Box(modifier.fillMaxWidth()) {
        // The fade sits behind the bar and reaches up over the last card.
        Box(
            Modifier.matchParentSize().offset(y = (-26).dp).padding(bottom = 0.dp)
                .background(Brush.verticalGradient(0f to palette.background.copy(alpha = 0f), 0.22f to palette.background, 1f to palette.background))
        )
        Box(Modifier.matchParentSize().offset(y = 30.dp).background(palette.background))
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(top = 6.dp, bottom = 2.dp)) {
            tabs.forEach { tab ->
                val on = tab.id == selection
                val tint = if (on) palette.signal else palette.secondaryText
                Column(
                    Modifier.weight(1f)
                        .semantics { selected = on; if (tab.unread) stateDescription = "Unread notifications" }
                        .mpTap(role = Role.Tab) { if (!on) { haptics.light(); onSelect(tab.id) } },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        Modifier.padding(bottom = 5.dp).size(30.dp, 3.dp)
                            .then(if (on) Modifier.shadow(5.dp, CircleShape, ambientColor = palette.signal, spotColor = palette.signal) else Modifier)
                            .clip(CircleShape).background(if (on) palette.signal else Color.Transparent)
                    )
                    Box(Modifier.height(26.dp), contentAlignment = Alignment.Center) {
                        if (tab.icon != null) Icon(tab.icon, null, tint = tint, modifier = Modifier.size(25.dp))
                        else MPTalkIcon(tint, Modifier.size(23.dp))
                        if (tab.unread) MPUnreadDot(Modifier.align(Alignment.TopEnd).offset(4.dp, (-2).dp))
                    }
                    Text(tab.title, fontSize = 14.5.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = tint)
                }
            }
        }
    }
}

/** The MiniPod "m": the app's logo, on sign-in and About. White on a black tile, as the app icon, in every theme. */
@Composable
fun MPLogoMark(modifier: Modifier = Modifier, size: Dp = 36.dp) {
    Canvas(
        modifier.size(size).clip(RoundedCornerShape(size * 0.26f)).background(Color.Black)
            .clearAndSetSemantics { contentDescription = "MiniPod"; heading() }
    ) {
        drawIntoCanvas { MPCutLogo.draw(it.nativeCanvas, 0f, 0f, this.size.width, android.graphics.Color.WHITE) }
    }
}

/** The "m" with the slash cut through its stem (logo artwork, 92 by 62 inside a 100 by 100 box). */
object MPCutLogo {
    private const val DATA = "M4 20 H21 L4 43Z M4 51 L21 28 Q28 18 40 18 Q53 18 58 29 Q66 18 78 18 Q96 18 96 40 V80 " +
        "H78 V44 Q78 34 70 34 Q60 34 60 47 V80 H42 V44 Q42 34 33 34 Q22 34 22 47 V80 H4Z"
    private val shape: android.graphics.Path by lazy {
        androidx.core.graphics.PathParser.createPathFromPathData(DATA).apply { fillType = android.graphics.Path.FillType.EVEN_ODD }
    }

    /** Draws the "m" centred in the square at left/top, 0.6875 of its width, as on the app icon. */
    fun draw(canvas: android.graphics.Canvas, left: Float, top: Float, size: Float, color: Int) {
        val k = size * 0.6875f / 92f
        canvas.save()
        canvas.translate(left + size / 2, top + size / 2)
        canvas.scale(k, k)
        canvas.translate(-50f, -49f)
        canvas.drawPath(shape, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        canvas.restore()
    }
}

val MPTopBarButton = 44.dp

/** The name of the page, in the middle of its top bar. */
@Composable
fun MPTopBarTitle(text: String) {
    Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = LocalMPPalette.current.hiText, maxLines = 1,
        modifier = Modifier.semantics { heading() })
}

/** The top bar: the page's name in the middle, with its own small buttons on either side. */
@Composable
fun MPTopBar(modifier: Modifier = Modifier, title: String = "", leading: @Composable () -> Unit = {}, trailing: @Composable () -> Unit = {}) {
    Box(modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        if (title.isNotEmpty()) MPTopBarTitle(title)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            leading()
            Spacer(Modifier.weight(1f))
            trailing()
        }
    }
}

// endregion

// region Loading

/** A placeholder card while clips load: the card's shape with soft, slowly pulsing bars. */
@Composable
fun MPLoadingCard(seed: Int, modifier: Modifier = Modifier) {
    val palette = LocalMPPalette.current
    val pulse = rememberInfiniteTransition(label = "loading")
    val alpha by pulse.animateFloat(
        0.9f, 0.45f, infiniteRepeatable(tween(900, delayMillis = seed * 120), RepeatMode.Reverse), label = "alpha"
    )
    Column(
        modifier.graphicsLayer { this.alpha = alpha; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha }.mpCard().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(9.dp)).background(palette.idleButton))
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size((150 + (seed * 37) % 80).dp, 11.dp).clip(CircleShape).background(palette.idleButton))
                Box(Modifier.size(90.dp, 9.dp).clip(CircleShape).background(palette.idleButton))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(palette.idleButton))
            MPWaveform(seed * 13 + 5, Modifier.height(30.dp).alpha(0.6f))
        }
        Box(Modifier.fillMaxWidth().padding(end = 60.dp).height(9.dp).clip(CircleShape).background(palette.idleButton.copy(alpha = palette.idleButton.alpha * 0.6f)))
    }
}

@Composable
fun MPSpinner(modifier: Modifier = Modifier, size: Dp = 24.dp) {
    CircularProgressIndicator(modifier.size(size), color = LocalMPPalette.current.secondaryText, strokeWidth = 2.5.dp)
}

/** A centred message for empty and error states. */
@Composable
fun MPEmptyState(title: String, text: String? = null, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    val palette = LocalMPPalette.current
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(title, style = MPFont.cardTitle, color = palette.text, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (text != null) Text(text, style = MPFont.meta, color = palette.secondaryText, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        action?.invoke()
    }
}

// endregion

/** A clip's numbers where there's no action row. Only real numbers; none shows nothing. */
@Composable
fun MPCounts(post: net.minipod.android.domain.models.AudioPost, modifier: Modifier = Modifier) {
    val palette = LocalMPPalette.current
    val items = mpCountItems(post)
    if (items.isEmpty()) return
    Row(
        modifier.clearAndSetSemantics { contentDescription = items.joinToString(", ") { "${it.second} ${it.third}" } },
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items.forEach { (icon, count, _) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(icon, null, tint = palette.secondaryText, modifier = Modifier.size(15.dp))
                Text(mpShortCount(count), style = MPFont.count, color = palette.secondaryText)
            }
        }
    }
}

fun mpCountItems(post: net.minipod.android.domain.models.AudioPost): List<Triple<ImageVector, Int, String>> = listOf(
    Triple(MPIcons.like, post.likes, "likes"), Triple(MPIcons.reply, post.commentsCount, "replies"),
    Triple(MPIcons.repost, post.reposts, "reposts"), Triple(MPIcons.zap, post.zaps, "sats zapped"),
    Triple(MPIcons.save, post.saves, "saves")
).filter { it.second > 0 }

/** The action icons, in one place so every screen uses the same ones. */
object MPIcons {
    val like = Icons.Outlined.FavoriteBorder
    val liked = Icons.Filled.Favorite
    val reply = Icons.Outlined.ChatBubbleOutline
    val replyOn = Icons.Filled.ChatBubble
    val repost = Icons.Outlined.Repeat
    val zap = Icons.Outlined.Bolt
    val zapped = Icons.Filled.Bolt
    val save = Icons.Outlined.BookmarkBorder
    val saved = Icons.Filled.Bookmark
    val share = Icons.Outlined.Share
}

/**
 * The player's clip and whether it's playing, without the position. A page that reads this
 * redraws when a clip starts, stops or changes, not four times a second while one plays.
 */
@Composable
fun net.minipod.android.core.audio.AudioPlayer.rememberPlaybackKeys(): androidx.compose.runtime.State<net.minipod.android.core.audio.PlaybackState> {
    val full = state.collectAsState()
    return remember(this) {
        androidx.compose.runtime.derivedStateOf {
            full.value.let { net.minipod.android.core.audio.PlaybackState(isPlaying = it.isPlaying, currentUrl = it.currentUrl, currentPostId = it.currentPostId) }
        }
    }
}
