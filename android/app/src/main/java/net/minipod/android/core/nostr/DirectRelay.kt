package net.minipod.android.core.nostr

import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import net.minipod.android.core.nostr.nips.Nip59
import okhttp3.OkHttpClient
import java.util.UUID
import kotlin.coroutines.resume

/**
 * One-off talks with chosen relays. Private notes go only to each receiver's own inbox relays,
 * not every relay the app uses. DirectRelay opens short-lived connections, does one publish or
 * one query, and closes them again.
 *
 * Many inbox relays ask the client to log in first (NIP-42). Publishing logs in with a throwaway
 * key, so the relay never learns who sent the note; reading the user's own inbox logs in as the
 * user. Mirrors iOS DirectRelay.swift.
 */
class DirectRelay private constructor(
    private val client: OkHttpClient,
    private val gson: Gson,
    private val publishEvent: NostrEvent?,
    private val filters: List<NostrFilter>?,
    private val authSigner: EventSigner?
) : RelayConnectionListener {

    private val lock = Any()
    private var connections: List<RelayConnection> = emptyList()
    private val finishedRelays = mutableSetOf<String>()
    private val acceptedRelays = mutableListOf<String>()
    private val events = mutableMapOf<String, NostrEvent>()
    /** Relays we're logging in to: relay URL → id of our kind 22242 answer ("" while signing). */
    private val authEvents = mutableMapOf<String, String>()
    private var finished = false
    private var onFinish: (() -> Unit)? = null
    /** A relay finished answering the query (even with nothing to send). */
    private var answered = false
    private var onAnswer: ((List<NostrEvent>) -> Unit)? = null
    private val subscriptionId = "mp-direct-" + UUID.randomUUID().toString().take(8)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        /** Publishes [event] to each relay and returns the ones that accepted it. */
        suspend fun publish(client: OkHttpClient, gson: Gson, event: NostrEvent, urls: List<String>, timeoutMs: Long = 10_000): List<String> {
            val runner = DirectRelay(client, gson, event, null, Nip59.throwawaySigner())
            runner.run(urls, timeoutMs)
            return synchronized(runner.lock) { runner.acceptedRelays.toList() }
        }

        /** Runs one query on the relays named; with [authAs], relays asking for a login get one from that key. */
        suspend fun query(client: OkHttpClient, gson: Gson, filters: List<NostrFilter>, urls: List<String>,
                          timeoutMs: Long = 8_000, authAs: EventSigner? = null): List<NostrEvent> =
            queryIfAnswered(client, gson, filters, urls, timeoutMs, authAs) ?: emptyList()

        /**
         * Like [query], but null when no relay answered: "couldn't check", not "nothing there".
         * [onAnswer] gets everything found so far each time a relay finishes, so one slow relay
         * doesn't hold up what the others already sent.
         */
        suspend fun queryIfAnswered(client: OkHttpClient, gson: Gson, filters: List<NostrFilter>, urls: List<String>,
                                    timeoutMs: Long = 8_000, authAs: EventSigner? = null,
                                    onAnswer: ((List<NostrEvent>) -> Unit)? = null): List<NostrEvent>? {
            val runner = DirectRelay(client, gson, null, filters, authAs)
            runner.onAnswer = onAnswer
            runner.run(urls, timeoutMs)
            return synchronized(runner.lock) {
                if (runner.answered || runner.events.isNotEmpty()) runner.events.values.toList() else null
            }
        }
    }

    private suspend fun run(urls: List<String>, timeoutMs: Long) {
        val targets = urls.map { it.trim() }.distinct().filter { it.startsWith("wss://") || it.startsWith("ws://") }
        if (targets.isEmpty()) return
        suspendCancellableCoroutine { cont ->
            synchronized(lock) {
                onFinish = { if (cont.isActive) cont.resume(Unit) }
                connections = targets.map { url ->
                    RelayConnection(url, client, gson).also { c ->
                        c.listener = this
                        c.onAuthChallenge = { challenge -> answer(challenge, c) }
                    }
                }
            }
            synchronized(lock) { connections.toList() }.forEach { it.connect() }
            scope.launch { delay(timeoutMs); finish() }
            cont.invokeOnCancellation { finish() }
        }
    }

    /** NIP-42: sign the challenge and send it; the job is repeated once the relay accepts. */
    private fun answer(challenge: String, relay: RelayConnection) {
        val signer = authSigner ?: return
        val url = relay.url
        synchronized(lock) {
            if (authEvents[url] != null || finished) return
            authEvents[url] = ""
        }
        scope.launch {
            val signed = runCatching {
                signer.sign(UnsignedEvent(signer.publicKeyHex, System.currentTimeMillis() / 1000L, 22242,
                    listOf(listOf("relay", url), listOf("challenge", challenge)), ""))
            }.getOrNull()
            if (signed == null) {
                synchronized(lock) { authEvents.remove(url) }
                markDone(relay)
                return@launch
            }
            synchronized(lock) { authEvents[url] = signed.id }
            relay.sendAUTH(signed)
        }
    }

    private fun sendJob(relay: RelayConnection) {
        if (publishEvent != null) relay.sendEVENT(publishEvent)
        else if (filters != null) relay.sendREQ(subscriptionId, filters)
    }

    private fun isLoggingIn(relay: RelayConnection) = synchronized(lock) { authEvents[relay.url] != null }

    private fun markDone(relay: RelayConnection) {
        val allDone = synchronized(lock) {
            finishedRelays.add(relay.url)
            finishedRelays.size >= connections.size
        }
        if (allDone) finish()
    }

    private fun finish() {
        val (callback, toClose) = synchronized(lock) {
            if (finished) return
            finished = true
            val cb = onFinish
            onFinish = null
            cb to connections.toList()
        }
        for (c in toClose) {
            if (filters != null) c.sendCLOSE(subscriptionId)
            c.listener = null
            c.onAuthChallenge = null
            c.destroy()
        }
        callback?.invoke()
    }

    override fun onConnected(relay: RelayConnection) = sendJob(relay)

    override fun onDisconnected(relay: RelayConnection, error: Throwable?) {
        // A relay that fails is done; it would otherwise keep retrying.
        relay.listener = null
        relay.disconnect()
        markDone(relay)
    }

    /** Only events that fit the request count: a relay can send anything. */
    override fun wants(subscriptionId: String, event: NostrEvent): Boolean =
        subscriptionId == this.subscriptionId && filters?.match(event) == true

    override fun onEvent(relay: RelayConnection, subscriptionId: String, event: NostrEvent) {
        if (subscriptionId != this.subscriptionId) return
        synchronized(lock) { events[event.id] = event }
    }

    override fun onEose(relay: RelayConnection, subscriptionId: String) {
        if (subscriptionId != this.subscriptionId) return
        // A relay that closed the query to ask for a login isn't done yet.
        if (isLoggingIn(relay)) return
        val soFar = synchronized(lock) { answered = true; events.values.toList() }
        onAnswer?.invoke(soFar)
        markDone(relay)
    }

    override fun onOk(relay: RelayConnection, eventId: String, accepted: Boolean, message: String) {
        val url = relay.url
        val authId = synchronized(lock) { authEvents[url] }
        if (!authId.isNullOrEmpty() && eventId == authId) {
            synchronized(lock) { authEvents.remove(url) }
            if (accepted) sendJob(relay) else markDone(relay)
            return
        }
        val event = publishEvent ?: return
        if (event.id != eventId) return
        val lower = message.lowercase()
        when {
            accepted || lower.startsWith("duplicate") -> {
                synchronized(lock) { acceptedRelays.add(url) }
                markDone(relay)
            }
            lower.startsWith("auth-required") && authSigner != null -> Unit // the login answer resends it
            else -> markDone(relay)
        }
    }
}
