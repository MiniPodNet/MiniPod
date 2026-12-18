import Foundation
import Combine
import os

private let poolLog = Logger(
    subsystem: Bundle.main.bundleIdentifier ?? "net.minipod.ios",
    category: "RelayPool"
)

// MARK: - RelayPool
// Thread-safe fan-out subscription pool over multiple Nostr relay WebSocket connections.

final class RelayPool: NSObject, ObservableObject {
    static let shared = RelayPool()

    /// What a one-shot query found. `isComplete` is true when nearly every relay asked confirmed it
    /// had sent everything it holds, and that's at least half of the relays in use. One relay saying
    /// "nothing here" proves nothing: the others may hold it. An empty result only means "nothing
    /// exists" when this is true; replacing a list without it could wipe the real one.
    struct QueryResult {
        let events: [NostrEvent]
        let isComplete: Bool
    }

    // MARK: Published
    @Published private(set) var connectedCount: Int = 0
    @Published private(set) var relayStatusByURL: [String: Bool] = [:]

    /// Hosts of every relay in the pool, connected or still connecting.
    var configuredHosts: Set<String> {
        queue.sync { Set(connections.compactMap { $0.url.host?.lowercased() }) }
    }

    // MARK: Private — all mutation occurs on `queue`
    private var connections: [RelayConnection] = []
    // Shared across connections: the same event fanned out by N relays is signature-checked once.
    private let verifiedEventIds = EventVerificationCache()
    private let queue = DispatchQueue(label: "net.minipod.relaypool", qos: .userInitiated)
    private var seenEventIds = Set<String>()
    // Insertion order for `seenEventIds` so the global live-subscription dedup set can be
    // bounded — otherwise it grows for the entire app session on a busy feed.
    private var seenEventOrder: [String] = []
    private let maxSeenEvents = 5000
    private var configuredRelays: [String] = []

    /// Records an event id in the bounded "seen" set. Returns false if already seen.
    /// Must be called on `queue`.
    private func markSeen(_ id: String) -> Bool {
        guard seenEventIds.insert(id).inserted else { return false }
        seenEventOrder.append(id)
        if seenEventOrder.count > maxSeenEvents {
            let overflow = seenEventOrder.count - maxSeenEvents
            for old in seenEventOrder.prefix(overflow) { seenEventIds.remove(old) }
            seenEventOrder.removeFirst(overflow)
        }
        return true
    }

    // Live streaming subscriptions
    private struct LiveSubscription {
        let filters: [NostrFilter]
        /// Relay hosts this subscription runs on; nil means every connected relay.
        let hosts: Set<String>?
        let onEvent: (NostrEvent) -> Void
    }

    /// True when `relay` should receive a request limited to `hosts` (nil = all relays).
    private static func relay(_ relay: RelayConnection, isIn hosts: Set<String>?) -> Bool {
        guard let hosts else { return true }
        return hosts.contains(relay.url.host?.lowercased() ?? "")
    }
    private var liveSubscriptions = [String: LiveSubscription]()

    // One-shot query state
    private struct PendingQuery {
        // Kept so relays that finish connecting mid-query can be handed the same REQ —
        // otherwise a query fired during cold start only ever sees the first relay(s) up.
        var filters: [NostrFilter] = []
        var results: [NostrEvent] = []
        var seenIds: Set<String> = []   // per-query dedup (handles same event from multiple relays)
        var eoseCount: Int = 0
        // Which relays were asked, which gave a full answer, and which refused to.
        var asked: Set<String> = []
        var answered: Set<String> = []
        var refused: Set<String> = []
        var totalRelays: Int
        // 1.0 = wait for every relay (original behavior). Enrichment callers pass 0.8 so one
        // slow relay can't pin the query to its full timeout.
        var quorumFraction: Double = 1.0
        var finished: Bool = false
        var graceScheduled = false
        var continuation: CheckedContinuation<QueryResult, Never>

        var eoseThreshold: Int {
            max(1, Int(ceil(Double(max(totalRelays, 1)) * quorumFraction)))
        }

        func result(relaysInUse: Int) -> QueryResult {
            let needed = Int(ceil(Double(asked.subtracting(refused).count) * min(quorumFraction, 0.8)))
            return QueryResult(events: results, isComplete: !answered.isEmpty && answered.count >= needed && answered.count * 2 >= relaysInUse)
        }
    }
    private var pendingQueries = [String: PendingQuery]()

