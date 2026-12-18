package net.minipod.android.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlin.math.floor
import kotlin.math.sin

/**
 * Deterministic generative avatar — mirrors iOS `AvatarPatternView`.
 * 5 blurred-look circles seeded by the first 6 hex chars of the pubkey.
 */
@Composable
fun AvatarPatternView(
    patternId: String,
    modifier: Modifier = Modifier
) {
    val seed = remember(patternId) { patternId.sumOf { it.code } }

    fun rand(index: Int): Double {
        val x = sin((seed + index * 7).toDouble()) * 10000.0
        return x - floor(x)
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        // Skip drawing if the canvas hasn't been measured yet — building a Shader with
        // zero-extent bounds throws IllegalArgumentException in Android's native LinearGradient.
        if (w <= 0f || h <= 0f) return@Canvas

        // Background gradient — top-left to bottom-right; pass colors only and let
        // Compose pick safe extent values, never explicit Offset(w,h) which was the prior
        // crash (race between measure and draw could give w=0 or h=0).
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF050D1E), Color(0xFF0A142E))
            )
        )

        for (i in 0 until 5) {
            val x = (rand(i * 3) * w).toFloat()
            val y = (rand(i * 3 + 1) * h).toFloat()
            val r = ((rand(i * 3 + 2) * 0.5 + 0.2) * w).toFloat()

            val hue = (rand(i * 5) * 0.2 + 0.5).toFloat()  // blue-purple range
            val color = hsvToColor(hue * 360f, 0.7f, 0.8f).copy(alpha = 0.35f)
            drawCircle(color = color, radius = r / 2f, center = Offset(x, y), style = Fill)
        }
    }
}

/**
 * Avatar — image if URL provided, otherwise generative pattern.
 * Mirrors iOS `AvatarView`.
 */
@Composable
fun AvatarView(
    avatarUrl: String?,
    patternId: String,
    size: Dp,
    cornerRadius: Dp = 12.dp,
    modifier: Modifier = Modifier
) {
    val shape = if (cornerRadius >= size / 2) CircleShape else RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier.size(size).clip(shape),
        contentAlignment = Alignment.Center
    ) {
        if (!avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(avatarUrl)
                    .crossfade(true)
                    .build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size).clip(shape)
            )
        } else {
            AvatarPatternView(patternId = patternId, modifier = Modifier.size(size).clip(shape))
        }
    }
}

private fun hsvToColor(h: Float, s: Float, v: Float): Color {
    val c = v * s
    val hh = (h / 60f).let { if (it < 0) it + 6 else it }
    val x = c * (1 - kotlin.math.abs(hh % 2 - 1))
    val (r, g, b) = when {
        hh < 1 -> Triple(c, x, 0f)
        hh < 2 -> Triple(x, c, 0f)
        hh < 3 -> Triple(0f, c, x)
        hh < 4 -> Triple(0f, x, c)
        hh < 5 -> Triple(x, 0f, c)
        else   -> Triple(c, 0f, x)
    }
    val m = v - c
    return Color(red = r + m, green = g + m, blue = b + m)
}
