package net.minipod.android.core.nostr

import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import timber.log.Timber
import java.util.UUID
import kotlin.coroutines.resume

class RelayPool(
    private val client: OkHttpClient,
    private val gson: Gson
) : RelayConnectionListener {

    private companion object {
        // Backstop for buffered queries: if no relay has connected within this many ms after
        // the query is enqueued, we complete the query with whatever (likely empty) results
        // we have so the calling coroutine doesn't hang forever. The actual EOSE / [timeoutMs]
        // race only begins once the REQ goes out — see [startQueryTimerLocked].
        const val CONNECT_WAIT_BUDGET_MS = 10_000L

        // Relays that hold nothing answer first, so a query listens a little longer once most
        // relays have answered. Without this, a profile or clip kept on one or two relays was
        // often missed.
        const val QUORUM_GRACE_MS = 600L
        // Events sent in the last few minutes go again to a relay that was reconnecting.
        const val RESEND_WINDOW_MS = 5 * 60_000L
        const val REST_AFTER_MS = 20_000L

        // Relays that collect everyone's profiles and follow lists, for accounts that started in
        // another app and keep theirs on relays MiniPod doesn't use.
        val INDEX_RELAYS = listOf("wss://purplepag.es", "wss://indexer.coracle.social")
    }

    /** The same question, asked once on the index relays. Only for public lists. */
    suspend fun queryIndexRelays(filter: NostrFilter): QueryResult {
        val pool = RelayPool(client, gson)
        try {
            pool.connect(INDEX_RELAYS)
            // Asked too early, only the first relay to connect would answer.
            for (i in 0 until 30) {
                if (synchronized(pool.lock) { pool.connections.all { it.isConnected } }) break
                delay(100)
            }
            return pool.queryWithStatus(listOf(filter), timeoutMs = 6_000)
        } finally {
            pool.disconnectAll()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val connections = mutableListOf<RelayConnection>()
    // Shared across connections: the same event fanned out by N relays is signature-checked once.
    private val verifiedEventIds = EventVerificationCache()
    private val reconnectJobs = mutableMapOf<RelayConnection, Job>()
    // Bounded dedup set for the global live subscription: keep insertion order so it can be
    // trimmed, otherwise it grows for the whole app session on a busy feed.
    private val seenEventIds = mutableSetOf<String>()
    private val seenEventOrder = ArrayDeque<String>()
    private val maxSeenEvents = 5_000
    private var configuredRelays = listOf<String>()

    /** Records an event id in the bounded "seen" set. Returns false if already seen. Caller holds [lock]. */
    private fun markSeen(id: String): Boolean {
        if (!seenEventIds.add(id)) return false
        seenEventOrder.addLast(id)
        while (seenEventOrder.size > maxSeenEvents) {
            val old = seenEventOrder.removeFirst()
            seenEventIds.remove(old)
        }
        return true
    }

    private data class LiveSubscription(
        val filters: List<NostrFilter>,
        val hosts: Set<String>?,
        val wants: ((NostrEvent) -> Boolean)?,
        val onEvent: (NostrEvent) -> Unit
    )

    private data class PendingQuery(
        // Kept so relays that finish connecting mid-query can be handed the same REQ —
        // otherwise a query fired during cold start only ever sees the first relay(s) up.
        val filters: List<NostrFilter>,
        /** Only these relays are asked (by host name); null means every relay. */
        val hosts: Set<String>? = null,
        val wants: ((NostrEvent) -> Boolean)? = null,
        /** The oldest event seen, wanted or not: where the next page starts. */
        @Volatile var oldest: Long? = null,
        var graceScheduled: Boolean = false,
        val results: MutableList<NostrEvent> = mutableListOf(),
        val seenIds: MutableSet<String> = mutableSetOf(),
        var eoseCount: Int = 0,
        // Which relays were asked, which gave a full answer, and which refused to.
        val asked: MutableSet<String> = mutableSetOf(),
        val answered: MutableSet<String> = mutableSetOf(),
        val refused: MutableSet<String> = mutableSetOf(),
        var totalRelays: Int,
        // Caller-supplied fraction (e.g. 0.6 = wait for 60% of relays). Persisted so we can
        // recompute the integer quorum when relays connect/disconnect mid-query.
        val eoseQuorumFraction: Float,
        // Minimum number of relay EOSEs needed to complete this query early. Derived from
        // [eoseQuorumFraction] × current [totalRelays].
        var eoseQuorum: Int,
        // The strict-mode timeout (delay before we give up and return whatever we have).
        // Saved on the query so the onConnected handler can start the timer at the right
        // moment for buffered queries — i.e. *after* the REQ fires, not when query() returned.
        val timeoutMs: Long,
        var timerJob: Job? = null,
        var finished: Boolean = false,
        val continuation: ((List<NostrEvent>, Boolean) -> Unit),
        val startedAt: Long = System.currentTimeMillis()
    ) {
        fun isComplete(relaysInUse: Int): Boolean {
            val hundredths = kotlin.math.round(minOf(eoseQuorumFraction, 0.8f) * 100).toInt()
            val needed = ((asked - refused).size * hundredths + 99) / 100
            return answered.isNotEmpty() && answered.size >= needed && answered.size * 2 >= relaysInUse
        }
    }

    private data class BufferedReq(val id: String, val filters: List<NostrFilter>)

    private val liveSubscriptions = mutableMapOf<String, LiveSubscription>()
    private val pendingQueries = mutableMapOf<String, PendingQuery>()
    private val bufferedReqs = mutableListOf<BufferedReq>()

    private val _connectedCount = MutableStateFlow(0)
    val connectedCount: StateFlow<Int> = _connectedCount

    private val _relayStatusByUrl = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val relayStatusByUrl: StateFlow<Map<String, Boolean>> = _relayStatusByUrl

    /** The relay set this pool was configured with — used e.g. as nevent relay hints when sharing. */
    val activeRelayUrls: List<String>
        get() = synchronized(lock) { configuredRelays.ifEmpty { DefaultRelays.urls } }

    fun connect(relays: List<String> = DefaultRelays.urls) {
        // MiniPicks relays are always included, whatever relays the user picked.
        val normalized = (relays + MiniPicksConfig.RELAYS).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        synchronized(lock) {
            if (configuredRelays == normalized && connections.isNotEmpty()) {
                return
            }
            configuredRelays = normalized
            reconnectJobs.values.forEach { it.cancel() }
            reconnectJobs.clear()
            connections.forEach { it.destroy() }
            connections.clear()
            seenEventIds.clear()
            seenEventOrder.clear()
            _connectedCount.value = 0
            _relayStatusByUrl.value = normalized.associateWith { false }

            for (urlString in normalized) {
                val conn = RelayConnection(urlString, client, gson, verifiedEventIds)
                conn.listener = this
                connections.add(conn)
                conn.connect()
            }
        }
    }

    /** Connects with the relays already chosen, or the defaults when none have been set. */
    fun ensureConnected() {
        val relays = synchronized(lock) { if (connections.isNotEmpty()) return else configuredRelays }
        connect(relays.ifEmpty { DefaultRelays.urls })
    }

    // ── Saving battery in the background ──
    // With another app in front only the sound plays on. Keeping every relay open for that wakes
    // the phone's radio all the time, so the connections rest. A request made meanwhile (the next
    // page of clips) opens them again for a moment.

    private var inBackground = false
    private var isResting = false
    private var wokeAt = 0L
    private var restJob: Job? = null

    fun setInBackground(value: Boolean) {
        synchronized(lock) {
            inBackground = value
            if (value) scheduleRestLocked(REST_AFTER_MS) else {
                restJob?.cancel()
                wakeLocked()
                // Android may have cut the connections meanwhile: open them now, not after the usual wait.
                connections.filter { !it.isConnected }.forEach { reconnectJobs.remove(it)?.cancel(); it.connect() }
            }
        }
    }

    private fun scheduleRestLocked(afterMs: Long) {
        restJob?.cancel()
        restJob = scope.launch {
            delay(afterMs)
            synchronized(lock) {
                if (!inBackground || isResting) return@launch
                if (pendingQueries.isNotEmpty() || pendingPublishes.isNotEmpty()) { scheduleRestLocked(5_000); return@launch }
                isResting = true
                reconnectJobs.values.forEach { it.cancel() }
                reconnectJobs.clear()
                connections.forEach { it.disconnect() }
                _connectedCount.value = 0
                _relayStatusByUrl.value = connections.associate { it.url to false }
            }
        }
    }

    private fun wakeLocked() {
        if (!isResting) return
        isResting = false
        wokeAt = android.os.SystemClock.elapsedRealtime()
        connections.forEach { it.connect() }
    }

    /** Before a request: opens resting connections and gives them a moment to answer. */
    private suspend fun readyForRequest() {
        val justWoken = synchronized(lock) {
            wakeLocked()
            if (inBackground) scheduleRestLocked(REST_AFTER_MS)
            wokeAt > 0 && android.os.SystemClock.elapsedRealtime() - wokeAt < 6_000
        }
        if (justWoken) waitForConnection()
    }

    private suspend fun waitForConnection() {
        for (i in 0 until 24) {
            if (synchronized(lock) { connections.any { it.isConnected } }) return
            delay(250)
        }
    }

    fun disconnectAll() {
        synchronized(lock) {
            reconnectJobs.values.forEach { it.cancel() }
            reconnectJobs.clear()
            connections.forEach { it.destroy() }
            connections.clear()
            configuredRelays = emptyList()
            _connectedCount.value = 0
            _relayStatusByUrl.value = emptyMap()
        }
    }

    /**
     * One-shot query that returns when **either** [eoseQuorumFraction] of relays have sent EOSE
     * **or** [timeoutMs] elapses — whichever happens first. Events arriving from any relay are
     * deduplicated by event id across the whole query.
     *
     * Default `eoseQuorumFraction = 1.0f` preserves the original "wait for every relay" behavior
     * used by callers that haven't opted into the strict-ordering policy yet.
     */
    suspend fun query(
        filters: List<NostrFilter>,
        timeoutMs: Long = 8_000,
        eoseQuorumFraction: Float = 1.0f,
        hosts: Set<String>? = null,
        wants: ((NostrEvent) -> Boolean)? = null
    ): List<NostrEvent> = queryWithStatus(filters, timeoutMs, eoseQuorumFraction, hosts, wants).events

    /**
     * Query result plus whether nearly every relay asked finished answering (sent EOSE), and at
     * least half of the relays in use. One relay saying "nothing here" proves nothing: the others
     * may hold it, and replacing a list because of it could wipe the real one.
     */
    data class QueryResult(val events: List<NostrEvent>, val isComplete: Boolean, val oldest: Long? = null)

    /**
     * Like [query], but says whether any relay actually finished answering. An empty result
     * with `isComplete == false` means "we don't know", not "there is nothing", so callers
     * must not republish a replaceable list (follows, bookmarks, profile) based on it.
     */
    suspend fun queryWithStatus(
        filters: List<NostrFilter>,
        timeoutMs: Long = 8_000,
        eoseQuorumFraction: Float = 1.0f,
        hosts: Set<String>? = null,
        wants: ((NostrEvent) -> Boolean)? = null
    ): QueryResult {
        readyForRequest()
        return suspendCancellableCoroutine { cont ->
            val subId = "q-${UUID.randomUUID().toString().take(8)}"
            synchronized(lock) {
                val ready = connections.filter { it.isConnected && it.matches(hosts) }
                val totalRelays = if (ready.isEmpty()) 1 else ready.size
                val quorum = quorumFor(totalRelays, eoseQuorumFraction)
                lateinit var query: PendingQuery
                query = PendingQuery(
                    filters = filters,
                    hosts = hosts,
                    wants = wants,
                    totalRelays = totalRelays,
                    eoseQuorumFraction = eoseQuorumFraction,
                    eoseQuorum = quorum,
                    timeoutMs = timeoutMs,
                    continuation = { events, complete -> cont.resume(QueryResult(events, complete, query.oldest)) }
                )
                pendingQueries[subId] = query

                if (ready.isEmpty()) {
                    // No relays connected yet — buffer the REQ. The timer is intentionally
                    // NOT started here: it'd be running while we wait for the WebSocket
                    // handshake to finish, draining the budget the query needs for events.
                    // onConnected starts the timer the moment the REQ actually goes out.
                    bufferedReqs.add(BufferedReq(subId, filters))
                    // Safety net: if no relay ever connects, complete the query after a
                    // generous bound so the caller doesn't hang forever.
                    scheduleConnectTimeoutLocked(subId, CONNECT_WAIT_BUDGET_MS)
                } else {
                    ready.forEach { query.asked.add(it.url); it.sendREQ(subId, filters) }
                    startQueryTimerLocked(subId)
                }
            }
            cont.invokeOnCancellation { synchronized(lock) { pendingQueries.remove(subId) } }
        }
    }

    /** Starts the strict EOSE / timeout race for the query. Caller must hold [lock]. */
    private fun startQueryTimerLocked(subId: String) {
        val q = pendingQueries[subId] ?: return
        if (q.timerJob != null) return
        q.timerJob = scope.launch {
            delay(q.timeoutMs)
            synchronized(lock) { completeIfNotFinished(subId) }
        }
    }

    /**
     * Backstop for buffered queries: if no relay connects within the given budget, complete
     * the query with whatever (likely empty) results we have so the caller's coroutine doesn't
     * hang indefinitely on a network blip.
     */
    private fun scheduleConnectTimeoutLocked(subId: String, waitMs: Long) {
        val q = pendingQueries[subId] ?: return
        q.timerJob = scope.launch {
            delay(waitMs)
            synchronized(lock) { completeIfNotFinished(subId) }
        }
    }

    private fun completeIfNotFinished(subId: String) {
        val q = pendingQueries[subId] ?: return
        if (q.finished) return
        q.finished = true
        q.timerJob?.cancel()
        pendingQueries.remove(subId)
        bufferedReqs.removeAll { it.id == subId }
        connections.filter { it.isConnected }.forEach { it.sendCLOSE(subId) }
        Timber.d("[RelayPool] query kinds=%s events=%d eose=%d/%d in %d ms", q.filters.firstOrNull()?.kinds, q.results.size, q.eoseCount, q.totalRelays, System.currentTimeMillis() - q.startedAt)
        q.continuation(q.results.toList(), q.isComplete(connections.count { it.matches(q.hosts) }))
    }

    fun subscribe(id: String, filters: List<NostrFilter>, hosts: Set<String>? = null, wants: ((NostrEvent) -> Boolean)? = null, onEvent: (NostrEvent) -> Unit) {
        synchronized(lock) {
            liveSubscriptions[id] = LiveSubscription(filters, hosts, wants, onEvent)
            connections.filter { it.isConnected && it.matches(hosts) }.forEach { it.sendREQ(id, filters) }
        }
    }

    fun unsubscribe(id: String) {
        synchronized(lock) {
            liveSubscriptions.remove(id)
            connections.filter { it.isConnected }.forEach { it.sendCLOSE(id) }
        }
    }

    fun publish(event: NostrEvent) {
        synchronized(lock) {
            rememberSent(event)
            connections.filter { it.isConnected }.forEach { it.sendEVENT(event) }
        }
    }

    private class Sent(val event: NostrEvent, val at: Long)
    private val recentlySent = ArrayDeque<Sent>()

    /** Caller holds [lock]. */
    private fun rememberSent(event: NostrEvent) {
        val now = System.currentTimeMillis()
        recentlySent.removeAll { now - it.at > RESEND_WINDOW_MS || it.event.id == event.id }
        recentlySent.addLast(Sent(event, now))
        while (recentlySent.size > 50) recentlySent.removeFirst()
    }

    private fun RelayConnection.matches(hosts: Set<String>?): Boolean = hosts == null || hostOf(url) in hosts

    private fun hostOf(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()

    /** Hosts of every configured relay, connected or not. */
    val configuredHosts: Set<String>
        get() = synchronized(lock) { configuredRelays.map(::hostOf).toSet() }

    private val pendingPublishes = mutableMapOf<String, (Boolean) -> Unit>()

    /**
     * Publishes and waits until a relay accepts the event with an `OK true`. Returns false
     * if no relay is connected, every relay rejects it, or [timeoutMs] passes. Use this before
     * deleting anything local (a recording, a draft) that only exists until it's published.
     */
    suspend fun publishConfirmed(event: NostrEvent, timeoutMs: Long = 10_000): Boolean {
        readyForRequest()
        // Coming back from a signer app, the connections may still be opening.
        waitForConnection()
        val result = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                synchronized(lock) {
                    val ready = connections.filter { it.isConnected }
                    if (ready.isEmpty()) { cont.resume(false); return@suspendCancellableCoroutine }
                    rememberSent(event)
                    var remaining = ready.size
                    pendingPublishes[event.id] = { accepted ->
                        if (accepted) {
                            pendingPublishes.remove(event.id)
                            if (cont.isActive) cont.resume(true)
                        } else {
                            remaining--
                            if (remaining <= 0) {
                                pendingPublishes.remove(event.id)
                                if (cont.isActive) cont.resume(false)
                            }
                        }
                    }
                    ready.forEach { it.sendEVENT(event) }
                }
                cont.invokeOnCancellation { synchronized(lock) { pendingPublishes.remove(event.id) } }
            }
        }
        synchronized(lock) { pendingPublishes.remove(event.id) }
        return result ?: false
    }

    override fun onOk(relay: RelayConnection, eventId: String, accepted: Boolean, message: String) {
        synchronized(lock) { pendingPublishes[eventId]?.invoke(accepted) }
    }

    override fun onConnected(relay: RelayConnection) {
        synchronized(lock) {
            reconnectJobs.remove(relay)?.cancel()
            val count = connections.count { it.isConnected }
            Timber.i("[RelayPool] connected ${relay.url} ($count/${connections.size})")
            _connectedCount.value = count
            _relayStatusByUrl.value = _relayStatusByUrl.value + (relay.url to true)

            val connectedRelays = connections.filter { it.isConnected }
            val toFire = bufferedReqs.toList()
            bufferedReqs.clear()
            for (req in toFire) {
                val q0 = pendingQueries[req.id]
                val targets = connectedRelays.filter { it.matches(q0?.hosts) }
                if (q0 != null && targets.isEmpty()) { bufferedReqs.add(req); continue }
                q0?.let { q ->
                    val total = maxOf(targets.size, 1)
                    q.totalRelays = total
                    q.eoseQuorum = quorumFor(total, q.eoseQuorumFraction)
                    // Cancel the connect-wait backstop and start the *real* strict timer now
                    // that the REQ is about to go out. This is the cold-start fix: the
                    // 1500ms budget now measures relay→EOSE latency, not WebSocket handshake.
                    q.timerJob?.cancel()
                    q.timerJob = null
                }
                targets.forEach { q0?.asked?.add(it.url); it.sendREQ(req.id, req.filters) }
                startQueryTimerLocked(req.id)
            }

            // Late-join: a relay that finished connecting mid-query gets the in-flight REQs
            // too. Without this, a query fired while only 1–2 relays were up never sees the
            // relays that connect 200ms later — the classic cold-start "feed starts hours /
            // days back" bug. Queries just fired from the buffer above already reached this
            // relay, so skip those.
            val justFired = toFire.mapTo(HashSet()) { it.id }
            for ((subId, q) in pendingQueries) {
                if (q.finished || subId in justFired || !relay.matches(q.hosts)) continue
                q.totalRelays += 1
                q.asked.add(relay.url)
                q.eoseQuorum = quorumFor(q.totalRelays, q.eoseQuorumFraction)
                relay.sendREQ(subId, q.filters)
            }

            liveSubscriptions.forEach { (subId, sub) -> if (relay.matches(sub.hosts)) relay.sendREQ(subId, sub.filters) }

            // Anything sent while this relay was away (a deletion, a like) reaches it too.
            val now = System.currentTimeMillis()
            recentlySent.filter { now - it.at <= RESEND_WINDOW_MS }.forEach { relay.sendEVENT(it.event) }
        }
    }

    override fun onDisconnected(relay: RelayConnection, error: Throwable?) {
        synchronized(lock) {
            if (!connections.contains(relay) || isResting) return
            val count = connections.count { it.isConnected }
            Timber.d("[RelayPool] disconnected ${relay.url} ($count/${connections.size})")
            _connectedCount.value = count
            _relayStatusByUrl.value = _relayStatusByUrl.value + (relay.url to false)

            val pendingIds = pendingQueries.keys.toList()
            for (subId in pendingIds) {
                val q = pendingQueries[subId] ?: continue
                if (q.finished || !relay.matches(q.hosts) || bufferedReqs.any { it.id == subId }) continue
                val newTotal = maxOf(q.totalRelays - 1, 1)
                q.totalRelays = newTotal
                q.eoseQuorum = quorumFor(newTotal, q.eoseQuorumFraction)
                if (q.eoseCount >= q.eoseQuorum) {
                    q.finished = true
                    pendingQueries.remove(subId)
                    q.continuation(q.results.toList(), q.isComplete(connections.count { it.matches(q.hosts) }))
                }
            }

            if (reconnectJobs[relay]?.isActive == true) return
            val delay = relay.reconnectDelay
            reconnectJobs[relay] = scope.launch {
                delay(delay)
                synchronized(lock) {
                    reconnectJobs.remove(relay)
                    if (connections.contains(relay) && !relay.isConnected && !relay.isConnecting) {
                        relay.connect()
                    }
                }
            }
        }
    }

    override fun wants(subscriptionId: String, event: NostrEvent): Boolean {
        val wants = synchronized(lock) {
            val query = pendingQueries[subscriptionId]
            // Only events that fit the request count: a relay can send anything.
            val asked = query?.filters ?: liveSubscriptions[subscriptionId]?.filters
            if (asked != null && !asked.match(event)) return false
            if (query != null) {
                query.oldest = minOf(query.oldest ?: Long.MAX_VALUE, event.created_at)
                query.wants
            } else liveSubscriptions[subscriptionId]?.wants
        }
        // Outside the lock: several relays can look at their notes at the same time.
        return wants?.invoke(event) ?: true
    }

    override fun onEvent(relay: RelayConnection, subscriptionId: String, event: NostrEvent) {
        synchronized(lock) {
            pendingQueries[subscriptionId]?.let { q ->
                if (!q.finished && q.seenIds.add(event.id)) q.results.add(event)
            }
            liveSubscriptions[subscriptionId]?.let { sub ->
                if (markSeen(event.id)) sub.onEvent(event)
            }
        }
    }

    override fun onEose(relay: RelayConnection, subscriptionId: String) = finished(relay, subscriptionId, refused = false)
    override fun onRefused(relay: RelayConnection, subscriptionId: String) = finished(relay, subscriptionId, refused = true)

    /** A relay is done with a request. One that refused isn't waited for, but hasn't answered either. */
    private fun finished(relay: RelayConnection, subscriptionId: String, refused: Boolean) {
        synchronized(lock) {
            val q = pendingQueries[subscriptionId] ?: return
            if (q.finished) return
            // Counted once per relay: a relay that says "done" twice can't end the query early.
            if (relay.url in q.answered || relay.url in q.refused) return
            if (refused) q.refused.add(relay.url) else q.answered.add(relay.url)
            q.eoseCount = q.answered.size + q.refused.size
            if (q.eoseCount >= q.totalRelays) {
                completeIfNotFinished(subscriptionId)
            } else if (q.eoseCount >= q.eoseQuorum && !q.graceScheduled) {
                q.graceScheduled = true
                scope.launch {
                    delay(QUORUM_GRACE_MS)
                    synchronized(lock) { completeIfNotFinished(subscriptionId) }
                }
            }
        }
    }

    private fun quorumFor(totalRelays: Int, fraction: Float): Int {
        val clamped = fraction.coerceIn(0.01f, 1f)
        // In whole hundredths, so Float rounding can't turn 5 × 0.8 into 4.0000001 and then 5
        // (iPhone gets 4 for the same numbers).
        val hundredths = kotlin.math.round(clamped * 100).toInt()
        return kotlin.math.max(1, (totalRelays * hundredths + 99) / 100)
            .coerceAtMost(totalRelays)
    }
}