    // Events waiting for a relay to confirm them with an OK message.
    private struct PendingPublish {
        var replied: Int = 0
        let expected: Int
        var continuation: CheckedContinuation<Bool, Never>
    }
    private var pendingPublishes = [String: PendingPublish]()

    private struct PendingCoordinatedQuery {
        let filters: [NostrFilter]
        var eventsById: [String: NostrEvent] = [:]
        var eoseSubIds: Set<String> = []
        var subIds: Set<String> = []
        var totalRelays: Int
        var finished: Bool = false
        var graceScheduled = false
        var quorumFraction: Double
        /// Relay hosts this query runs on; nil means every connected relay.
        var hosts: Set<String>? = nil
        var continuation: CheckedContinuation<[NostrEvent], Never>

        var eoseThreshold: Int {
            max(1, Int(ceil(Double(max(totalRelays, 1)) * quorumFraction)))
        }
    }
    private var pendingCoordinatedQueries = [String: PendingCoordinatedQuery]()
    private var coordinatedSubIdToQueryId = [String: String]()

    // REQs buffered while relays are still connecting
    private struct BufferedREQ {
        let id: String
        let filters: [NostrFilter]
    }
    private var bufferedREQs = [BufferedREQ]()

    private struct BufferedCoordinatedREQ {
        let queryId: String
    }
    private var bufferedCoordinatedREQs = [BufferedCoordinatedREQ]()
    private var recentlySent: [(event: NostrEvent, at: Date)] = []

    deinit {
        // Pools that are discarded (e.g. when Search closes) must release their sockets and
        // any caller still waiting on a query.
        connections.forEach { $0.close() }
        for query in pendingQueries.values { query.continuation.resume(returning: query.result(relaysInUse: connections.count)) }
        for query in pendingCoordinatedQueries.values {
            query.continuation.resume(returning: Array(query.eventsById.values))
        }
        for publish in pendingPublishes.values { publish.continuation.resume(returning: false) }
    }

    // MARK: - Connect

