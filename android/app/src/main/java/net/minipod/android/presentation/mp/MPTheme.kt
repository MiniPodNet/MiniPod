package net.minipod.android.presentation.mp

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// MiniPod design kit: theme. Mirrors iOS MPTheme.swift. Dark is the main look; Light, Ember
// and Forest are alternatives. Ember and Forest only change the accent (the play button and the
// played part of the waveform), so the design stays calm.

enum class MPStyle(val displayName: String) {
    Dark("Dark"), Light("Light"), Ember("Ember"), Forest("Forest");

    val isLight: Boolean get() = this == Light

    val palette: MPPalette
        get() = when (this) {
            Dark -> MPPalette.Dark
            Light -> MPPalette.Light
            Ember -> MPPalette.Dark.withAccent(Color(0xFFF0A36F), Color(0xFF231208))
            // Forest tints the background, the playing slab, the dot screen and the
            // signal colour, so it looks clearly different from Dark (not just the accent).
            Forest -> MPPalette.Dark.withAccent(Color(0xFF8FD3A8), Color(0xFF0D2416)).copy(
                background = Color(0xFF050A07),
                signal = Color(0xFF3DDC84),
                frameLight = Color(0xFF5E7A68), frameMid = Color(0xFF1F2E25), frameDark = Color(0xFF0C140F),
                shellTop = Color(0xFF1C2C22), shellBottom = Color(0xFF0B140F),
                panelTop = Color(0xFF15221A), panelBottom = Color(0xFF0A110D),
                keyTop = Color(0xFF18261D), keyBottom = Color(0xFF0E1712),
                onSignal = Color(0xFF05170C),
                playingSlabTop = Color(0xFF14221A), playingSlabBottom = Color(0xFF0B140F),
                screen = Color(0xFF020503),
                dotOff = Color(0xFF14201A), dotQuiet = Color(0xFF52665A),
                rim = Color(0xFF8FD3A8).copy(alpha = 0.12f),
                cardTop = Color(0xFF8FD3A8).copy(alpha = 0.08f),
                cardBottom = Color(0xFF8FD3A8).copy(alpha = 0.03f),
                secondaryText = Color(0xFF86968C),
                glassFill = Color(0xFF0F1D15).copy(alpha = 0.75f)
            )
        }
}

/** Every colour the screens use, so a theme change is one switch. */
@Immutable
data class MPPalette(
    val background: Color = Color.Black,
    /** Top and bottom of a card's soft gradient. */
    val cardTop: Color = Color.White.copy(alpha = 0.095f),
    val cardBottom: Color = Color.White.copy(alpha = 0.035f),
    val playingCardTop: Color = Color.White.copy(alpha = 0.13f),
    val playingCardBottom: Color = Color.White.copy(alpha = 0.045f),
    /** Thin edge around cards and glass, and the brighter edge on the playing card. */
    val rim: Color = Color.White.copy(alpha = 0.10f),
    val playingRim: Color = Color.White.copy(alpha = 0.16f),
    /** The light catch along the top edge of glass. */
    val highlight: Color = Color.White.copy(alpha = 0.22f),
    /** Body text a little softer than pure white; titles use [hiText]. */
    val text: Color = Color(0xFFDCDCE0),
    val hiText: Color = Color(0xFFEEEEF1),
    val secondaryText: Color = Color(0xFF8E8E93),
    val icon: Color = Color(0xFFD1D1D6),
    /** The play button and the played part of the waveform. */
    val accent: Color = Color(0xFFF2F2F7),
    val onAccent: Color = Color.Black,
    val idleButton: Color = Color.White.copy(alpha = 0.22f),
    val wave: Color = Color.White.copy(alpha = 0.26f),
    val avatarFill: Color = Color(0xFF3A3A3C),
    val avatarText: Color = Color(0xFF8E8E93),
    val glassFill: Color = Color(0xFF1E1E20).copy(alpha = 0.72f),
    val glassSelected: Color = Color.White.copy(alpha = 0.14f),
    val cardShadow: Color = Color.Transparent,
    val destructive: Color = Color(0xFFFF8A80),
    /** The one signal colour. It only ever means "on" or "playing": the lit dots of the
     *  playing clip, the ring round the play button, and likes, reposts, zaps and saves once tapped. */
    val signal: Color = Color(0xFFFF6A1A),
    /** Text on a button filled with the signal colour (Post). */
    val onSignal: Color = Color.White,
    /** The playing card is a solid graphite slab. */
    val playingSlabTop: Color = Color(0xFF1C1C1F),
    val playingSlabBottom: Color = Color(0xFF111113),
    /** The black screen inside the playing card, and its unlit dots. */
    val screen: Color = Color(0xFF050505),
    val dotOff: Color = Color(0xFF1B1B1B),
    val dotQuiet: Color = Color(0xFF5C5C58),
    /** The cassette: the metal frame, the shell inside it, the inset panels and the raised keys. */
    val frameLight: Color = Color(0xFF6A6A6F),
    val frameMid: Color = Color(0xFF2A2A2D),
    val frameDark: Color = Color(0xFF141416),
    val shellTop: Color = Color(0xFF29292C),
    val shellBottom: Color = Color(0xFF141416),
    val panelTop: Color = Color(0xFF1B1B1E),
    val panelBottom: Color = Color(0xFF0F0F11),
    val keyTop: Color = Color(0xFF2B2B2F),
    val keyBottom: Color = Color(0xFF151517),
    val isLight: Boolean = false
) {
    fun withAccent(accent: Color, on: Color) = copy(
        accent = accent,
        onAccent = on,
        playingRim = accent.copy(alpha = 0.45f),
        glassSelected = accent.copy(alpha = 0.2f)
    )

    companion object {
        val Dark = MPPalette()
        val Light = MPPalette(
            background = Color(0xFFF2F2F4),
            cardTop = Color.White,
            cardBottom = Color(0xFFF7F7F9),
            playingCardTop = Color.White,
            playingCardBottom = Color(0xFFF2F2F5),
            rim = Color.Black.copy(alpha = 0.07f),
            playingRim = Color.Black.copy(alpha = 0.12f),
            highlight = Color.White,
            text = Color(0xFF2A2A2E),
            hiText = Color(0xFF16161A),
            frameLight = Color.White,
            frameMid = Color(0xFFC9C9D0),
            frameDark = Color(0xFFA9A9B2),
            shellTop = Color(0xFFF6F6F9),
            shellBottom = Color(0xFFDEDEE4),
            panelTop = Color.White,
            panelBottom = Color(0xFFECECF1),
            keyTop = Color.White,
            keyBottom = Color(0xFFE6E6EB),
            signal = Color(0xFFE85A0C),
            playingSlabTop = Color.White,
            playingSlabBottom = Color(0xFFF1F1F4),
            secondaryText = Color(0xFF6C6C70),
            icon = Color(0xFF3A3A3C),
            accent = Color(0xFF111113),
            onAccent = Color.White,
            idleButton = Color.Black.copy(alpha = 0.12f),
            wave = Color.Black.copy(alpha = 0.22f),
            avatarFill = Color(0xFFE5E5EA),
            avatarText = Color(0xFF8E8E93),
            glassFill = Color.White.copy(alpha = 0.78f),
            glassSelected = Color.Black.copy(alpha = 0.07f),
            cardShadow = Color.Black.copy(alpha = 0.20f),
            destructive = Color(0xFFC62828),
            isLight = true
        )
    }
}

