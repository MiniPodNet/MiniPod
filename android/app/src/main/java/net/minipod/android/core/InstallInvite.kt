package net.minipod.android.core

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import net.minipod.android.core.nostr.AppLink
import timber.log.Timber

/**
 * The invite someone tapped before they had MiniPod. The invite page adds it to the Play Store link
 * and the store keeps it with the install, so the first open goes straight to whoever invited them.
 * Asked once, kept on the phone. Phones without Google Play simply have no answer.
 */
object InstallInvite {
    private const val ASKED = "askedInstallInvite"

    fun check(context: Context, signedIn: Boolean) {
        val prefs = context.getSharedPreferences("mp2", Context.MODE_PRIVATE)
        if (prefs.getBoolean(ASKED, false)) return
        // Someone already signed in has nothing to join.
        if (signedIn) { prefs.edit().putBoolean(ASKED, true).apply(); return }
        val client = runCatching { InstallReferrerClient.newBuilder(context.applicationContext).build() }.getOrNull() ?: return
        runCatching {
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(code: Int) {
                    if (code == InstallReferrerClient.InstallReferrerResponse.OK) {
                        val invite = runCatching { AppLink.fromReferrer(client.installReferrer.installReferrer) }.getOrNull()
                        // A link tapped just now wins.
                        if (invite != null) AppLink.pending.compareAndSet(null, invite)
                    }
                    // Out of reach for a moment: ask again next time. Anything else is final.
                    if (code != InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE) prefs.edit().putBoolean(ASKED, true).apply()
                    runCatching { client.endConnection() }
                }
                override fun onInstallReferrerServiceDisconnected() {}
            })
        }.onFailure { Timber.d("No Play Store to ask about the install") }
    }
}
