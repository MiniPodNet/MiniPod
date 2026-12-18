package net.minipod.android.presentation.mp

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.domain.models.AudioPost
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// The cassette and the dot screens. Mirrors iOS MPCassette.swift and the matching parts of
// MPComponents.swift. The playing clip is a cassette: two reels turn like real tape (the left one
// empties, the right one fills, the emptier reel spins faster), the tape runs round two rollers,
// and the clip's dot waveform sits between the reels, lit in the signal colour as it plays with a
// white column for the playhead. Tap or drag across the window to jump.

// region Dot waveform helpers

/** How many dots are lit in a column: the same shape for a clip everywhere (and on iPhone). */
fun mpLitRows(column: Int, seed: Int, rows: Int): Int {
    val level = mpWaveLevel(column, seed).toDouble()
    val texture = ((level - 0.16) / 0.76).coerceIn(0.0, 1.0)
    val s = (seed % 97).toDouble()
    val phrase = 0.5 + 0.5 * sin(column * 0.21 + s * 0.7)
    val breath = 0.5 + 0.5 * sin(column * 0.083 + s * 0.31)
    val jitter = 0.5 + 0.5 * sin(column * 1.9 + s * 2.3) * cos(column * 0.7 + s)
    val shape = 0.12 + 0.88 * (0.30 * phrase + 0.15 * breath + 0.30 * texture + 0.25 * jitter)
    return (shape * rows).roundToInt().coerceIn(1, rows)
}

/** "02:05". */
fun mpClock2(seconds: Int): String = "%02d:%02d".format(seconds / 60, seconds % 60)

/** Width over height of a dot grid with round dots and 1.6dp gaps. */
fun mpDotAspect(columns: Int, rows: Int): Float {
    val dot = 6.1f; val gap = 1.6f
    return (columns * dot + (columns - 1) * gap) / (rows * dot + (rows - 1) * gap)
}

private val Mono = FontFamily.Monospace

// endregion

// region Cassette screen

/** Reel angles and speed, kept between frames. */
private class ReelMotion {
    var angleL = 0.0
    var angleR = 40.0
    var speed = 0.0
    var burst = 0.0
    var lastNanos = 0L
    var lastProgress = -1.0
}

