package net.minipod.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

@Composable
fun MiniPodTheme(
    theme: AppThemeOption = AppThemeOption.Green,
    colorMode: ColorMode = ColorMode.Dark,
    content: @Composable () -> Unit
) {
    val colors = theme.colors(colorMode)
    val materialScheme = if (colorMode == ColorMode.Dark) {
        darkColorScheme(
            primary       = colors.accent,
            onPrimary     = Color.White,
            secondary     = colors.accent,
            background    = colors.appBg,
            surface       = colors.cardBg,
            onBackground  = colors.textPrimary,
            onSurface     = colors.textPrimary,
            error         = colors.errorRed
        )
    } else {
        lightColorScheme(
            primary       = colors.accent,
            onPrimary     = Color.White,
            secondary     = colors.accent,
            background    = colors.appBg,
            surface       = colors.cardBg,
            onBackground  = colors.textPrimary,
            onSurface     = colors.textPrimary,
            error         = colors.errorRed
        )
    }
    CompositionLocalProvider(
        LocalAppColors provides colors,
        LocalAppTheme provides theme,
        LocalColorMode provides colorMode
    ) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography  = Typography,
            content     = content
        )
    }
}
