package net.minipod.android.presentation.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import net.minipod.android.ui.theme.ColorMode
import net.minipod.android.ui.theme.LocalColorMode

/**
 * iOS-style soft drop shadow — sets BOTH `ambientColor` and `spotColor` to the same color
 * so a single SwiftUI `.shadow(color:radius:)` translates faithfully. Compose's default
 * `Modifier.shadow(elevation)` falls back to an opaque black `spotColor`, which reads
 * much brighter than SwiftUI's translucent shadow on dark backgrounds.
 */
@Composable
fun Modifier.softShadow(
    elevation: Dp,
    shape: Shape = RectangleShape,
    darkColor: Color = Color.Black.copy(alpha = 0.30f),
    lightColor: Color = Color.Black.copy(alpha = 0.08f)
): Modifier {
    val isDark = LocalColorMode.current == ColorMode.Dark
    val color = if (isDark) darkColor else lightColor
    return this.shadow(
        elevation = elevation,
        shape = shape,
        ambientColor = color,
        spotColor = color
    )
}