@Composable
fun MPCassetteScreen(
    seed: Int,
    progress: Float,
    isPlaying: Boolean,
    elapsed: Int,
    length: Int,
    modifier: Modifier = Modifier,
    rate: Float = 1f,
    isLoading: Boolean = false,
    isSilent: Boolean = false,
    counter: String? = null,
    onSeek: ((Float) -> Unit)? = null
) {
    val palette = LocalMPPalette.current
    val motion = remember { ReelMotion() }
    val frame = remember { mutableLongStateOf(0L) }
    val live by rememberUpdatedState(Triple(progress, isPlaying, rate))
    val seek by rememberUpdatedState(onSeek)
    // 30-ish frames a second while the reels move; still otherwise.
    LaunchedEffect(isPlaying) {
        while (true) {
            withFrameNanos { frame.longValue = it }
            if (!live.second && motion.speed < 0.01 && motion.burst == 0.0) {
                // One last frame to settle, then wait for the next change.
                break
            }
            kotlinx.coroutines.delay(25)   // screens refresh 60 to 120 times a second; this doesn't need to
        }
    }
    LaunchedEffect(progress) {
        // A jump makes the reels whirr for a moment, even while paused.
        if (!isPlaying) {
            val start = System.nanoTime()
            while (System.nanoTime() - start < 1_200_000_000L && (motion.burst != 0.0 || motion.speed > 0.01)) {
                withFrameNanos { frame.longValue = it }
                kotlinx.coroutines.delay(25)
            }
        }
    }
    val dotsInset = 98.dp
    Box(
        modifier
            .fillMaxWidth()
            .height(116.dp)
            .clip(RoundedCornerShape(15.dp))
            .pointerInput(Unit) {
                val inset = dotsInset.toPx()
                fun fraction(x: Float) = ((x - inset) / max(1f, size.width - 2 * inset)).coerceIn(0f, 0.99f)
                detectTapGestures { seek?.invoke(fraction(it.x)) }
            }
            .pointerInput(Unit) {
                val inset = dotsInset.toPx()
                var x = 0f
                detectHorizontalDragGestures(
                    onDragStart = { x = it.x },
                    onDragEnd = { seek?.invoke(((x - inset) / max(1f, size.width - 2 * inset)).coerceIn(0f, 0.99f)) }
                ) { change, _ -> change.consume(); x = change.position.x }
            }
            .semantics {
                contentDescription = if (isPlaying) "Playing" else "Paused"
                stateDescription = "${(progress * 100).toInt()} percent played"
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            frame.longValue // read, so each frame redraws
            advance(motion, frame.longValue, progress.toDouble(), isPlaying, rate.toDouble(), length)
            drawDeck(motion, progress)
            drawDots(seed, progress, palette.signal)
            drawGlass()
        }
        // Counter at the top, status line under the dots.
        Column(Modifier.fillMaxSize().clearAndSetSemantics { }, horizontalAlignment = Alignment.CenterHorizontally) {
            if (counter != null) Text(
                counter, fontSize = 9.sp, fontWeight = FontWeight.SemiBold, fontFamily = Mono, letterSpacing = 1.6.sp,
                color = Color(0xFF6F6F6A), modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.padding(bottom = 26.dp)) {
                Box(
                    Modifier.size(7.dp)
                        .then(if (isPlaying) Modifier.shadow(4.dp, CircleShape, ambientColor = palette.signal, spotColor = palette.signal) else Modifier)
                        .clip(CircleShape).background(if (isPlaying) palette.signal else palette.signal.copy(alpha = 0.3f))
                )
                val status = when {
                    isSilent -> "NO AUDIO"
                    isPlaying -> "PLAYING"
                    isLoading -> "LOADING"
                    progress >= 0.995f -> "NEXT"
                    else -> "PAUSED"
                }
                val text = if (isSilent) status else "$status • ${mpClock2(elapsed)}" + if (length > 0) " / ${mpClock2(length)}" else ""
                Text(text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.2.sp, color = Color(0xFFBDBDB8), style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
            }
        }
    }
}

private fun reelRadii(progress: Float): Pair<Float, Float> {
    val f = progress.coerceIn(0f, 1f)
    val a = R_MIN * R_MIN
    val b = R_MAX * R_MAX - a
    return sqrt(a + b * (1 - f)) to sqrt(a + b * f)
}

private const val CY = 54f
private const val INSET = 40f
private const val R_MIN = 22.5f
private const val R_MAX = 52f
private const val R_HUB = 20f
private const val DOTS_INSET = 98f
private const val DOTS_TOP = 22f
private const val DOTS_HEIGHT = 42f
private const val DOT_ROWS = 6

/**
 * Tape moves at a steady speed, so each reel turns at speed ÷ its radius. Speed eases up on play
 * and coasts down on pause; a jump makes the reels whirr for a moment.
 */
private fun advance(m: ReelMotion, nanos: Long, progress: Double, isPlaying: Boolean, rate: Double, length: Int) {
    val dt = if (m.lastNanos == 0L || nanos == 0L) 0.0 else ((nanos - m.lastNanos) / 1e9).coerceIn(0.0, 0.05)
    if (nanos != 0L) m.lastNanos = nanos
    if (m.lastProgress >= 0) {
        val jump = progress - m.lastProgress
        if (abs(jump) > 0.02) m.burst += jump * 3.4 * max(length, 30)
    }
    m.lastProgress = progress
    val target = if (isPlaying) max(rate, 0.5) else 0.0
    m.speed += (target - m.speed) * min(1.0, dt * (if (isPlaying) 5.0 else 2.4))
    if (!isPlaying && m.speed < 0.01) m.speed = 0.0
    val v = m.speed * 60 + m.burst
    m.burst *= 0.02.pow(dt)
    if (abs(m.burst) < 0.5) m.burst = 0.0
    val (rL, rR) = reelRadii(progress.toFloat())
    m.angleL += v / rL * dt * 57.3
    m.angleR += v / rR * dt * 57.3
}

/** Drawing works in design points (dp) so the cassette matches the iPhone at any density. */
private fun DrawScope.drawDeck(m: ReelMotion, progress: Float) {
    val u = density
    val w = size.width / u
    val h = size.height / u
    inPoints(u) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF1E1E22), Color(0xFF07070A), Color(0xFF030303)), 0f, h), size = Size(w, h))
        val (rL, rR) = reelRadii(progress)
        drawReel(Offset(INSET, CY), rL, m.angleL.toFloat())
        drawReel(Offset(w - INSET, CY), rR, m.angleR.toFloat())

        // Tape: off the bottom of each pack, round the rollers, along the bottom.
        val rollY = h - 12f
        val roll = 4.2f
        val lRoll = Offset(w * 0.29f, rollY - roll)
        val rRoll = Offset(w * 0.71f, rollY - roll)
        val tl = tangent(Offset(INSET, CY), rL, lRoll, 1f)
        val tr = tangent(Offset(w - INSET, CY), rR, rRoll, -1f)
        val tape = Path().apply { moveTo(tl.x, tl.y); lineTo(lRoll.x, lRoll.y); lineTo(rRoll.x, rRoll.y); lineTo(tr.x, tr.y) }
        drawPath(tape, Brush.verticalGradient(listOf(Color(0xFF8B5733), Color(0xFF3D2314)), rollY - 8, rollY), style = Stroke(2.6f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(tape, Color(1f, 0.8f, 0.63f, 0.28f), style = Stroke(0.7f, join = StrokeJoin.Round))
        for (x in listOf(w * 0.29f, w * 0.71f)) {
            val p = Offset(x, rollY)
            drawCircle(Color(0xFF0D0D0E), roll + 1.6f, p)
            drawCircle(Brush.radialGradient(listOf(Color(0xFFF4F4F6), Color(0xFF77777D)), Offset(p.x - 1.3f, p.y - 1.4f), roll * 1.4f), roll, p)
            drawCircle(Color(0xFF2A2A2C), 1.3f, p)
        }
        // Smoked glass over the reels and tape, and shade at the side walls.
        drawRect(Brush.verticalGradient(listOf(Color(0.15f, 0.15f, 0.17f, 0.22f), Color.Black.copy(alpha = 0.3f)), 0f, h), size = Size(w, h))
        drawRect(Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent), 0f, 26f), size = Size(26f, h))
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)), w - 26f, w), topLeft = Offset(w - 26f, 0f), size = Size(26f, h))
    }
}

