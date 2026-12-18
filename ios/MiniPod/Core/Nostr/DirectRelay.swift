import Foundation
import secp256k1

// MARK: - One-off talks with chosen relays
// Private notes must go only to each receiver's own inbox relays (their kind 10050 list), not
// to every relay the app is connected to. DirectRelay opens short-lived connections to the
// relays named, does one publish or one query, and closes them again.
//
// Many inbox relays (auth.nostr1.com, inbox.nostr.wine…) ask the client to log in first
// (NIP-42). DirectRelay answers the relay's challenge and then repeats the publish or query:
// - publishing logs in with a fresh throwaway key, so the relay never learns who sent the note;
// - reading the user's own inbox logs in as the user, so those relays hand the notes to them only.

final class DirectRelay: NSObject, RelayConnectionDelegate {
    private enum Job {
        case publish(NostrEvent)
        case query([NostrFilter])
    }

    private let job: Job
    private let authSigner: EventSigner?
    private let lock = NSLock()
    private var connections: [RelayConnection] = []
    private var finishedRelays = Set<String>()
    private var acceptedRelays: [String] = []
    /// A relay finished answering the query (even with nothing to send).
    private var answered = false
    private var events: [String: NostrEvent] = [:]
    /// Relays we're logging in to: relay URL → id of our kind 22242 answer.
    private var authEvents: [String: String] = [:]
    private var finished = false
    private var onFinish: (() -> Void)?
    private var onAnswer: (([NostrEvent]) -> Void)?
    private let subscriptionId = "mp-direct-" + UUID().uuidString.prefix(8)

    private init(job: Job, authSigner: EventSigner?) {
        self.job = job
        self.authSigner = authSigner
    }

    /// Publishes `event` to each relay and returns the ones that accepted it. Relays that ask for
    /// a login get one from a throwaway key, never the user's.
    static func publish(_ event: NostrEvent, to urls: [String], timeout: TimeInterval = 10) async -> [String] {
        let runner = DirectRelay(job: .publish(event), authSigner: throwawaySigner())
        await runner.run(urls: urls, timeout: timeout)
        return runner.withLock { runner.acceptedRelays }
    }

    /// Runs one query on the relays named and returns every valid event found, once each.
    /// With `authAs`, relays that ask for a login get one from that key.
    static func query(_ filters: [NostrFilter], on urls: [String], timeout: TimeInterval = 8,
                      authAs: EventSigner? = nil) async -> [NostrEvent] {
        await queryIfAnswered(filters, on: urls, timeout: timeout, authAs: authAs) ?? []
    }

    /// Like `query`, but nil when no relay answered: "couldn't check", not "nothing there".
    /// `onAnswer` gets everything found so far each time a relay finishes, so one slow relay
    /// doesn't hold up what the others already sent.
    static func queryIfAnswered(_ filters: [NostrFilter], on urls: [String], timeout: TimeInterval = 8,
                                authAs: EventSigner? = nil,
                                onAnswer: (([NostrEvent]) -> Void)? = nil) async -> [NostrEvent]? {
        let runner = DirectRelay(job: .query(filters), authSigner: authAs)
        runner.onAnswer = onAnswer
        await runner.run(urls: urls, timeout: timeout)
        return runner.withLock { runner.answered || !runner.events.isEmpty ? Array(runner.events.values) : nil }
    }

    private static func throwawaySigner() -> EventSigner? {
        guard let key = try? secp256k1.Signing.PrivateKey() else { return nil }
        return LocalEventSigner(privateKeyBytes: Array(key.dataRepresentation),
                                publicKeyHex: NIP19.bytesToHex(key.publicKey.xonly.bytes))
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock(); defer { lock.unlock() }
        return body()
    }

