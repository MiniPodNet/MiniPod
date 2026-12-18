package net.minipod.android.presentation.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import net.minipod.android.ui.theme.LocalAppColors

/**
 * Mirrors iOS `LoadingSpinnerView`: rotating arc with rounded line cap.
 */
@Composable
fun LoadingSpinnerView(
    modifier: Modifier = Modifier,
    color: Color? = null,
    size: Dp = 32.dp
) {
    val tintColor = color ?: LocalAppColors.current.accent
    val transition = rememberInfiniteTransition(label = "spinner")
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "spinnerRotation"
    )

    Canvas(modifier = modifier.size(size)) {
        val sw = (this.size.minDimension * 0.08f)
        // Trim from 0.1 → 0.9 = 288 degrees of arc, starting at -90 + rotation
        rotate(degrees = rotation) {
            drawArc(
                color = tintColor,
                startAngle = -90f + 0.1f * 360f,
                sweepAngle = 0.8f * 360f,
                useCenter = false,
                topLeft = Offset(sw / 2f, sw / 2f),
                size = Size(this.size.width - sw, this.size.height - sw),
                style = Stroke(width = sw, cap = StrokeCap.Round)
            )
        }
    }
}
