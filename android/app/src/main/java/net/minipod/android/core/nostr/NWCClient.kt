package net.minipod.android.core.nostr

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import net.minipod.android.core.nostr.nips.Nip04
import net.minipod.android.core.nostr.nips.Nip19
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import timber.log.Timber
import java.math.BigInteger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Implements NIP-47 Nostr Wallet Connect.
 *
 * One persistent WebSocket to the wallet's relay; all requests are NIP-04
 * encrypted kind-23194 events; responses arrive as kind-23195 events.
 *
 * Mirrors iOS `NWCClient.swift` — methods exposed: [getBalance], [payInvoice],
 * [makeInvoice]. Caller is responsible for serialising calls; the client itself
 * just multiplexes on request id.
 */
class NWCClient(
    uri: String,
    private val httpClient: OkHttpClient,
    private val gson: Gson
) {
    sealed class Error(msg: String) : Exception(msg) {
        object InvalidUri    : Error("Invalid nostr+walletconnect:// URI")
        object NotConnected  : Error("Wallet not connected")
        object Timeout       : Error("Wallet request timed out")
        class Wallet(message: String) : Error("Wallet error: $message")
    }

    val walletPubkeyHex: String
    val relayUrl: String
    val clientPubkeyHex: String
    private val clientPrivkey: ByteArray

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ws: WebSocket? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<NwcResponse>>()
    private val signer: LocalEventSigner

    init {
        if (!uri.startsWith("nostr+walletconnect://")) throw Error.InvalidUri
        val stripped = uri.removePrefix("nostr+walletconnect://")
        val qIdx = stripped.indexOf('?').takeIf { it > 0 } ?: throw Error.InvalidUri

        walletPubkeyHex = stripped.substring(0, qIdx)
        if (walletPubkeyHex.length != 64) throw Error.InvalidUri

        // Manual query parsing because relay URLs are percent-encoded and may themselves contain '?'
        val query = stripped.substring(qIdx + 1)
        var relay: String? = null
        var secret: String? = null
        for (item in query.split("&")) {
            val eq = item.indexOf('=').takeIf { it > 0 } ?: continue
            val key = item.substring(0, eq)
            val raw = item.substring(eq + 1)
            val value = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            when (key) {
                "relay" -> relay = value
                "secret" -> secret = value
            }
        }
        val relayStr = relay?.takeIf { it.isNotEmpty() } ?: throw Error.InvalidUri
        if (!RelayURLValidator.isAllowed(relayStr)) throw Error.InvalidUri
        relayUrl = relayStr
        val secretStr = secret?.takeIf { it.length == 64 } ?: throw Error.InvalidUri

        clientPrivkey = Nip19.hexToBytes(secretStr)
        clientPubkeyHex = Nip19.bytesToHex(deriveXonlyPubkey(clientPrivkey))
        signer = LocalEventSigner(clientPrivkey, clientPubkeyHex)
    }

    fun connect() {
        if (ws != null) return
        val request = Request.Builder().url(relayUrl).build()
        val subId = "nwc-${UUID.randomUUID().toString().take(8)}"
        ws = MessageLimit.socketClient(httpClient).newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                MessageLimit.messageDone()
                _isConnected.value = true
                // REQ for our kind-23195 responses tagged to us, no historical events
                val reqJson = """["REQ","$subId",{"kinds":[23195],"authors":["$walletPubkeyHex"],"#p":["$clientPubkeyHex"],"limit":0}]"""
                webSocket.send(reqJson)
                Timber.i("NWCClient connected → $relayUrl")
            }
            override fun onMessage(webSocket: WebSocket, text: String) { MessageLimit.messageDone(); handleMessage(text) }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = MessageLimit.messageDone()
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // The server is done, and sends nothing more. OkHttp only tells this; the app must close too.
                webSocket.close(1000, null)
                if (webSocket === ws) handleSocketDown("closing: $code")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketDown("closed: $code $reason")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Timber.w(t, "NWCClient failure")
                handleSocketDown(t.message ?: "connection lost")
            }
        })
    }

    /**
     * Common cleanup when the WebSocket goes down (close or failure). Without
     * this, subsequent requests would queue against a dead socket and hang
     * until their per-request timeout fires.
     */
    private fun handleSocketDown(reason: String) {
        if (ws == null && !_isConnected.value && pending.isEmpty()) return
        ws = null
        _isConnected.value = false
        val drained = pending.values.toList()
        pending.clear()
        for (def in drained) def.completeExceptionally(Error.NotConnected)
        Timber.i("NWCClient socket down: $reason")
    }

    fun disconnect() {
        ws?.close(1000, null)
        ws = null
        _isConnected.value = false
        // Resolve any in-flight requests as not-connected so callers don't hang.
        for (def in pending.values) def.completeExceptionally(Error.NotConnected)
        pending.clear()
        // Best-effort zero of secret bytes.
        clientPrivkey.fill(0)
    }

    /** Wallet balance in **sats** (NIP-47 returns millisats; we divide here so callers get sats). */
    suspend fun getBalance(): Long {
        val id = UUID.randomUUID().toString()
        val body = encodeRequest(id, "get_balance", emptyMap<String, Any>())
        return runRequest(id, body, timeoutMs = 30_000).result?.balance?.let { it / 1000L } ?: 0L
    }

    /** Pay a BOLT-11 invoice. Returns the preimage on success. */
    suspend fun payInvoice(bolt11: String): String {
        val id = UUID.randomUUID().toString()
        val body = encodeRequest(id, "pay_invoice", mapOf("invoice" to bolt11.trim()))
        // NIP-47 success responses include a non-empty preimage. Treat a missing or blank
        // preimage as a wallet failure rather than silently reporting "Payment sent ✓".
        val preimage = runRequest(id, body, timeoutMs = 60_000).result?.preimage
        if (preimage.isNullOrBlank()) throw Error.Wallet("Wallet returned no preimage")
        return preimage
    }

    /** Generate an invoice for [amountSats] sats (NIP-47 expects msats). */
    suspend fun makeInvoice(amountSats: Long, description: String = ""): String {
        val id = UUID.randomUUID().toString()
        val msats = amountSats * 1000
        val params = mutableMapOf<String, Any>("amount" to msats)
        if (description.isNotBlank()) params["description"] = description
        val body = encodeRequest(id, "make_invoice", params)
        return runRequest(id, body, timeoutMs = 30_000).result?.invoice ?: ""
    }

    private fun encodeRequest(id: String, method: String, params: Map<String, Any>): String {
        // gson handles escaping for arbitrary user-supplied values (e.g. invoice
        // description) — manual quote/backslash escaping missed control chars
        // and produced invalid JSON when description contained newlines.
        return gson.toJson(mapOf("id" to id, "method" to method, "params" to params))
    }

    // ─────────────────────────────────────────────────────────────────────────

    private suspend fun runRequest(id: String, json: String, timeoutMs: Long): NwcResponse {
        val socket = ws ?: throw Error.NotConnected
        val deferred = CompletableDeferred<NwcResponse>()
        var pendingKey = id
        try {
            val encrypted = Nip04.encrypt(json, clientPrivkey, walletPubkeyHex)
            val unsigned = UnsignedEvent(
                pubkey = clientPubkeyHex,
                created_at = System.currentTimeMillis() / 1000,
                kind = 23194,
                tags = listOf(listOf("p", walletPubkeyHex)),
                content = encrypted
            )
            val signed = signer.sign(unsigned)
            // NIP-47 responses point back at the request with an "e" tag, so match on the
            // request's event id. Registered before sending so a fast reply isn't missed.
            pendingKey = signed.id
            pending[pendingKey] = deferred
            val eventJson = gson.toJson(signed)
            // OkHttp returns false if the socket is closed/closing — surface that
            // to the caller right away instead of waiting out the full timeout.
            if (!socket.send("[\"EVENT\",$eventJson]")) throw Error.NotConnected

            return try {
                withTimeout(timeoutMs) {
                    val response = deferred.await()
                    response.error?.let { throw Error.Wallet(it.message) }
                    response
                }
            } catch (e: TimeoutCancellationException) {
                throw Error.Timeout
            }
        } finally {
            pending.remove(pendingKey)
        }
    }

    private fun handleMessage(text: String) {
        // We expect: ["EVENT","<sub>",{...event...}]
        val arr = runCatching { gson.fromJson(text, com.google.gson.JsonArray::class.java) }.getOrNull() ?: return
        if (arr.size() < 3) return
        if (arr[0]?.asString != "EVENT") return
        val event = arr[2]?.asJsonObject ?: return
        if (event.get("kind")?.asInt != 23195) return
        val sender = event.get("pubkey")?.asString ?: return
        if (sender != walletPubkeyHex) return
        val content = event.get("content")?.asString ?: return

        val decrypted = runCatching {
            Nip04.decrypt(content, clientPrivkey, walletPubkeyHex)
        }.getOrElse {
            Timber.w(it, "NWCClient: NIP-04 decrypt failed")
            return
        }

        val response = runCatching { gson.fromJson(decrypted, NwcResponse::class.java) }.getOrNull() ?: return
        val requestId = event.getAsJsonArray("tags")
            ?.mapNotNull { runCatching { it.asJsonArray }.getOrNull() }
            ?.firstOrNull { it.size() >= 2 && it[0].asString == "e" }
            ?.get(1)?.asString
            ?: return
        val def = pending.remove(requestId) ?: return
        def.complete(response)
    }

    private fun deriveXonlyPubkey(privBytes: ByteArray): ByteArray {
        val params = SECNamedCurves.getByName("secp256k1")
        val domain = ECDomainParameters(params.curve, params.g, params.n, params.h)
        val privInt = BigInteger(1, privBytes)
        val point = domain.g.multiply(privInt).normalize()
        return point.affineXCoord.encoded
    }

    // NIP-47 response envelope. The wallet may include any subset of these; non-applicable
    // fields are simply null.
    data class NwcResponse(
        val id: String = "",
        val result: NwcResult? = null,
        val error: NwcResponseError? = null
    )

    data class NwcResult(
        val preimage: String? = null,
        @SerializedName("balance") val balance: Long? = null,   // millisats
        val invoice: String? = null
    )

    data class NwcResponseError(val code: String = "", val message: String = "")
}