    private func run(urls: [String], timeout: TimeInterval) async {
        var seen = Set<String>()
        let targets = urls.compactMap { raw -> URL? in
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard seen.insert(trimmed).inserted, trimmed.hasPrefix("wss://") || trimmed.hasPrefix("ws://") else { return nil }
            return URL(string: trimmed)
        }
        guard !targets.isEmpty else { return }

        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            withLock {
                onFinish = { continuation.resume() }
                connections = targets.map { url in
                    let connection = RelayConnection(url: url)
                    connection.delegate = self
                    connection.onAuthChallenge = { [weak self, weak connection] challenge in
                        guard let self, let connection else { return }
                        self.answer(challenge, on: connection)
                    }
                    return connection
                }
            }
            withLock { connections }.forEach { $0.connect() }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) { [weak self] in self?.finish() }
        }
    }

    /// NIP-42: sign the challenge and send it; the job is repeated once the relay accepts.
    private func answer(_ challenge: String, on relay: RelayConnection) {
        guard let authSigner else { return }
        let url = relay.url.absoluteString
        guard withLock({ authEvents[url] == nil && !finished }) else { return }
        withLock { authEvents[url] = "" }   // pending, so EOSE/CLOSED meanwhile isn't the end
        Task {
            let unsigned = UnsignedEvent(pubkey: authSigner.publicKey, created_at: Int(Date().timeIntervalSince1970),
                                         kind: 22242, tags: [["relay", url], ["challenge", challenge]], content: "")
            guard let signed = try? await authSigner.sign(event: unsigned) else {
                withLock { authEvents[url] = nil }
                markDone(relay)
                return
            }
            withLock { authEvents[url] = signed.id }
            relay.sendAUTH(signed)
        }
    }

    private func sendJob(on relay: RelayConnection) {
        switch job {
        case .publish(let event): relay.sendEVENT(event)
        case .query(let filters): relay.sendREQ(id: subscriptionId, filters: filters)
        }
    }

    private func isLoggingIn(_ relay: RelayConnection) -> Bool {
        withLock { authEvents[relay.url.absoluteString] != nil }
    }

    private func markDone(_ relay: RelayConnection) {
        let allDone = withLock { () -> Bool in
            finishedRelays.insert(relay.url.absoluteString)
            return finishedRelays.count >= connections.count
        }
        if allDone { finish() }
    }

    private func finish() {
        let (callback, toClose) = withLock { () -> ((() -> Void)?, [RelayConnection]) in
            guard !finished else { return (nil, []) }
            finished = true
            let callback = onFinish
            onFinish = nil
            return (callback, connections)
        }
        for connection in toClose {
            if case .query = job { connection.sendCLOSE(subscriptionId: subscriptionId) }
            connection.delegate = nil
            connection.onAuthChallenge = nil
            connection.close()
        }
        callback?()
    }

    // MARK: RelayConnectionDelegate

    func relayDidConnect(_ relay: RelayConnection) {
        sendJob(on: relay)
    }

    func relayDidDisconnect(_ relay: RelayConnection, error: Error?) {
        // A relay that fails is done; RelayConnection would otherwise keep retrying it.
        relay.delegate = nil
        relay.close()
        markDone(relay)
    }

    func relay(_ relay: RelayConnection, didReceiveEvent event: NostrEvent, subscriptionId: String) {
        guard subscriptionId == self.subscriptionId, case .query(let filters) = job, filters.match(event) else { return }
        withLock { events[event.id] = event }
    }

    func relay(_ relay: RelayConnection, didReceiveEOSE subId: String) {
        guard subId == subscriptionId else { return }
        // A relay that closed the query to ask for a login isn't done yet.
        if isLoggingIn(relay) { return }
        let soFar = withLock { () -> [NostrEvent] in
            answered = true
            return Array(events.values)
        }
        onAnswer?(soFar)
        markDone(relay)
    }

    func relay(_ relay: RelayConnection, didReceiveOK eventId: String, accepted: Bool, message: String) {
        let url = relay.url.absoluteString
        // Our login answer: on success repeat the job, otherwise give up on this relay.
        if let authId = withLock({ authEvents[url] }), !authId.isEmpty, eventId == authId {
            withLock { authEvents[url] = nil }
            if accepted { sendJob(on: relay) } else { markDone(relay) }
            return
        }
        guard case .publish(let event) = job, event.id == eventId else { return }
        // "duplicate:" means the relay already has it, which is a success too.
        if accepted || message.lowercased().hasPrefix("duplicate") {
            withLock { acceptedRelays.append(url) }
            markDone(relay)
        } else if message.lowercased().hasPrefix("auth-required"), authSigner != nil {
            // The relay wants a login first; its challenge answer will resend the note.
            return
        } else {
            markDone(relay)
        }
    }
}
