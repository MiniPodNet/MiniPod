package net.minipod.android.core.auth

import android.app.KeyguardManager
import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

/**
 * Requires the device owner to authenticate (biometrics, falling back to device PIN/pattern/
 * password) before a sensitive action such as revealing the private key or spending funds.
 * Mirrors the iOS `BiometricGate`. With no screen lock at all, the owner is told and asked, like other
 * private chat apps do, rather than locked out of their own key. Anything else that stops the check
 * (no screen to show it on, locked out, not available) is a no.
 */
object BiometricGate {

    /** The screen in front, for checks started away from one (payments). Set by MainActivity. */
    @Volatile var current: WeakReference<FragmentActivity>? = null

    /** Suspends until the owner is checked; false when they cancel or it can't be done. */
    suspend fun check(title: String, subtitle: String): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { done ->
            authenticate(current?.get(), title, subtitle, onFailure = { if (done.isActive) done.resume(false) }) {
                if (done.isActive) done.resume(true)
            }
        }
    }

    private const val ALLOWED =
        BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

    fun authenticate(
        activity: FragmentActivity?,
        title: String,
        subtitle: String,
        onFailure: () -> Unit = {},
        onSuccess: () -> Unit
    ) {
        if (activity == null || activity.isFinishing) {
            onFailure()
            return
        }

        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isDeviceSecure == false) {
            // No screen lock at all: say so, and let the owner decide.
            android.app.AlertDialog.Builder(activity)
                .setTitle("This phone has no screen lock")
                .setMessage("Anyone holding it can do this: ${subtitle.replaceFirstChar { it.lowercase() }}. Set a screen lock in Settings to protect it. Continue anyway?")
                .setNegativeButton("Cancel") { _, _ -> onFailure() }
                .setPositiveButton("Continue") { _, _ -> onSuccess() }
                .setOnCancelListener { onFailure() }
                .show()
            return
        }
        val manager = BiometricManager.from(activity)
        if (manager.canAuthenticate(ALLOWED) != BiometricManager.BIOMETRIC_SUCCESS) {
            onFailure()
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailure()
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(ALLOWED)
            .build()

        prompt.authenticate(info)
    }
}