    func connect(relays: [String] = DefaultRelays.urls) {
        queue.async { [weak self] in
            guard let self else { return }
            // MiniPicks relays are always included, whatever relays the user picked.
            var seen = Set<String>()
            var wanted = relays + MiniPicksConfig.relays
            #if DEBUG
            // Development only: `-mpOnlyRelay ws://localhost:…` tests without touching public relays.
            let arguments = ProcessInfo.processInfo.arguments
            if let i = arguments.firstIndex(of: "-mpOnlyRelay"), let relay = arguments[safe: i + 1] { wanted = [relay] }
            #endif
            let normalizedRelays = wanted
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty && seen.insert($0).inserted }

            // SwiftUI can emit duplicate lifecycle events; avoid tearing down
            // healthy sockets when relay configuration has not actually changed.
            if self.configuredRelays == normalizedRelays, !self.connections.isEmpty {
                return
            }

            self.configuredRelays = normalizedRelays
            self.connections.forEach { $0.close() }
            self.connections.removeAll()
            self.seenEventIds.removeAll()
            self.seenEventOrder.removeAll()
            let initialStatuses = Dictionary(uniqueKeysWithValues: normalizedRelays.map { ($0, false) })
            DispatchQueue.main.async {
                self.connectedCount = 0
                self.relayStatusByURL = initialStatuses
            }

            for urlString in normalizedRelays {
                guard let url = URL(string: urlString) else { continue }
                let conn = RelayConnection(url: url)
                conn.delegate = self
                conn.verifiedIds = self.verifiedEventIds
                self.connections.append(conn)
                conn.connect()
            }
        }
    }

    func disconnectAll() {
        queue.async { [weak self] in
            self?.connections.forEach { $0.close() }
            self?.connections.removeAll()
            self?.configuredRelays.removeAll()
            DispatchQueue.main.async {
                self?.connectedCount = 0
                self?.relayStatusByURL.removeAll()
            }
        }
    }

    // MARK: - Saving battery in the background
    // With the screen locked only the sound plays on. Keeping every relay open for that wakes the
    // phone's radio all the time, so the connections rest. A request made meanwhile (the next page
    // of clips) opens them again for a moment.

    private var inBackground = false
    private var isResting = false
    private var wokeAt = Date.distantPast
    private var restWork: DispatchWorkItem?

    func setInBackground(_ value: Bool) {
        queue.async { [weak self] in
            guard let self, self.inBackground != value else { return }
            self.inBackground = value
            if value {
                self.scheduleRest(after: 20)
            } else {
                self.restWork?.cancel()
                self.wake()
                // iOS may have cut the connections meanwhile: open them now, not after the usual wait.
                self.connections.filter { !$0.isConnected }.forEach { $0.connect() }
            }
        }
    }

    /// Must run on `queue`, like the two below.
    private func scheduleRest(after seconds: TimeInterval) {
        restWork?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.rest() }
        restWork = work
        queue.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    private func rest() {
        guard inBackground, !isResting else { return }
        guard pendingQueries.isEmpty, pendingCoordinatedQueries.isEmpty, pendingPublishes.isEmpty else {
            scheduleRest(after: 5)
            return
        }
        isResting = true
        connections.forEach { $0.disconnect() }
        let statuses = Dictionary(connections.map { ($0.url.absoluteString, false) }, uniquingKeysWith: { a, _ in a })
        DispatchQueue.main.async {
            self.connectedCount = 0
            self.relayStatusByURL = statuses
        }
    }

    private func wake() {
        guard isResting else { return }
        isResting = false
        wokeAt = Date()
        connections.forEach { $0.connect() }
    }

    /// Before a request: opens resting connections and gives them a moment to answer.
    private func readyForRequest() async {
        let justWoken: Bool = await withCheckedContinuation { continuation in
            queue.async {
                self.wake()
                if self.inBackground { self.scheduleRest(after: 20) }
                continuation.resume(returning: self.wokeAt.timeIntervalSinceNow > -6)
            }
        }
        if justWoken { await waitForConnection() }
    }

    private func waitForConnection() async {
        for _ in 0..<24 {
            if queue.sync(execute: { connections.contains { $0.isConnected } }) { break }
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
    }

    // MARK: - Looking elsewhere

    /// Relays that collect everyone's profiles and follow lists, for accounts that started in
    /// another app and keep theirs on relays MiniPod doesn't use.
    static let indexRelays = ["wss://purplepag.es", "wss://indexer.coracle.social"]

    /// The same question, asked once on the index relays. Only for public lists.
    static func queryIndexRelays(_ filter: NostrFilter) async -> QueryResult {
        let pool = RelayPool()
        pool.connect(relays: indexRelays)
        defer { pool.disconnectAll() }
        // Asked too early, only the first relay to connect would answer.
        let all = pool.configuredHosts.count
        for _ in 0..<30 where pool.connectedCount < all { try? await Task.sleep(nanoseconds: 100_000_000) }
        return await pool.queryWithStatus(filters: [filter], timeout: 6)
    }

    // MARK: - One-Shot Query

    func query(
        filters: [NostrFilter],
        timeout: TimeInterval = 8.0,
        eoseQuorum: Double = 1.0
    ) async -> [NostrEvent] {
        await queryWithStatus(filters: filters, timeout: timeout, eoseQuorum: eoseQuorum).events
    }

    /// Same as `query`, but also reports whether a relay confirmed the result was complete.
    /// Use this before replacing data on relays, where a timeout must not look like "empty".
    func queryWithStatus(
        filters: [NostrFilter],
        timeout: TimeInterval = 8.0,
        eoseQuorum: Double = 1.0
    ) async -> QueryResult {
        await readyForRequest()
        return await withCheckedContinuation { continuation in
            let subId = "q-\(UUID().uuidString.prefix(8))"
            let quorum = min(max(eoseQuorum, 0.0), 1.0)

            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(returning: QueryResult(events: [], isComplete: false))
                    return
                }

                let ready = self.connections.filter { $0.isConnected }

                if ready.isEmpty {
                    // No relays connected yet — buffer and wait for first connection
                    self.bufferedREQs.append(BufferedREQ(id: subId, filters: filters))
                    self.pendingQueries[subId] = PendingQuery(
                        filters: filters,
                        totalRelays: 1,
                        quorumFraction: quorum,
                        continuation: continuation
                    )
                } else {
                    self.pendingQueries[subId] = PendingQuery(
                        filters: filters,
                        asked: Set(ready.map(\.url.absoluteString)),
                        totalRelays: ready.count,
                        quorumFraction: quorum,
                        continuation: continuation
                    )
                    for conn in ready {
                        conn.sendREQ(id: subId, filters: filters)
                    }
                }

                // Timeout safety net
                DispatchQueue.global().asyncAfter(deadline: .now() + timeout) { [weak self] in
                    self?.queue.async { self?.finishQuery(subId: subId) }
                }
            }
        }
    }

    /// Feed-specific query path: each relay gets its own subscription id so EOSE
    /// can be counted by relay. Results are only released after a quorum of relays
    /// sends EOSE or the hard timeout fires.
    func queryCoordinated(
        filters: [NostrFilter],
        timeout: TimeInterval = 1.5,
        eoseQuorum: Double = 0.6,
        hosts: Set<String>? = nil
    ) async -> [NostrEvent] {
        await readyForRequest()
        return await withCheckedContinuation { continuation in
            let queryId = "fq-\(UUID().uuidString.prefix(8))"

            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(returning: [])
                    return
                }

                let ready = self.connections.filter { $0.isConnected && Self.relay($0, isIn: hosts) }
                self.pendingCoordinatedQueries[queryId] = PendingCoordinatedQuery(
                    filters: filters,
                    totalRelays: max(ready.count, 1),
                    quorumFraction: min(max(eoseQuorum, 0.0), 1.0),
                    hosts: hosts,
                    continuation: continuation
                )

                if ready.isEmpty {
                    self.bufferedCoordinatedREQs.append(BufferedCoordinatedREQ(queryId: queryId))
                } else {
                    self.openCoordinatedSubscriptions(queryId: queryId, relays: ready)
                }

                DispatchQueue.global().asyncAfter(deadline: .now() + timeout) { [weak self] in
                    self?.queue.async {
                        self?.finishCoordinatedQuery(queryId: queryId)
                    }
                }
            }
        }
    }

    // MARK: - Live Subscription

    /// Opens a live subscription. `hosts` limits it to those relays (nil = every relay), for
    /// high-volume filters that would be a firehose on the busiest relays.
    func subscribe(
        id: String,
        filters: [NostrFilter],
        hosts: Set<String>? = nil,
        onEvent: @escaping (NostrEvent) -> Void
    ) {
        queue.async { [weak self] in
            guard let self else { return }
            self.liveSubscriptions[id] = LiveSubscription(filters: filters, hosts: hosts, onEvent: onEvent)
            for conn in self.connections where conn.isConnected && Self.relay(conn, isIn: hosts) {
                conn.sendREQ(id: id, filters: filters)
            }
        }
    }

    func unsubscribe(_ id: String) {
        queue.async { [weak self] in
            guard let self else { return }
            self.liveSubscriptions.removeValue(forKey: id)
            for conn in self.connections where conn.isConnected {
                conn.sendCLOSE(subscriptionId: id)
            }
        }
    }

    // MARK: - Publish

    /// Sends an event without waiting to find out whether any relay accepted it. Only for
    /// low-stakes actions such as reactions. Use `publishConfirmed` when the user would lose
    /// something if the event never arrived.
    func publish(event: NostrEvent) {
        queue.async { [weak self] in
            self?.rememberSent(event)
            self?.connections.filter { $0.isConnected }.forEach { $0.sendEVENT(event) }
        }
    }

    /// Events sent in the last few minutes. A relay that was reconnecting when one went out gets
    /// it on connecting; otherwise it would keep, say, a like whose deletion it never saw.
    /// Sending a relay an event it already has is harmless.
    private func rememberSent(_ event: NostrEvent) {
        let now = Date()
        recentlySent.removeAll { now.timeIntervalSince($0.at) > 600 }
        recentlySent.append((event: event, at: now))
        if recentlySent.count > 30 { recentlySent.removeFirst() }
    }

    /// Sends an event and returns true once at least one relay accepts it. Returns false if
    /// every relay rejects it, none is connected, or `timeout` passes with no acceptance.
    func publishConfirmed(event: NostrEvent, timeout: TimeInterval = 10) async -> Bool {
        await readyForRequest()
        // Coming back from a signer app, the connections may still be opening.
        await waitForConnection()
        return await withCheckedContinuation { continuation in
            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(returning: false)
                    return
                }
                let ready = self.connections.filter { $0.isConnected }
                guard !ready.isEmpty else {
                    continuation.resume(returning: false)
                    return
                }
                self.rememberSent(event)
                self.pendingPublishes[event.id] = PendingPublish(expected: ready.count, continuation: continuation)
                ready.forEach { $0.sendEVENT(event) }

                DispatchQueue.global().asyncAfter(deadline: .now() + timeout) { [weak self] in
                    self?.queue.async {
                        self?.pendingPublishes.removeValue(forKey: event.id)?.continuation.resume(returning: false)
                    }
                }
            }
        }
    }

    private func openCoordinatedSubscriptions(queryId: String, relays: [RelayConnection]) {
        guard var query = pendingCoordinatedQueries[queryId], !query.finished else { return }
        query.totalRelays = max(relays.count, 1)

        for (index, relay) in relays.enumerated() {
            let subId = "\(queryId)-\(index)"
            query.subIds.insert(subId)
            coordinatedSubIdToQueryId[subId] = queryId
            relay.sendREQ(id: subId, filters: query.filters)
        }

        pendingCoordinatedQueries[queryId] = query
    }

    /// How long a query keeps listening after a quorum of relays has answered. Relays that
    /// don't hold the data answer "nothing" fastest, so stopping at the quorum itself cut off
    /// the slightly slower relays that did hold it (a profile or clip on only one or two relays).
    private static let quorumGrace: TimeInterval = 0.6

    private func scheduleGraceFinish(_ finish: @escaping () -> Void) {
        DispatchQueue.global().asyncAfter(deadline: .now() + Self.quorumGrace) { [weak self] in
            self?.queue.async(execute: finish)
        }
    }

    private func finishQuery(subId: String) {
        guard var q = pendingQueries[subId], !q.finished else { return }
        q.finished = true
        pendingQueries.removeValue(forKey: subId)
        bufferedREQs.removeAll { $0.id == subId }
        // Tell every relay to close this subscription — prevents "too many REQs"
        for conn in connections where conn.isConnected {
            conn.sendCLOSE(subscriptionId: subId)
        }
        q.continuation.resume(returning: q.result(relaysInUse: connections.count))
    }

    private func finishCoordinatedQuery(queryId: String) {
        guard var query = pendingCoordinatedQueries[queryId], !query.finished else { return }
        query.finished = true
        pendingCoordinatedQueries.removeValue(forKey: queryId)
        bufferedCoordinatedREQs.removeAll { $0.queryId == queryId }

        for subId in query.subIds {
            coordinatedSubIdToQueryId.removeValue(forKey: subId)
        }

        for conn in connections where conn.isConnected {
            for subId in query.subIds {
                conn.sendCLOSE(subscriptionId: subId)
            }
        }

        query.continuation.resume(returning: Array(query.eventsById.values))
    }
}

