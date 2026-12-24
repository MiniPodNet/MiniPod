package net.minipod.android

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastStore
import net.minipod.android.presentation.settings.SettingsViewModel
import net.minipod.android.ui.theme.MiniPodTheme
import org.koin.androidx.compose.koinViewModel

class MainActivity : FragmentActivity() {
    override fun onStart() {
        super.onStart()
        net.minipod.android.core.auth.BiometricGate.current = java.lang.ref.WeakReference(this)
        setInBackground(false)
        // Sockets to the wallet and remote signer are often closed while the app is in the
        // background, so bring them back when the user returns.
        org.koin.java.KoinJavaComponent.get<net.minipod.android.core.nostr.NWCManager>(
            net.minipod.android.core.nostr.NWCManager::class.java
        ).reconnectIfNeeded()
        org.koin.java.KoinJavaComponent.get<net.minipod.android.core.auth.KeyManager>(
            net.minipod.android.core.auth.KeyManager::class.java
        ).reconnectSignerIfNeeded()
    }

    override fun onStop() {
        super.onStop()
        setInBackground(true)
    }

    private fun setInBackground(value: Boolean) {
        org.koin.java.KoinJavaComponent.get<net.minipod.android.core.nostr.RelayPool>(
            net.minipod.android.core.nostr.RelayPool::class.java
        ).setInBackground(value)
        org.koin.java.KoinJavaComponent.get<net.minipod.android.core.nostr.NWCManager>(
            net.minipod.android.core.nostr.NWCManager::class.java
        ).inBackground = value
    }

    private val signerPrompt = net.minipod.android.core.auth.SignerPrompt(this)

    override fun onDestroy() {
        signerPrompt.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        openPrivateIfAsked(intent)
    }

    /** A tapped notification opens Chats; a minipod.net link opens its clip or person. */
    private fun openPrivateIfAsked(intent: android.content.Intent?) {
        // Test builds only (never in the store): use a link server on the developer's Mac.
        if (packageName.endsWith(".preview")) intent?.getStringExtra("mpLinkServer")?.let { net.minipod.android.core.ShortLinks.server = "$it/api/links" }
        if (intent?.action == android.content.Intent.ACTION_VIEW) {
            net.minipod.android.core.nostr.AppLink.parse(intent.data)?.let { net.minipod.android.core.nostr.AppLink.pending.value = it }
            // Handled once: turning the phone doesn't open it again.
            intent.data = null
        }
        if (intent?.getBooleanExtra(net.minipod.android.core.push.PushNotifications.EXTRA_OPEN_PRIVATE, false) == true) {
            net.minipod.android.core.push.PushNotifications.openAccount = intent.getStringExtra(net.minipod.android.core.push.PushNotifications.EXTRA_ACCOUNT)
            net.minipod.android.core.push.PushNotifications.openPrivate.value = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        net.minipod.android.core.auth.SignerPrompt.current = signerPrompt
        net.minipod.android.core.ShortLinks.prefs = getSharedPreferences("minipod.shortLinks", MODE_PRIVATE)
        openPrivateIfAsked(intent)
        net.minipod.android.core.InstallInvite.check(
            this,
            signedIn = org.koin.java.KoinJavaComponent.get<net.minipod.android.core.auth.KeyManager>(
                net.minipod.android.core.auth.KeyManager::class.java
            ).isLoggedIn.value
        )
        enableEdgeToEdge()
        setContent {
            val settingsVM: SettingsViewModel = koinViewModel()
            val settings by settingsVM.uiState.collectAsState()
            val toastStore = remember { ToastStore() }

            MiniPodTheme(theme = settings.theme, colorMode = settings.colorMode) {
                CompositionLocalProvider(LocalToastStore provides toastStore) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        net.minipod.android.presentation.mp.MPApp(settingsVM)
                    }
                }
            }
        }
    }
}