val LocalMPPalette = staticCompositionLocalOf { MPPalette.Dark }

/** The recording red. */
val MPRecordRed = Color(0xFFE5483D)

object MPFont {
    val cardTitle = TextStyle(fontSize = 16.5.sp, fontWeight = FontWeight.Medium)
    val listenTitle = TextStyle(fontSize = 14.5.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.1).sp)
    val meta = TextStyle(fontSize = 13.5.sp)
    /** For times and counts: digits keep the same width, so nothing jumps. */
    val metaDigits = TextStyle(fontSize = 13.5.sp, fontFeatureSettings = "tnum")
    val count = TextStyle(fontSize = 13.sp, fontFeatureSettings = "tnum")
    val pill = TextStyle(fontSize = 15.sp)
    val tab = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium)
    val section = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.5.sp)
    /** Numbers and small labels on the dot screen, in mono like a device readout. */
    val readout = TextStyle(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
}

/** Small things the design keeps on this phone (theme, heard clips, last feeds, language). */
object MPStore {
    lateinit var prefs: SharedPreferences
        private set

    /** The theme the theme button picks, shared by every screen. */
    var style by mutableStateOf(MPStyle.Dark)
        private set

    var isTestBuild = false
        private set

    fun init(context: Context) {
        prefs = context.getSharedPreferences("mp2", Context.MODE_PRIVATE)
        style = MPStyle.entries.firstOrNull { it.name == prefs.getString("style", null) } ?: MPStyle.Dark
        isTestBuild = context.resources.getBoolean(net.minipod.android.R.bool.minipod2_test_build)
        backedUp = ids("keyCopied").toSet()
    }

    fun pickStyle(picked: MPStyle) {
        style = picked
        prefs.edit().putString("style", style.name).apply()
    }

    /** Whether this account's key was copied or backed up from this phone. */
    var backedUp by mutableStateOf(setOf<String>())
        private set

    fun markBackedUp(npub: String) {
        backedUp = backedUp + npub
        saveIds("keyCopied", backedUp)
    }

    /** Heard clips, last feeds and notification read state: gone with the account. */
    fun clearActivity() {
        val keep = setOf("style", "language")
        prefs.edit().apply { prefs.all.keys.filter { it !in keep }.forEach { remove(it) } }.apply()
        backedUp = emptySet()
    }

    fun ids(key: String): List<String> =
        prefs.getString(key, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    fun saveIds(key: String, ids: Collection<String>) {
        prefs.edit().putString(key, ids.joinToString("\n")).apply()
    }
}