// MARK: - RelayConnectionDelegate

extension RelayPool: RelayConnectionDelegate {

    func relayDidConnect(_ relay: RelayConnection) {
        queue.async { [weak self] in
            guard let self else { return }
            let count = self.connections.filter { $0.isConnected }.count
            poolLog.info("[RelayPool] connected \(relay.url.host ?? "", privacy: .public) (\(count)/\(self.connections.count))")
            let relayURL = relay.url.absoluteString
            DispatchQueue.main.async {
                self.connectedCount = count
                self.relayStatusByURL[relayURL] = true
            }

            for sent in self.recentlySent where Date().timeIntervalSince(sent.at) <= 600 {
                relay.sendEVENT(sent.event)
            }

            // Fire any REQs that were buffered while connecting
            let connectedRelays = self.connections.filter { $0.isConnected }
            let toFire = self.bufferedREQs
            self.bufferedREQs.removeAll()
            for req in toFire {
                if var q = self.pendingQueries[req.id] {
                    // Now we know how many relays are available
                    q.totalRelays = max(connectedRelays.count, 1)
                    q.asked = Set(connectedRelays.map(\.url.absoluteString))
                    self.pendingQueries[req.id] = q
                }
                for conn in connectedRelays {
                    conn.sendREQ(id: req.id, filters: req.filters)
                }
            }

            let coordinatedToFire = self.bufferedCoordinatedREQs
            self.bufferedCoordinatedREQs.removeAll()
            for req in coordinatedToFire {
                let hosts = self.pendingCoordinatedQueries[req.queryId]?.hosts
                let allowed = connectedRelays.filter { Self.relay($0, isIn: hosts) }
                if allowed.isEmpty {
                    // None of this query's relays are up yet: keep waiting for them.
                    self.bufferedCoordinatedREQs.append(req)
                } else {
                    self.openCoordinatedSubscriptions(queryId: req.queryId, relays: allowed)
                }
            }

            // Late-join: a relay that finished connecting mid-query gets the in-flight REQs
            // too. Without this, a query fired while only 1–2 relays were up never sees the
            // relays that connect a moment later — the cold-start "feed starts hours / days
            // back" bug. Queries just fired from the buffers above already reached this relay.
            let justFired = Set(toFire.map(\.id))
            for (subId, var q) in self.pendingQueries where !q.finished && !justFired.contains(subId) {
                q.totalRelays += 1
                q.asked.insert(relay.url.absoluteString)
                self.pendingQueries[subId] = q
                relay.sendREQ(id: subId, filters: q.filters)
            }
            let justFiredCoordinated = Set(coordinatedToFire.map(\.queryId))
            for (queryId, var q) in self.pendingCoordinatedQueries
            where !q.finished && !justFiredCoordinated.contains(queryId) && Self.relay(relay, isIn: q.hosts) {
                let subId = "\(queryId)-\(q.subIds.count)"
                q.subIds.insert(subId)
                q.totalRelays += 1
                self.pendingCoordinatedQueries[queryId] = q
                self.coordinatedSubIdToQueryId[subId] = queryId
                relay.sendREQ(id: subId, filters: q.filters)
            }

            // Re-subscribe live streams on every reconnect.
            // Some relays silently drop older subscriptions after reconnect.
            for (subId, subscription) in self.liveSubscriptions where Self.relay(relay, isIn: subscription.hosts) {
                relay.sendREQ(id: subId, filters: subscription.filters)
            }
        }
    }

