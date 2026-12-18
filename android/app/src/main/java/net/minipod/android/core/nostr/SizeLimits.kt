package net.minipod.android.core.nostr

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyStore
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// Servers are untrusted, and OkHttp has no size limit of its own: one endless message or file from
// a stranger's server would fill the memory and close the app. (iPhones limit this themselves.)

/** The whole body, or an error once it's more than [limit] bytes. */
fun ResponseBody.bytesUpTo(limit: Long): ByteArray = byteStream().use { input ->
    val said = contentLength()
    if (said > limit) throw IOException("The file is too big")
    // Read straight into one array when the size is known, so a large file isn't held twice.
    if (said > 0) {
        val out = ByteArray(said.toInt())
        var at = 0
        while (at < out.size) {
            val n = input.read(out, at, out.size - at)
            if (n < 0) throw IOException("The file ended early")
            at += n
        }
        if (input.read() >= 0) throw IOException("The file is longer than the server said")
        return@use out
    }
    val out = ByteArrayOutputStream()
    input.copyUpTo(limit, out)
    out.toByteArray()
}

/** A short text answer, such as JSON from an address in someone's profile. */
fun ResponseBody.textUpTo(limit: Long = 1024 * 1024): String = String(bytesUpTo(limit), Charsets.UTF_8)

fun InputStream.copyUpTo(limit: Long, out: OutputStream) {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) return
        total += n
        if (total > limit) throw IOException("The file is too big")
        out.write(buffer, 0, n)
    }
}

/**
 * Cuts off a web socket whose server sends one message of more than [LARGEST] bytes. OkHttp collects
 * a message in memory and only then hands it over, so the limit has to sit where the bytes come in:
 * on the decrypted socket. OkHttp reads a web socket and hands over its messages on one thread, so a
 * count per thread is the size of the message being collected.
 */
object MessageLimit {
    const val LARGEST = 8L * 1024 * 1024

    private val received = ThreadLocal<LongArray>()

    /** Call first thing in onOpen and every onMessage: what comes next belongs to another message. */
    fun messageDone() { received.get()?.set(0, 0L) }

    private fun count(n: Int) {
        val total = received.get() ?: LongArray(1).also { received.set(it) }
        total[0] += n.toLong()
        if (total[0] > LARGEST) { total[0] = 0; throw IOException("The server sent a message that is too big") }
    }

    @Volatile private var made: Pair<OkHttpClient, OkHttpClient>? = null

    /** [client] for web sockets, with the limit. */
    fun socketClient(client: OkHttpClient): OkHttpClient = synchronized(this) {
        made?.takeIf { it.first === client }?.second ?: apply(client).also { made = client to it }
    }

    private fun apply(client: OkHttpClient): OkHttpClient {
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return client.newBuilder()
            // Sockets opened by the plain client have no limit, so none are shared with it.
            .connectionPool(okhttp3.ConnectionPool())
            .sslSocketFactory(LimitedSocketFactory(tls.socketFactory), trust)
            // Compression is off: a small compressed message can unpack to gigabytes.
            .addInterceptor(Interceptor { chain ->
                val answer = chain.proceed(chain.request().newBuilder().removeHeader(EXTENSIONS).build())
                // A server may not use what wasn't asked for; this only makes OkHttp not go along with it.
                answer.newBuilder().removeHeader(EXTENSIONS).build()
            })
            .build()
    }
    private const val EXTENSIONS = "Sec-WebSocket-Extensions"

    private class LimitedSocketFactory(private val real: SSLSocketFactory) : SSLSocketFactory() {
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            messageDone()   // the thread may have read another socket before
            val socket = real.createSocket(s, host, port, autoClose) as SSLSocket
            // Servers with several names on one address need to hear which one is meant.
            if (host.any { it.isLetter() } && ':' !in host) runCatching {
                socket.sslParameters = socket.sslParameters.apply { serverNames = listOf(SNIHostName(host)) }
            }
            return LimitedSocket(socket)
        }
        override fun getDefaultCipherSuites(): Array<String> = real.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites
        // OkHttp only ever puts TLS on a socket it has already connected.
        override fun createSocket(host: String, port: Int): Socket = throw IOException("Not used")
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw IOException("Not used")
        override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException("Not used")
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = throw IOException("Not used")
    }

    private class LimitedStream(real: InputStream) : FilterInputStream(real) {
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }
    }

    /** The real TLS socket; only what is read from it is counted. */
    private class LimitedSocket(private val real: SSLSocket) : SSLSocket() {
        private val input by lazy { LimitedStream(real.inputStream) }
        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = real.outputStream
        override fun startHandshake() = real.startHandshake()
        override fun getSession(): SSLSession = real.session
        override fun getHandshakeSession(): SSLSession? = real.handshakeSession
        override fun getSSLParameters(): SSLParameters = real.sslParameters
        override fun setSSLParameters(p: SSLParameters) { real.sslParameters = p }
        override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites
        override fun getEnabledCipherSuites(): Array<String> = real.enabledCipherSuites
        override fun setEnabledCipherSuites(s: Array<String>) { real.enabledCipherSuites = s }
        override fun getSupportedProtocols(): Array<String> = real.supportedProtocols
        override fun getEnabledProtocols(): Array<String> = real.enabledProtocols
        override fun setEnabledProtocols(p: Array<String>) { real.enabledProtocols = p }
        override fun addHandshakeCompletedListener(l: HandshakeCompletedListener) = real.addHandshakeCompletedListener(l)
        override fun removeHandshakeCompletedListener(l: HandshakeCompletedListener) = real.removeHandshakeCompletedListener(l)
        override fun setUseClientMode(on: Boolean) { real.useClientMode = on }
        override fun getUseClientMode(): Boolean = real.useClientMode
        override fun setNeedClientAuth(on: Boolean) { real.needClientAuth = on }
        override fun getNeedClientAuth(): Boolean = real.needClientAuth
        override fun setWantClientAuth(on: Boolean) { real.wantClientAuth = on }
        override fun getWantClientAuth(): Boolean = real.wantClientAuth
        override fun setEnableSessionCreation(on: Boolean) { real.enableSessionCreation = on }
        override fun getEnableSessionCreation(): Boolean = real.enableSessionCreation
        override fun connect(a: SocketAddress?) = real.connect(a)
        override fun connect(a: SocketAddress?, timeout: Int) = real.connect(a, timeout)
        override fun close() = real.close()
        override fun isClosed(): Boolean = real.isClosed
        override fun isConnected(): Boolean = real.isConnected
        override fun isBound(): Boolean = real.isBound
        override fun isInputShutdown(): Boolean = real.isInputShutdown
        override fun isOutputShutdown(): Boolean = real.isOutputShutdown
        override fun setSoTimeout(ms: Int) { real.soTimeout = ms }
        override fun getSoTimeout(): Int = real.soTimeout
        override fun setTcpNoDelay(on: Boolean) { real.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = real.tcpNoDelay
        override fun setKeepAlive(on: Boolean) { real.keepAlive = on }
        override fun getKeepAlive(): Boolean = real.keepAlive
        override fun getInetAddress(): InetAddress? = real.inetAddress
        override fun getLocalAddress(): InetAddress? = real.localAddress
        override fun getPort(): Int = real.port
        override fun getLocalPort(): Int = real.localPort
        override fun getRemoteSocketAddress(): SocketAddress? = real.remoteSocketAddress
        override fun getLocalSocketAddress(): SocketAddress? = real.localSocketAddress
        override fun toString(): String = real.toString()
    }
}
