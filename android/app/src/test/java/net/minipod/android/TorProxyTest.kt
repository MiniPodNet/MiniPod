package net.minipod.android

import kotlinx.coroutines.runBlocking
import net.minipod.android.core.network.TorProxy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TorProxyTest {
    @After fun off() = TorProxy.set(false)

    /** A stand-in for Orbot: reads one SOCKS5 request, remembers the host asked for, refuses it. */
    private fun fakeTor(server: ServerSocket, asked: MutableList<String>) = thread(isDaemon = true) {
        runCatching {
            server.accept().use { s ->
                val i = s.getInputStream(); val o = s.getOutputStream()
                i.read(); val n = i.read(); repeat(n) { i.read() }          // greeting
                o.write(byteArrayOf(5, 0)); o.flush()                         // no auth
                i.read(); i.read(); i.read(); val type = i.read()             // VER CMD RSV ATYP
                if (type == 3) { val len = i.read(); asked += String(ByteArray(len) { i.read().toByte() }) }
                else asked += "address type $type"
                o.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush() // refused
            }
        }
    }

    @Test fun connectionsGoThroughTorAndNamesAreLookedUpThere() {
        val server = runCatching { ServerSocket(TorProxy.PORT, 1, java.net.InetAddress.getByName(TorProxy.HOST)) }.getOrNull()
            ?: return // port taken on this machine: can't stand in for Orbot
        server.use {
            val asked = mutableListOf<String>()
            fakeTor(server, asked)
            TorProxy.set(true)
            val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
            runCatching { client.newCall(Request.Builder().url("https://relay.example.invalid/").build()).execute().close() }
            Thread.sleep(200)
            // The name reached Tor as a name: nothing was looked up on the phone's own connection.
            assertEquals(listOf("relay.example.invalid"), asked)
        }
    }

    @Test fun withTorOnButOrbotStoppedNothingGoesDirect() {
        if (runBlocking { TorProxy.orbotRunning() }) return
        TorProxy.set(true)
        val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
        val result = runCatching { client.newCall(Request.Builder().url("http://127.0.0.2:9/").build()).execute().close() }
        assertTrue(result.isFailure)
        assertTrue(java.net.ProxySelector.getDefault().select(java.net.URI("https://relay.damus.io")).first().type() == java.net.Proxy.Type.SOCKS)
    }
}