private inline fun DrawScope.inPoints(factor: Float, crossinline block: DrawScope.() -> Unit) {
    withTransform({ scale(factor, factor, Offset.Zero) }) { block() }
}

private fun DrawScope.drawReel(center: Offset, radius: Float, angle: Float) {
    translate(center.x, center.y) {
        // Clear flange with three spokes (seen as the tape runs out).
        rotate(angle, Offset.Zero) {
            drawCircle(Color.White.copy(alpha = 0.018f), R_MAX + 2, Offset.Zero)
            drawCircle(Color.White.copy(alpha = 0.09f), R_MAX + 2, Offset.Zero, style = Stroke(0.8f))
            for (k in 0 until 3) rotate(k * 120f, Offset.Zero) {
                val tl = Offset(-3f, -R_MAX)
                val sz = Size(6f, R_MAX - R_HUB)
                drawRoundRect(Color.White.copy(alpha = 0.035f), tl, sz, CornerRadius(2f))
                drawRoundRect(Color.White.copy(alpha = 0.07f), tl, sz, CornerRadius(2f), style = Stroke(0.6f))
            }
        }
        // Wound tape: brown pack with winding grooves and a fixed soft sheen.
        drawCircle(
            Brush.radialGradient(
                0f to Color(0xFF3A2216), 0.55f to Color(0xFF5B3622), 0.9f to Color(0xFF4A2B1A), 1f to Color(0xFF2A170D),
                center = Offset.Zero, radius = R_MAX
            ), radius, Offset.Zero
        )
        var q = R_MIN + 1
        var i = 0
        while (q < radius) {
            drawCircle(Color.Black.copy(alpha = if (i % 3 == 0) 0.32f else 0.14f), q, Offset.Zero, style = Stroke(0.55f))
            q += 1.7f; i++
        }
        drawCircle(
            Brush.linearGradient(
                0f to Color(1f, 0.84f, 0.7f, 0.26f), 0.35f to Color(1f, 0.84f, 0.7f, 0.05f), 0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.35f),
                start = Offset(-radius, -radius), end = Offset(radius, radius)
            ), radius, Offset.Zero
        )
        drawCircle(Color.Black.copy(alpha = 0.55f), radius, Offset.Zero, style = Stroke(1.2f))
        // Hub: white with six drive teeth and a clamp notch, so it's clear it turns.
        rotate(angle, Offset.Zero) {
            drawCircle(
                Brush.linearGradient(listOf(Color(0xFFF0F0F3), Color(0xFF7D7D84), Color(0xFFF0F0F3)), Offset(-R_HUB, -R_HUB), Offset(R_HUB, R_HUB)),
                R_HUB, Offset.Zero
            )
            drawCircle(Color.Black.copy(alpha = 0.5f), R_HUB, Offset.Zero, style = Stroke(0.8f))
            drawCircle(Color.Black.copy(alpha = 0.18f), R_HUB - 3.2f, Offset.Zero, style = Stroke(1f))
            drawRoundRect(Color(0xFF1A1A1C), Offset(-2f, -R_HUB - 0.2f), Size(4f, 5f), CornerRadius(1f))
            drawCircle(Color(0xFF0B0B0C), 11.6f, Offset.Zero)
            for (k in 0 until 6) rotate(k * 60f, Offset.Zero) {
                drawPath(Path().apply { moveTo(-2.4f, -11.6f); lineTo(0f, -7.6f); lineTo(2.4f, -11.6f); close() }, Color(0xFFC9C9CE))
            }
        }
        // A small fixed shine on the hub.
        rotate(-35f, Offset.Zero) { drawOval(Color.White.copy(alpha = 0.22f), Offset(-14f, -13.6f), Size(14f, 5.2f)) }
    }
}