    func relayDidDisconnect(_ relay: RelayConnection, error: Error?) {
        queue.async { [weak self] in
            guard let self else { return }
            let stillManaged = self.connections.contains { $0 === relay }
            let count = self.connections.filter { $0.isConnected }.count
            poolLog.debug("[RelayPool] disconnected \(relay.url.host ?? "", privacy: .public) (\(count)/\(self.connections.count))")
            let relayURL = relay.url.absoluteString
            DispatchQueue.main.async {
                self.connectedCount = count
                self.relayStatusByURL[relayURL] = false
            }

            // A relay dropped mid-query. Reduce expected EOSE count so queries
            // can complete as soon as the remaining relays finish.
            let pendingIds = Array(self.pendingQueries.keys)
            for subId in pendingIds {
                guard var q = self.pendingQueries[subId], !q.finished else { continue }
                if q.totalRelays > 1 {
                    q.totalRelays -= 1
                }
                if q.eoseCount >= q.eoseThreshold {
                    q.finished = true
                    self.pendingQueries.removeValue(forKey: subId)
                    q.continuation.resume(returning: q.result(relaysInUse: self.connections.count))
                } else {
                    self.pendingQueries[subId] = q
                }
            }

            let coordinatedIds = Array(self.pendingCoordinatedQueries.keys)
            for queryId in coordinatedIds {
                guard var q = self.pendingCoordinatedQueries[queryId], !q.finished,
                      Self.relay(relay, isIn: q.hosts) else { continue }
                if q.totalRelays > 1 {
                    q.totalRelays -= 1
                }
                if q.eoseSubIds.count >= q.eoseThreshold {
                    self.finishCoordinatedQuery(queryId: queryId)
                } else {
                    self.pendingCoordinatedQueries[queryId] = q
                }
            }

            guard stillManaged else { return }
            // Reconnect with exponential back-off (5s → 10s → 20s → 40s → 60s cap).
            let delay = relay.reconnectDelay
            self.queue.asyncAfter(deadline: .now() + delay) { [weak self, weak relay] in
                guard let self, !self.isResting else { return }
                relay?.connect()
            }
        }
    }

