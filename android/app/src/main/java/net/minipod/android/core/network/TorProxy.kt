package net.minipod.android.core.network

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI

/**
 * "Connect through Tor": every connection MiniPod makes itself (relays, media, pictures, Ask, the
 * notification sign-up) goes through Orbot's SOCKS port, so relays and media servers see a Tor exit
 * instead of the phone's IP address. Host names are looked up through Tor too.
 *
 * It fails closed: if Orbot stops, connections fail instead of quietly going direct.
 *
 * Group chats (MarmotKit) open their own connections and can't use a proxy yet, so they're paused
 * while this is on. Google's notification service isn't covered either (Android runs it).
 */
object TorProxy {
    private const val KEY = "minipod.network.tor"
    const val HOST = "127.0.0.1"
    const val PORT = 9050

    @Volatile var isOn = false
        private set

    private val tor = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(HOST, PORT))
    private var original: ProxySelector? = null

    private object ThroughTor : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host?.lowercase() ?: return listOf(tor)
            // Orbot itself, and only it, is reached directly.
            return if (host == "localhost" || host == "127.0.0.1" || host == "::1") listOf(Proxy.NO_PROXY) else listOf(tor)
        }
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
    }

    /** At app start, before anything connects. */
    fun apply(context: Context) = set(context.getSharedPreferences("minipod_network", Context.MODE_PRIVATE).getBoolean(KEY, false))

    fun save(context: Context, on: Boolean) {
        context.getSharedPreferences("minipod_network", Context.MODE_PRIVATE).edit().putBoolean(KEY, on).commit()
        set(on)
    }

    @Synchronized internal fun set(on: Boolean) {
        if (original == null) original = ProxySelector.getDefault()
        ProxySelector.setDefault(if (on) ThroughTor else original)
        isOn = on
    }

    /** Whether Orbot is running and taking connections. */
    suspend fun orbotRunning(): Boolean = withContext(Dispatchers.IO) {
        runCatching { Socket().use { it.connect(InetSocketAddress(HOST, PORT), 1500) }; true }.getOrDefault(false)
    }
}