private fun DrawScope.drawDots(seed: Int, progress: Float, signal: Color) {
    val u = density
    val w = size.width / u
    val width = w - 2 * DOTS_INSET
    if (width <= 40) return
    inPoints(u) {
        val columns = max(10, (width / 4.7f).toInt())
        val cw = width / columns
        val ch = DOTS_HEIGHT / DOT_ROWS
        val r = min(cw, ch) * 0.36f
        val head = min(columns - 1, (progress * columns).toInt())
        for (col in 0 until columns) {
            val lit = mpLitRows(col, seed, DOT_ROWS)
            for (row in 0 until DOT_ROWS) {
                val c = Offset(DOTS_INSET + (col + 0.5f) * cw, DOTS_TOP + DOTS_HEIGHT - (row + 0.5f) * ch)
                val on = row < lit
                // Glow is a soft larger dot behind, not a shadow filter per dot.
                if (on && progress > 0 && col == head) {
                    drawCircle(Color.White.copy(alpha = 0.22f), r * 1.8f, c)
                    drawCircle(Color.White, r, c)
                } else if (on && col.toFloat() / columns < progress) {
                    drawCircle(signal.copy(alpha = 0.22f), r * 1.6f, c)
                    drawCircle(signal, r, c)
                } else {
                    drawCircle(if (on) Color(0xFF5C5C58) else Color(0xFF1B1B1B), r, c)
                }
            }
        }
    }
}

private fun DrawScope.drawGlass() {
    val w = size.width
    val h = size.height
    drawRect(
        Brush.linearGradient(
            0.04f to Color.Transparent, 0.10f to Color.White.copy(alpha = 0.08f), 0.22f to Color.White.copy(alpha = 0.025f),
            0.30f to Color.Transparent, 0.62f to Color.Transparent, 0.68f to Color.White.copy(alpha = 0.04f), 0.74f to Color.Transparent,
            start = Offset.Zero, end = Offset(w, h * 0.45f)
        )
    )
    drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.07f), Color.Transparent), 0f, h * 0.22f), size = Size(w, h * 0.22f))
    drawRoundRect(Color.White.copy(alpha = 0.08f), Offset(0.5f, 0.5f), Size(w - 1, h - 1), CornerRadius(15.dp.toPx()), style = Stroke(1.dp.toPx()))
    drawLine(Color.White.copy(alpha = 0.22f), Offset(10.dp.toPx(), 0.5.dp.toPx()), Offset(w - 10.dp.toPx(), 0.5.dp.toPx()), 1.dp.toPx())
}

