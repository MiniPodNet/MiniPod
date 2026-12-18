package net.minipod.android

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.DefaultRelays
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.di.appModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.java.KoinJavaComponent.getKoin
import timber.log.Timber

class MiniPodApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // Before anything connects: with Tor on, nothing may go out directly first.
        net.minipod.android.core.network.TorProxy.apply(this)
        // Logs can contain addresses of what the user listens to, so only debug builds log.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) Timber.plant(Timber.DebugTree())
        net.minipod.android.presentation.mp.MPStore.init(this)
        startKoin {
            androidContext(this@MiniPodApp)
            modules(appModule)
        }
        net.minipod.android.core.push.PushNotifications.init(this, net.minipod.android.presentation.mp.MPStore.prefs)
        net.minipod.android.core.audio.VoiceNoteText.init(net.minipod.android.presentation.mp.MPStore.prefs)
        // Connect relays immediately so the public feed loads without login
        // Until the screen shows, this counts as the background: an alert can start the app without it.
        getKoin().get<RelayPool>().setInBackground(true)
        appScope.launch {
            getKoin().get<RelayPool>().connect(DefaultRelays.urls)
        }
    }
}
