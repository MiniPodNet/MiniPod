package net.minipod.android.core.nostr

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.minipod.android.core.nostr.nips.Nip04
import net.minipod.android.core.nostr.nips.Nip19
import net.minipod.android.core.nostr.nips.Nip44
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * NIP-46 "Nostr Connect" (bunker) remote signer.
 *
 * Ported from iOS `NIP46Client.swift`:
 *  • Generates an ephemeral keypair for the encrypted channel.
 *  • Talks kind-24133 events over a dedicated relay WebSocket.
 *  • Implements [EventSigner] so [net.minipod.android.core.auth.KeyManager]
 *    can hand it to call sites transparently.
 */
class Nip46Client(
    /** The signer's key: from the bunker:// link, or learned when it answers an invitation. */
    @Volatile private var remotePubkeyHex: String,
    private val relayUrls: List<String>,
    private val connectSecret: String?,
    private val httpClient: OkHttpClient,
    private val gson: Gson,
    savedClientPrivkey: ByteArray? = null
) : PrivateSigner {

    sealed class ConnectionState {
        object Disconnected : ConnectionState()
        object Connecting : ConnectionState()
        object Connected : ConnectionState()
        data class AwaitingAuth(val url: String) : ConnectionState()
    }

    open class Nip46Exception(message: String) : Exception(message)
    /** The signer can't be reached now, so asking it again later can work. */
    class SignerAway(message: String) : Nip46Exception(message)

    companion object {
        /** What MiniPod publishes, so a signer can approve it all at once. */
        // 443, 30443 and 10051: Marmot private groups (join keys and where they're kept).
        val PERMISSIONS = (listOf(0, 3, 5, 6, 7, 13, 16, 443, 1222, 1984, 9734, 10003, 10050, 10051, 22242, 24242, 27235, 30000, 30078, 30443, 31338).map { "sign_event:$it" } +
            // Private notes (NIP-17): sealing (kind 13) needs encryption by the signer, and reading
            // old NIP-04 messages needs it to decrypt them.
            listOf("nip44_encrypt", "nip44_decrypt", "nip04_decrypt")).joinToString(",")
        /** Relays a signer answers an invitation on. */
        val SIGNER_RELAYS = listOf("wss://relay.primal.net", "wss://nos.lol", "wss://relay.ditto.pub")
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    /**
     * Invoked when the signer replies with an `auth_url` challenge — the user must approve the
     * connection in a browser. The request stays open; once the user authenticates the signer
     * resends the real response on the same id and [connect] proceeds. Set before [connect].
     */
    @Volatile
    var onAuthChallenge: ((String) -> Unit)? = null

    /** The user's real pubkey, filled in after a successful connect. */
    override var publicKeyHex: String = ""
        private set

    private val clientPrivkey: ByteArray = savedClientPrivkey?.takeIf { it.size == 32 } ?: Secp256k1Keys.randomPrivkey()

    /** Saved after a successful login so the signer recognises this app after a restart. */
    val clientPrivkeyHex: String get() = Nip19.bytesToHex(clientPrivkey)
    private val clientPubkeyHex: String = Nip19.bytesToHex(Secp256k1Keys.xonlyPubkey(clientPrivkey))
    private val channelSigner = LocalEventSigner(clientPrivkey, clientPubkeyHex)

    // NIP-46 signers may be reachable on any of the relays listed in the bunker URI, so we
    // connect to all of them and broadcast requests to every open socket (mirrors iOS).
    @Volatile
    private var sockets: List<WebSocket> = emptyList()
    private var subscriptionId = ""
    private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Channel encryption scheme. The current NIP-46 spec mandates NIP-44, and the dominant
    // implementations (nostr-tools, nsec.app, Amber's bunker mode) speak NIP-44 exclusively, so
    // we send with NIP-44 by default. We still accept NIP-04 inbound and mirror whichever scheme
    // a signer's reply used, for the rare legacy signer that answers in NIP-04.
    private enum class ChannelEncryption { NIP04, NIP44 }
    @Volatile
    private var channelEncryption: ChannelEncryption = ChannelEncryption.NIP44

    // ── Connect ───────────────────────────────────────────────────────────

    suspend fun connect() {
        openSockets()
        // Step 1: connect. Per NIP-46 the first param is the remote-signer pubkey (from the
        // bunker:// URI), not our ephemeral channel key.
        val connectId = UUID.randomUUID().toString()
        val metadata = """{"name":"MiniPod","url":"https://minipod.net"}"""
        sendEncryptedRequest(buildRequest(connectId, "connect", listOf(remotePubkeyHex, connectSecret ?: "", PERMISSIONS, metadata)))
        // Wait generously: if the signer requires interactive approval it first replies with an
        // auth_url (handled out-of-band in handleMessage via onAuthChallenge) and only sends the
        // real ack after the user authenticates in a browser.
        waitForResponse(connectId, 120_000)
        finishConnecting()
    }

    // ── Signing in with a signer on another device (nostrconnect://) ──────

    private class Invitation(val secret: String, val since: Long, val answer: CompletableDeferred<Unit>)
    @Volatile private var invitation: Invitation? = null

    /** The invitation a signer opens or scans. [secret] proves the answer is to this invitation. */
    fun invitationUri(secret: String, permissions: Boolean = true): String {
        fun enc(text: String) = java.net.URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        return "nostrconnect://$clientPubkeyHex?" + relayUrls.joinToString("&") { "relay=" + enc(it) } + "&secret=" + enc(secret) +
            (if (permissions) "&perms=" + enc(PERMISSIONS) else "") + "&name=MiniPod&url=" + enc("https://minipod.net")
    }

    /** Listens until a signer accepts the invitation, then asks it who the account is. */
    suspend fun waitForSigner(secret: String, timeoutMs: Long = 300_000) {
        val waiting = Invitation(secret, System.currentTimeMillis() / 1000 - 10, CompletableDeferred())
        invitation = waiting
        try {
            val answered = withTimeoutOrNull(timeoutMs) {
                openSockets()
                // A relay that drops while the person is in their signer is opened again.
                while (withTimeoutOrNull(5_000) { waiting.answer.await() } == null) {
                    if (_connectionState.value is ConnectionState.Disconnected) runCatching { openSockets() }
                }
            }
            if (answered == null) throw Nip46Exception("Your signer didn't answer. Open it, approve MiniPod, then try again.")
        } finally { invitation = null }
        finishConnecting()
    }

    /** A signed-in session written as a bunker:// link, for the next launch. */
    val sessionUri: String
        get() = "bunker://$remotePubkeyHex?" + relayUrls.joinToString("&") { "relay=" + java.net.URLEncoder.encode(it, "UTF-8") }

    /** Asks the signer who the account is. */
    private suspend fun finishConnecting() {
        val id = UUID.randomUUID().toString()
        sendEncryptedRequest(buildRequest(id, "get_public_key", emptyList()))
        val userPubkey = waitForResponse(id, 20_000).lowercase()
        if (userPubkey.length != 64 || userPubkey.any { it !in "0123456789abcdef" }) {
            throw Nip46Exception("Your signer sent an answer MiniPod doesn't understand.")
        }
        publicKeyHex = userPubkey
        _connectionState.value = ConnectionState.Connected
    }

    private suspend fun openSockets() {
        val relayURLs = relayUrls.filter { it.isNotBlank() }
        if (relayURLs.isEmpty()) throw Nip46Exception("Couldn't reach your signer. Check the connection and try again.")
        _connectionState.value = ConnectionState.Connecting

        val opened = CompletableDeferred<Unit>()
        subscriptionId = "nip46-${UUID.randomUUID().toString().take(8)}"
        // The session is only dead once *every* relay socket has failed/closed.
        val liveCount = AtomicInteger(relayURLs.size)

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                MessageLimit.messageDone()
                // Subscribe to kind-24133 from the remote signer addressed to us.
                val from = invitation?.takeIf { remotePubkeyHex.isEmpty() }
                // An invitation hears whoever answers it, also an answer sent a moment ago.
                val req = if (from != null) """["REQ","$subscriptionId",{"kinds":[24133],"#p":["$clientPubkeyHex"],"since":${from.since}}]"""
                // Answers from the last two minutes too: the signer may have answered while the
                // connection was down. Answers to nothing waiting are ignored.
                else """["REQ","$subscriptionId",{"kinds":[24133],"authors":["$remotePubkeyHex"],"#p":["$clientPubkeyHex"],"since":${System.currentTimeMillis() / 1000 - 120}}]"""
                ws.send(req)
                if (!opened.isCompleted) opened.complete(Unit)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                MessageLimit.messageDone()
                handleMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: okio.ByteString) = MessageLimit.messageDone()

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                // The server is done. OkHttp only tells this; onClosed follows once the app closes too.
                ws.close(1000, null)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                Timber.e(t, "[NIP-46] websocket failure")
                // Only tear down when all relays are gone — the signer may be on another.
                if (liveCount.decrementAndGet() <= 0) {
                    _connectionState.value = ConnectionState.Disconnected
                    if (!opened.isCompleted) opened.completeExceptionally(t)
                    failAllPending(SignerAway("Couldn't reach your signer. Check the connection and try again."))
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (liveCount.decrementAndGet() <= 0) {
                    _connectionState.value = ConnectionState.Disconnected
                    failAllPending(SignerAway("Couldn't reach your signer. Check the connection and try again."))
                }
            }
        }

        sockets.forEach { it.cancel() }
        // Open a socket to every relay in the bunker URI; the signer may be on any of them.
        sockets = relayURLs.map { url ->
            MessageLimit.socketClient(httpClient).newWebSocket(Request.Builder().url(url).build(), listener)
        }

        if (withTimeoutOrNull(15_000) { opened.await() } == null) {
            if (invitation == null) disconnect()
            throw Nip46Exception("Couldn't reach your signer. Check the connection and try again.")
        }
    }

    fun disconnect() {
        sockets.forEach { it.close(1000, null) }
        sockets = emptyList()
        failAllPending(SignerAway("Couldn't reach your signer. Check the connection and try again."))
        clientPrivkey.fill(0)
        _connectionState.value = ConnectionState.Disconnected
    }

    // ── EventSigner ───────────────────────────────────────────────────────

    override suspend fun sign(event: UnsignedEvent): NostrEvent {
        val eventObj = linkedMapOf<String, Any>(
            "pubkey" to event.pubkey,
            "created_at" to event.created_at,
            "kind" to event.kind,
            "tags" to event.tags,
            "content" to event.content
        )
        val eventJson = gson.toJson(eventObj)

        val requestId = UUID.randomUUID().toString()
        sendEncryptedRequest(buildRequest(requestId, "sign_event", listOf(eventJson)))
        // Some signers (Primal) ask the person about each clip or note, which takes a moment.
        val resultJson = waitForResponse(requestId, 90_000)

        val signed = runCatching { gson.fromJson(resultJson, NostrEvent::class.java) }
            .getOrNull()
            ?.takeIf { it.id.isNotBlank() && it.sig.isNotBlank() }
            ?: throw Nip46Exception("Your signer couldn't sign that.")

        // The remote signer must return our own event, correctly signed by the user's key.
        // Verify before trusting it (defends against a malicious relay swapping the result).
        // And it must be what was asked for: a signer that changed the words or tags signed something else.
        if (signed.pubkey != publicKeyHex || !signed.isValid() ||
            signed.kind != event.kind || signed.content != event.content || signed.tags != event.tags) {
            throw Nip46Exception("Your signer couldn't sign that.")
        }
        return signed
    }

    // ── Encryption through the signer (private notes) ─────────────────────

    private suspend fun call(method: String, params: List<String>): String {
        val requestId = UUID.randomUUID().toString()
        sendEncryptedRequest(buildRequest(requestId, method, params))
        return waitForResponse(requestId, 30_000)
    }

    override suspend fun nip44Encrypt(plaintext: String, pubkeyHex: String): String = call("nip44_encrypt", listOf(pubkeyHex, plaintext))
    override suspend fun nip44Decrypt(payload: String, pubkeyHex: String): String = call("nip44_decrypt", listOf(pubkeyHex, payload))
    override suspend fun nip04Decrypt(payload: String, pubkeyHex: String): String = call("nip04_decrypt", listOf(pubkeyHex, payload))

    // ── Private ───────────────────────────────────────────────────────────

    private fun buildRequest(id: String, method: String, params: List<String>): String {
        // Let Gson handle all JSON escaping (quotes, backslashes, control chars, unicode) so the
        // embedded sign_event JSON and arbitrary param strings can't corrupt the request.
        val obj = linkedMapOf<String, Any>(
            "id" to id,
            "method" to method,
            "params" to params
        )
        return gson.toJson(obj)
    }

    private suspend fun sendEncryptedRequest(json: String) {
        val encrypted = when (channelEncryption) {
            ChannelEncryption.NIP44 -> Nip44.encrypt(json, clientPrivkey, remotePubkeyHex)
            ChannelEncryption.NIP04 -> Nip04.encrypt(json, clientPrivkey, remotePubkeyHex)
        }
        val unsigned = UnsignedEvent(
            pubkey = clientPubkeyHex,
            created_at = System.currentTimeMillis() / 1000L,
            kind = 24133,
            tags = listOf(listOf("p", remotePubkeyHex)),
            content = encrypted
        )
        val signed = channelSigner.sign(unsigned)
        // Broadcast to every open relay socket — the signer may be listening on any of them.
        val payload = "[\"EVENT\",${gson.toJson(signed)}]"
        sockets.forEach { it.send(payload) }
    }

    private suspend fun waitForResponse(id: String, timeoutMs: Long): String {
        val deferred = CompletableDeferred<String>()
        pendingRequests[id] = deferred
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw SignerAway("Your signer didn't answer. Open it, approve MiniPod, then try again.")
        } finally {
            pendingRequests.remove(id)
        }
    }

    private fun handleMessage(text: String) {
        val arr = runCatching { JsonParser.parseString(text).asJsonArray }.getOrNull() ?: return
        if (arr.size() < 3) return
        if (arr[0].asString != "EVENT") return
        val eventObj = runCatching { arr[2].asJsonObject }.getOrNull() ?: return
        if (eventObj.get("kind")?.asInt != 24133) return
        val senderPubkey = eventObj.get("pubkey")?.asString ?: return
        if (remotePubkeyHex.isNotEmpty() && senderPubkey != remotePubkeyHex) return
        val content = eventObj.get("content")?.asString ?: return

        // Signers reply with NIP-44 (modern) or NIP-04 (legacy). Try NIP-44 first, fall back
        // to NIP-04, and remember which worked so our outgoing requests use the same scheme.
        val decrypted = runCatching {
            Nip44.decrypt(content, clientPrivkey, senderPubkey)
        }.onSuccess {
            channelEncryption = ChannelEncryption.NIP44
        }.getOrElse {
            runCatching { Nip04.decrypt(content, clientPrivkey, senderPubkey) }
                .onSuccess { channelEncryption = ChannelEncryption.NIP04 }
                .getOrElse {
                    Timber.e(it, "[NIP-46] decrypt failed (tried NIP-44 and NIP-04)")
                    return
                }
        }

        val resp = runCatching { JsonParser.parseString(decrypted).asJsonObject }.getOrNull() ?: return
        val respId = resp.get("id")?.asString ?: return
        val result = resp.get("result")?.takeIf { !it.isJsonNull }?.asString
        val error = resp.get("error")?.takeIf { !it.isJsonNull }?.asString

        invitation?.let { waiting ->
            // Only a signer that saw the invitation knows its secret; anything else is ignored.
            if (remotePubkeyHex.isEmpty()) {
                if (result == waiting.secret) { remotePubkeyHex = senderPubkey; waiting.answer.complete(Unit) }
                return
            }
        }

        // Auth challenge: the signer wants the user to approve in a browser. Per NIP-46 the URL
        // arrives in the `error` field alongside result="auth_url" — it is NOT a real error. Keep
        // the pending request open; the signer reuses this id for the real response once the user
        // authenticates. (Mirrors nostr-tools' BunkerSigner waitingForAuth handling.)
        if (result == "auth_url" && pendingRequests.containsKey(respId)) {
            val url = error.orEmpty()
            if (url.isNotEmpty()) {
                _connectionState.value = ConnectionState.AwaitingAuth(url)
                onAuthChallenge?.invoke(url)
            }
            return
        }

        val deferred = pendingRequests.remove(respId) ?: return
        if (!error.isNullOrEmpty()) {
            deferred.completeExceptionally(Nip46Exception("Your signer said: $error"))
        } else {
            deferred.complete(result ?: "")
        }
    }

    private fun failAllPending(error: Throwable) {
        val snapshot = pendingRequests.values.toList()
        pendingRequests.clear()
        snapshot.forEach { if (!it.isCompleted) it.completeExceptionally(error) }
    }
}