/**
 * One still frame of the cassette, for the shared video (Share as video): drawn off screen onto
 * [canvas], [widthPx] wide, with fixed reel angles. Design points are scaled by [scale].
 */
fun mpDrawCassetteFrame(
    canvas: androidx.compose.ui.graphics.Canvas, widthPx: Float, scale: Float,
    seed: Int, progress: Float, angleL: Double, angleR: Double, signal: Color
) {
    val m = ReelMotion().apply { this.angleL = angleL; this.angleR = angleR }
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(scale), androidx.compose.ui.unit.LayoutDirection.Ltr, canvas, Size(widthPx, MP_CASSETTE_HEIGHT * scale)
    ) {
        drawDeck(m, progress)
        drawDots(seed, progress, signal)
        drawGlass()
    }
}

/** The cassette's height in design points. */
const val MP_CASSETTE_HEIGHT = 116f

/** Tape left on each reel at this point in the clip: the left empties as the right fills. */
fun mpReelRadii(progress: Float): Pair<Float, Float> = reelRadii(progress)

/** Where the tape leaves a pack on its way to a roller. */
private fun tangent(center: Offset, radius: Float, p: Offset, side: Float): Offset {
    val dx = p.x - center.x
    val dy = p.y - center.y
    val d = max(radius + 0.1f, hypot(dx, dy))
    val th = atan2(dy, dx)
    val a = acos(min(1f, radius / d))
    val ang = th + side * a
    return Offset(center.x + radius * cos(ang), center.y + radius * sin(ang))
}

// endregion

// region Cassette parts: frame, panels and keys

/** The playing card's metal frame and shell. */
fun Modifier.mpCassetteFrame(): Modifier = composed {
    val p = LocalMPPalette.current
    val outer = RoundedCornerShape(30.dp)
    val inner = RoundedCornerShape(27.dp)
    this
        .shadow(18.dp, outer, ambientColor = Color.Black.copy(alpha = 0.55f), spotColor = Color.Black.copy(alpha = 0.55f))
        .clip(outer)
        .background(Brush.linearGradient(0f to p.frameLight, 0.3f to p.frameMid, 0.7f to p.frameDark, 1f to p.frameMid))
        .padding(3.dp)
        .clip(inner)
        .background(Brush.verticalGradient(listOf(p.shellTop, p.shellBottom)))
        .border(1.dp, Color.White.copy(alpha = 0.06f), inner)
}

/** An inset panel inside the cassette (header, controls). */
fun Modifier.mpCassettePanel(radius: Dp = 18.dp): Modifier = composed {
    val p = LocalMPPalette.current
    val shape = RoundedCornerShape(radius)
    clip(shape).background(Brush.verticalGradient(listOf(p.panelTop, p.panelBottom))).border(1.dp, p.rim, shape)
}

/** A raised key that presses down. [glow] rings it in the signal colour (play/pause). */
@Composable
fun MPKey(
    label: String, modifier: Modifier = Modifier, glow: Boolean = false, onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit
) {
    val p = LocalMPPalette.current
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState()
    val drop by animateDpAsState(if (down) 3.dp else 0.dp, tween(80), label = "key")
    val shape = RoundedCornerShape(12.dp)
    Box(modifier.height(42.dp)) {
        // The key's side, seen below it until it's pressed.
        Box(Modifier.fillMaxWidth().height(38.dp).offset(y = 4.dp).clip(shape).background(Color.Black.copy(alpha = 0.45f)))
        Box(
            Modifier.fillMaxWidth().height(38.dp).offset(y = drop)
                .then(if (glow) Modifier.shadow(9.dp, shape, ambientColor = p.signal, spotColor = p.signal) else Modifier)
                .clip(shape)
                .background(Brush.verticalGradient(listOf(p.keyTop, p.keyBottom)))
                .border(if (glow) 2.dp else 1.dp, if (glow) p.signal else p.rim, shape)
                .semantics { contentDescription = label }
                .clickable(source, null, onClick = onClick),
            contentAlignment = Alignment.Center,
            content = content
        )
    }
}