    func relay(_ relay: RelayConnection, didReceiveEvent event: NostrEvent, subscriptionId: String) {
        queue.async { [weak self] in
            guard let self else { return }

            // One-shot queries: deduplicate per-query so the same event from multiple
            // relays isn't counted twice, but different queries can receive the same event.
            // Only events that fit the request count: a relay can send anything.
            if var q = self.pendingQueries[subscriptionId], !q.finished, q.filters.match(event) {
                if q.seenIds.insert(event.id).inserted {
                    q.results.append(event)
                }
                self.pendingQueries[subscriptionId] = q
            }

            if let queryId = self.coordinatedSubIdToQueryId[subscriptionId],
               var q = self.pendingCoordinatedQueries[queryId],
               !q.finished, q.filters.match(event) {
                q.eventsById[event.id] = event
                self.pendingCoordinatedQueries[queryId] = q
            }

            // Live subscriptions: deduplicate globally so the same event isn't
            // dispatched more than once across all open subscriptions.
            if let subscription = self.liveSubscriptions[subscriptionId], subscription.filters.match(event) {
                guard self.markSeen("\(subscriptionId):\(event.id)") else { return }
                DispatchQueue.main.async { subscription.onEvent(event) }
            }
        }
    }

    func relay(_ relay: RelayConnection, didReceiveOK eventId: String, accepted: Bool, message: String) {
        queue.async { [weak self] in
            guard let self, var publish = self.pendingPublishes[eventId] else { return }
            if accepted {
                self.pendingPublishes.removeValue(forKey: eventId)
                publish.continuation.resume(returning: true)
                return
            }
            publish.replied += 1
            if publish.replied >= publish.expected {
                self.pendingPublishes.removeValue(forKey: eventId)
                publish.continuation.resume(returning: false)
            } else {
                self.pendingPublishes[eventId] = publish
            }
        }
    }

