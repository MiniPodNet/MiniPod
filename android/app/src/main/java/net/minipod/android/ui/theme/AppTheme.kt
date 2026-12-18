package net.minipod.android.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Mirrors iOS AppTheme.swift — same accent palette, same hex values, same names.

enum class AppThemeOption(val accentHex: Long, val displayName: String) {
    Cyan(0xFF06B6D4, "Cyan"),
    Purple(0xFFA855F7, "Purple"),
    Green(0xFF22C55E, "Green"),
    Pink(0xFFEC4899, "Pink"),
    Orange(0xFFF97316, "Orange"),
    Yellow(0xFFEAB308, "Yellow");

    val accent: Color get() = Color(accentHex)

    fun colors(mode: ColorMode): ThemeColors {
        val a = accent
        return when (mode) {
            ColorMode.Dark -> ThemeColors(
                accent          = a,
                accentBorder    = a.copy(alpha = 0.35f),
                accentSurface   = a.copy(alpha = 0.12f),
                textPrimary     = Color(0xFFF8FAFC),
                textSecondary   = Color(0xFFF8FAFC).copy(alpha = 0.70f),
                textMuted       = Color(0xFFF8FAFC).copy(alpha = 0.45f),
                borderBase      = Color.White.copy(alpha = 0.12f),
                cardBg          = Color(0xFF080D16).copy(alpha = 0.92f),
                appBg           = Color(0xFF04070C),
                dockBg          = Color(0xFF0A0F1C),
                micButtonBg     = Color(0xFFF8FAFC),
                micButtonText   = Color(0xFF020617),
                progressFill    = a,
                isDark          = true
            )
            ColorMode.Light -> ThemeColors(
                accent          = a,
                accentBorder    = a.copy(alpha = 0.40f),
                accentSurface   = a.copy(alpha = 0.10f),
                textPrimary     = Color(0xFF0F172A),
                textSecondary   = Color(0xFF0F172A).copy(alpha = 0.68f),
                textMuted       = Color(0xFF0F172A).copy(alpha = 0.45f),
                borderBase      = Color.Black.copy(alpha = 0.12f),
                cardBg          = Color.White.copy(alpha = 0.96f),
                appBg           = Color(0xFFF1F5F9),
                dockBg          = Color.White.copy(alpha = 0.92f),
                micButtonBg     = Color(0xFF0F172A),
                micButtonText   = Color(0xFFF8FAFC),
                progressFill    = a,
                isDark          = false
            )
        }
    }

    companion object {
        fun fromName(raw: String?): AppThemeOption =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: Green
    }
}

enum class ColorMode { Dark, Light;
    companion object {
        fun fromName(raw: String?): ColorMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: Dark
    }
}

@Immutable
data class ThemeColors(
    val accent: Color,
    val accentBorder: Color,
    val accentSurface: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val borderBase: Color,
    val cardBg: Color,
    val appBg: Color,
    val dockBg: Color,
    val micButtonBg: Color,
    val micButtonText: Color,
    val progressFill: Color,
    val isDark: Boolean
) {
    val errorRed: Color = Color(0xFFEF4444)
    val successGreen: Color = Color(0xFF22C55E)
    val infoCyan: Color = Color(0xFF06B6D4)
}

/**
 * Multiplies the receiver's alpha by [factor]. Mirrors SwiftUI's `Color.opacity(_:)`
 * semantics, which compound with any pre-existing alpha — unlike Compose's `Color.copy(alpha = ...)`
 * which *replaces* the alpha. Use this anywhere we want iOS-faithful translucency on top of
 * already-translucent theme tokens like `borderBase`, `textSecondary`, etc.
 */
fun Color.fade(by: Float): Color = copy(alpha = (alpha * by).coerceIn(0f, 1f))

// Default for previews / before MiniPodTheme is mounted.
private val DefaultColors = AppThemeOption.Green.colors(ColorMode.Dark)

val LocalAppColors = staticCompositionLocalOf<ThemeColors> { DefaultColors }
val LocalAppTheme = compositionLocalOf { AppThemeOption.Green }
val LocalColorMode = compositionLocalOf { ColorMode.Dark }