// endregion

// region Dot screens and small dots

/** A small grey dot waveform for cards waiting to play, matching the dot screen. */
@Composable
fun MPMiniDots(seed: Int, modifier: Modifier = Modifier, columns: Int = 9, rows: Int = 4) {
    val p = LocalMPPalette.current
    val dot = 3.5f; val gap = 2f
    Canvas(modifier.size((columns * dot + (columns - 1) * gap).dp, (rows * dot + (rows - 1) * gap).dp).clearAndSetSemantics { }) {
        val d = dot.dp.toPx(); val g = gap.dp.toPx()
        for (c in 0 until columns) {
            val lit = mpLitRows(c, seed, rows)
            for (r in 0 until rows) {
                drawCircle(
                    if (r < lit) p.secondaryText.copy(alpha = 0.75f) else p.dotOff.copy(alpha = 0.9f), d / 2,
                    Offset(c * (d + g) + d / 2, size.height - (r + 1) * d - r * g + d / 2)
                )
            }
        }
    }
}

/** A small dot waveform for a note in a conversation. */
@Composable
fun MPBubbleDots(seed: String, modifier: Modifier = Modifier) {
    val p = LocalMPPalette.current
    val heights = seed.take(10).map { 1 + it.code % 4 }
    Canvas(modifier.size(52.dp, 18.dp).clearAndSetSemantics { }) {
        val d = 3.6.dp.toPx(); val g = 1.6.dp.toPx()
        heights.forEachIndexed { c, h ->
            for (r in 0 until h) drawCircle(p.secondaryText.copy(alpha = 0.8f), d / 2, Offset(c * (d + g) + d / 2, size.height - r * (d + g) - d / 2))
        }
    }
}

/** The playing card's play button: a solid disc with a thin ring that fills as the clip plays. */
@Composable
fun MPRingPlayButton(isPlaying: Boolean, progress: Float, modifier: Modifier = Modifier, size: Dp = 58.dp, onClick: () -> Unit) {
    val p = LocalMPPalette.current
    Box(modifier.size(size + 9.dp).clip(CircleShape).mpTap(label = if (isPlaying) "Pause" else "Play", onClick = onClick), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 2.5.dp.toPx()
            drawCircle(p.rim, this.size.minDimension / 2 - stroke / 2, style = Stroke(stroke))
            if (progress > 0.005f) drawArc(
                p.signal, -90f, 360f * progress.coerceAtMost(1f), false,
                Offset(stroke / 2, stroke / 2), Size(this.size.width - stroke, this.size.height - stroke), style = Stroke(stroke, cap = StrokeCap.Round)
            )
        }
        Box(Modifier.size(size).clip(CircleShape).background(Brush.verticalGradient(listOf(p.text, p.text.copy(alpha = 0.88f)))), contentAlignment = Alignment.Center) {
            Icon(
                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, null,
                tint = p.background, modifier = Modifier.size(size * 0.5f).offset(x = if (isPlaying) 0.dp else 2.dp)
            )
        }
    }
}

// endregion

// region Clip row (the up-next card look, for lists like Search)

/** A clip in the up-next card style: face, title, who and when, small dots, length and play. */
@Composable
fun MPClipRow(post: AudioPost, modifier: Modifier = Modifier, name: String? = null, avatar: String? = null, onClick: () -> Unit) {
    val p = LocalMPPalette.current
    val who = name ?: post.username
    val title = post.title.ifBlank { "Voice note" }
    Column(
        modifier.fillMaxWidth().mpCard().mpTap(label = "$title, by $who", onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MPAvatar(who, avatar ?: post.avatarUrl, size = 32.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MPFont.listenTitle, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$who · ${post.relativeTimestamp}", fontSize = 12.5.sp, color = p.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            MPMiniDots(mpSeed(post.id), columns = 12)
            if (post.duration > 0) Text(mpClock(post.duration), style = MPFont.readout, color = p.icon, maxLines = 1)
            Box(Modifier.size(32.dp).clip(CircleShape).background(p.idleButton), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PlayArrow, null, tint = p.text, modifier = Modifier.size(17.dp))
            }
        }
        if (mpCountItems(post).isNotEmpty()) MPCounts(post, Modifier.padding(start = 42.dp))
    }
}