    func relay(_ relay: RelayConnection, didReceiveEOSE subId: String) { finished(relay, subId: subId, refused: false) }
    func relay(_ relay: RelayConnection, didRefuse subId: String) { finished(relay, subId: subId, refused: true) }

    /// A relay is done with a request. One that refused isn't waited for, but hasn't answered either.
    private func finished(_ relay: RelayConnection, subId: String, refused: Bool) {
        queue.async { [weak self] in
            guard let self else { return }

            if let queryId = self.coordinatedSubIdToQueryId[subId],
               var q = self.pendingCoordinatedQueries[queryId],
               !q.finished {
                q.eoseSubIds.insert(subId)
                if q.eoseSubIds.count >= q.totalRelays {
                    self.pendingCoordinatedQueries[queryId] = q
                    self.finishCoordinatedQuery(queryId: queryId)
                } else if q.eoseSubIds.count >= q.eoseThreshold, !q.graceScheduled {
                    q.graceScheduled = true
                    self.pendingCoordinatedQueries[queryId] = q
                    self.scheduleGraceFinish { [weak self] in self?.finishCoordinatedQuery(queryId: queryId) }
                } else {
                    self.pendingCoordinatedQueries[queryId] = q
                }
                return
            }

            guard var q = self.pendingQueries[subId],
                  !q.finished else { return }

            let url = relay.url.absoluteString
            // Counted once per relay: a relay that says "done" twice can't end the query early.
            guard !q.answered.contains(url), !q.refused.contains(url) else { return }
            if refused { q.refused.insert(url) } else { q.answered.insert(url) }
            q.eoseCount = q.answered.count + q.refused.count
            if q.eoseCount >= q.totalRelays {
                self.pendingQueries[subId] = q
                self.finishQuery(subId: subId)
            } else if q.eoseCount >= q.eoseThreshold, !q.graceScheduled {
                q.graceScheduled = true
                self.pendingQueries[subId] = q
                self.scheduleGraceFinish { [weak self] in self?.finishQuery(subId: subId) }
            } else {
                self.pendingQueries[subId] = q
            }
        }
    }
}
