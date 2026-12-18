package net.minipod.android.presentation.components

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Mirrors iOS `Haptics` utility — light/medium/heavy/selection feedback.
 */
class Haptics(private val context: Context) {

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    fun light()     = vibrate(20, amplitude = 60)
    fun medium()    = vibrate(30, amplitude = 110)
    fun heavy()     = vibrate(45, amplitude = 200)
    fun selection() = vibrate(15, amplitude = 50)
    fun success()   = vibratePattern(longArrayOf(0, 25, 50, 25))
    fun error()     = vibratePattern(longArrayOf(0, 40, 60, 40, 60, 40))

    private fun vibrate(durationMs: Long, amplitude: Int) {
        val v = vibrator ?: return
        // Permission may be denied at runtime (user revoke, work-profile policy, emulator
        // without permission). Haptics are non-essential — never let them crash the app.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(durationMs)
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun vibratePattern(pattern: LongArray) {
        val v = vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(pattern, -1)
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }
}

@Composable
fun rememberHaptics(): Haptics {
    val context = LocalContext.current
    return remember(context) { Haptics(context.applicationContext) }
}