// endregion

// region Replier faces

/** One face per person, newest first. */
fun mpUniqueRepliers(replies: List<AudioPost>): List<AudioPost> {
    val seen = mutableSetOf<String>()
    return replies.filter { seen.add(it.pubkey) }
}

/** Up to three stacked faces of the people who replied, for the replies row. */
@Composable
fun MPReplierFaces(loader: MPRepliesLoader) {
    val p = LocalMPPalette.current
    LaunchedEffect(loader) { if (loader.replies.isEmpty()) loader.load() }
    val people = mpUniqueRepliers(loader.replies).take(3)
    Row(Modifier.clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
        if (people.isEmpty()) Box(Modifier.size(20.dp).clip(CircleShape).background(p.idleButton))
        people.forEach { reply ->
            MPAvatar(reply.username, reply.avatarUrl, Modifier.border(1.5.dp, p.playingSlabBottom, CircleShape), size = 20.dp)
        }
    }
}

// endregion

/**
 * The plain dot screen (no reels): PLAYING/PAUSED, the clip's dots lit up to where it has played,
 * and the time. Tap or drag across the dots to jump. Used to play back a new recording.
 */
@Composable
fun MPDotScreen(
    seed: Int, progress: Float, isPlaying: Boolean, elapsed: Int, length: Int,
    modifier: Modifier = Modifier, trailing: String? = null, columns: Int = 42, rows: Int = 6, onSeek: ((Float) -> Unit)? = null
) {
    val p = LocalMPPalette.current
    val seek by rememberUpdatedState(onSeek)
    val mono = androidx.compose.ui.text.TextStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(p.screen)
            .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(13.dp)).padding(horizontal = 10.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = if (isPlaying) "Playing" else "Paused"
                stateDescription = "${(progress * 100).toInt()} percent played"
            },
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(if (isPlaying) p.signal else p.signal.copy(alpha = 0.3f)))
            Text(if (isPlaying) "PLAYING" else "PAUSED", style = mono, fontSize = 9.sp, letterSpacing = 1.4.sp, color = Color(0xFFE9E9E4))
            if (length > 0) Text("· " + mpClock(length), style = mono, fontSize = 9.sp, letterSpacing = 1.sp, color = Color(0xFF7D7D78))
            Spacer(Modifier.weight(1f))
            trailing?.let { Text(it, style = mono, fontSize = 9.sp, letterSpacing = 1.sp, color = Color(0xFF7D7D78)) }
        }
        val gapDp = 1.6f
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(mpDotAspect(columns, rows)).pointerInput(Unit) {
                detectTapGestures { o -> seek?.invoke((o.x / size.width).coerceIn(0f, 0.99f)) }
            }.pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ -> seek?.invoke((change.position.x / size.width).coerceIn(0f, 0.99f)) }
            }
        ) {
            val gap = gapDp * density
            val dot = maxOf(1.5f * density, (size.width - gap * (columns - 1)) / columns)
            val head = minOf(columns - 1, (progress * columns).toInt())
            for (c in 0 until columns) {
                val lit = mpLitRows(c, seed, rows)
                for (r in 0 until rows) {
                    val x = c * (dot + gap)
                    val y = size.height - (r + 1) * dot - r * gap
                    val color = when {
                        r >= lit -> p.dotOff
                        progress > 0f && c == head -> Color.White
                        c.toFloat() / columns < progress -> p.signal
                        else -> p.dotQuiet
                    }
                    drawCircle(color, dot / 2, Offset(x + dot / 2, y + dot / 2))
                }
            }
        }
        Row {
            Text(mpClock2(elapsed), style = mono, fontSize = 10.5.sp, color = Color(0xFFF2F2EE))
            Spacer(Modifier.weight(1f))
            if (length > 0) Text("-" + mpClock2(maxOf(0, length - elapsed)), style = mono, fontSize = 10.5.sp, color = Color(0xFF7D7D78))
        }
    }
}
