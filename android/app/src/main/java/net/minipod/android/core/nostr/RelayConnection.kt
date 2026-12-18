package net.minipod.android.core.nostr

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber

interface RelayConnectionListener {
    /** Whether this subscription wants the (not yet verified) event at all. */
    fun wants(subscriptionId: String, event: NostrEvent): Boolean = true
    fun onConnected(relay: RelayConnection)
    fun onDisconnected(relay: RelayConnection, error: Throwable?)
    fun onEvent(relay: RelayConnection, subscriptionId: String, event: NostrEvent)
    fun onEose(relay: RelayConnection, subscriptionId: String)
    /** The relay won't answer this request. By default the same as having nothing more to send. */
    fun onRefused(relay: RelayConnection, subscriptionId: String) = onEose(relay, subscriptionId)
    fun onOk(relay: RelayConnection, eventId: String, accepted: Boolean, message: String) {}
}

class RelayConnection(
    val url: String,
    private val client: OkHttpClient,
    private val gson: Gson,
    // Pool-wide cache so an event already verified via another relay skips the Schnorr check.
    private val verifiedIds: EventVerificationCache? = null
) {
    var listener: RelayConnectionListener? = null
    var isConnected: Boolean = false
        private set
    var isConnecting: Boolean = false
        private set

    private var webSocket: WebSocket? = null
    private var connectTimeoutJob: Job? = null
    private var isManualDisconnect = false
    private var didReportDisconnect = false
    private var consecutiveFailures = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val reconnectDelay: Long
        get() {
            val base = 5_000L
            val cap = 60_000L
            // Clamp the shift so a long outage can't overflow the Long exponent.
            val backoff = minOf(base * (1L shl minOf(consecutiveFailures, 10)), cap)
            // Full jitter: spread reconnects across [backoff/2, backoff] so a relay restart
            // doesn't trigger synchronized reconnect waves (thundering herd) from all clients.
            return backoff / 2 + (Math.random() * (backoff / 2)).toLong()
        }

    fun connect() {
        isManualDisconnect = false
        didReportDisconnect = false
        if (isConnected || isConnecting) return
        isConnecting = true
        stopConnectTimeout()

        Timber.d("[Relay:$url] connecting (attempt ${consecutiveFailures + 1})")

        val request = Request.Builder().url(url).build()
        val socket = MessageLimit.socketClient(client).newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                MessageLimit.messageDone()
                if (ws !== webSocket) return
                stopConnectTimeout()
                isConnecting = false
                isConnected = true
                consecutiveFailures = 0
                Timber.i("[Relay:$url] connected ✓")
                listener?.onConnected(this@RelayConnection)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                MessageLimit.messageDone()
                if (ws !== webSocket) return
                handleMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: okio.ByteString) = MessageLimit.messageDone()

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                // The server is done, and sends nothing more. OkHttp only tells this; the app must close too.
                ws.close(1000, null)
                if (ws === webSocket) reportDisconnect(null)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                Timber.e("[Relay:$url] failure: ${t.message}")
                reportDisconnect(t)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                Timber.d("[Relay:$url] closed: code=$code")
                reportDisconnect(null)
            }
        })
        webSocket = socket
        startConnectTimeout(socket)
    }

    fun disconnect() {
        isManualDisconnect = true
        didReportDisconnect = true
        isConnecting = false
        isConnected = false
        stopConnectTimeout()
        webSocket?.close(1000, "Normal closure")
        webSocket = null
    }

    fun sendREQ(id: String, filters: List<NostrFilter>) {
        if (!isConnected) return
        val parts = mutableListOf("\"REQ\"", "\"$id\"")
        filters.forEach { filter ->
            parts.add(gson.toJson(filter))
        }
        send("[${parts.joinToString(",")}]")
    }

    fun sendCLOSE(subscriptionId: String) {
        if (!isConnected) return
        send("[\"CLOSE\",\"$subscriptionId\"]")
    }

    /** NIP-42: called with the relay's challenge. Only set by code that can answer it. */
    @Volatile
    var onAuthChallenge: ((String) -> Unit)? = null

    /** NIP-42: sends a signed kind 22242 event answering the relay's challenge. */
    fun sendAUTH(event: NostrEvent) {
        if (!isConnected) return
        send("[\"AUTH\",${gson.toJson(event)}]")
    }

    fun sendEVENT(event: NostrEvent) {
        if (!isConnected) return
        send("[\"EVENT\",${gson.toJson(event)}]")
    }

    private fun send(text: String) {
        webSocket?.send(text) ?: Timber.w("[Relay:$url] send on null socket")
    }

    private fun handleMessage(text: String) {
        try {
            val array = JsonParser.parseString(text) as? JsonArray ?: return
            val type = array[0]?.asString ?: return

            when (type) {
                "EVENT" -> {
                    val subId = array[1]?.asString ?: return
                    val eventObj = array[2]?.asJsonObject ?: return
                    val event = gson.fromJson(eventObj, NostrEvent::class.java)

                    // Events the asker doesn't want are dropped before the signature check, the
                    // expensive part: a Global scan reads 500 notes to find a few with audio.
                    if (listener?.wants(subId, event) == false) return
                    // Relays are untrusted: drop events whose id/signature don't check out.
                    if (!event.isValid(verifiedIds)) {
                        Timber.w("[Relay:$url] dropped event with invalid id/signature (kind ${event.kind})")
                        return
                    }
                    // Reject events timestamped too far in the future (15 min clock-skew
                    // tolerance) so forged events can't pin to the top of time-sorted feeds.
                    val nowSec = System.currentTimeMillis() / 1000L
                    if (event.created_at > nowSec + 900) {
                        Timber.w("[Relay:$url] dropped event with future timestamp (kind ${event.kind})")
                        return
                    }

                    listener?.onEvent(this, subId, event)
                }
                "EOSE" -> {
                    val subId = array[1]?.asString ?: return
                    listener?.onEose(this, subId)
                }
                "CLOSED" -> {
                    // NIP-01: the relay refuses to serve this subscription (e.g. snort
                    // rejecting NIP-50 search). Treat it as end-of-stream so the relay
                    // counts toward the query's EOSE quorum instead of stalling it.
                    val subId = array[1]?.asString ?: return
                    val reason = if (array.size() > 2) array[2]?.asString else null
                    Timber.w("[Relay:$url] CLOSED $subId: $reason")
                    listener?.onRefused(this, subId)
                }
                "AUTH" -> {
                    // NIP-42: the relay asks us to prove who we are before it accepts some messages.
                    val challenge = if (array.size() > 1) array[1]?.asString else null
                    if (challenge != null) onAuthChallenge?.invoke(challenge)
                }
                "NOTICE" -> {
                    Timber.w("[Relay:$url] NOTICE: ${array[1]?.asString}")
                }
                "OK" -> {
                    val eventId = array[1]?.asString ?: return
                    val accepted = array[2]?.asBoolean ?: false
                    val message = if (array.size() > 3) array[3]?.asString.orEmpty() else ""
                    if (!accepted) Timber.w("[Relay:$url] OK rejected: $message")
                    listener?.onOk(this, eventId, accepted, message)
                }
            }
        } catch (e: Exception) {
            Timber.e("[Relay:$url] parse error: ${e.message}")
        }
    }

    private fun startConnectTimeout(socket: WebSocket) {
        stopConnectTimeout()
        connectTimeoutJob = scope.launch {
            delay(12_000)
            if (
                socket === webSocket &&
                isConnecting &&
                !isConnected &&
                !isManualDisconnect
            ) {
                Timber.w("[Relay:$url] connect timeout")
                socket.cancel()
                reportDisconnect(Exception("Connect timeout"))
            }
        }
    }

    private fun stopConnectTimeout() {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
    }

    private fun reportDisconnect(error: Throwable?) {
        if (isManualDisconnect) return
        if (didReportDisconnect) return
        didReportDisconnect = true
        stopConnectTimeout()
        isConnecting = false
        isConnected = false
        webSocket = null
        consecutiveFailures++
        listener?.onDisconnected(this, error)
    }

    fun destroy() {
        scope.cancel()
        disconnect()
    }
}
