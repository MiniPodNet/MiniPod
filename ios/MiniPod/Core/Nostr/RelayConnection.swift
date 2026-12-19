import Foundation
import os

private let log = Logger(
    subsystem: Bundle.main.bundleIdentifier ?? "net.minipod.ios",
    category: "Relay"
)

private enum RelayConnectionError: LocalizedError {
    case connectTimeout

    var errorDescription: String? {
        switch self {
        case .connectTimeout:
            return "WebSocket connect timeout"
        }
    }
}

// MARK: - Relay Connection Delegate

protocol RelayConnectionDelegate: AnyObject {
    func relay(_ relay: RelayConnection, didReceiveEvent event: NostrEvent, subscriptionId: String)
    func relay(_ relay: RelayConnection, didReceiveEOSE: String)
    /// The relay won't answer this request. By default the same as having nothing more to send.
    func relay(_ relay: RelayConnection, didRefuse subId: String)
    func relay(_ relay: RelayConnection, didReceiveOK eventId: String, accepted: Bool, message: String)
    func relayDidConnect(_ relay: RelayConnection)
    func relayDidDisconnect(_ relay: RelayConnection, error: Error?)
}

extension RelayConnectionDelegate {
    func relay(_ relay: RelayConnection, didRefuse subId: String) { self.relay(relay, didReceiveEOSE: subId) }
}

// MARK: - RelayConnection
// One WebSocket to one relay, with keepalive pings and single-shot disconnect reporting.
// All socket state is confined to `stateQueue`, which is also the URLSession delegate
// queue. Only the `isConnected` and `reconnectDelay` values are read from other threads.

final class RelayConnection: NSObject, URLSessionWebSocketDelegate {
    let url: URL
    weak var delegate: RelayConnectionDelegate?
    // Pool-wide cache so an event already verified via another relay skips the Schnorr check.
    var verifiedIds: EventVerificationCache?

    private let stateQueue = DispatchQueue(label: "net.minipod.relayconnection", qos: .userInitiated)
    private let lock = NSLock()
    private var connected = false
    private var consecutiveFailures = 0

    var isConnected: Bool {
        lock.lock(); defer { lock.unlock() }
        return connected
    }

    private lazy var session: URLSession = {
        let delegateQueue = OperationQueue()
        delegateQueue.underlyingQueue = stateQueue
        delegateQueue.maxConcurrentOperationCount = 1
        return URLSession(configuration: .default, delegate: self, delegateQueue: delegateQueue)
    }()
    private var task: URLSessionWebSocketTask?
    private var pingTimer: DispatchSourceTimer?
    private var connectTimeoutTimer: DispatchSourceTimer?
    private var isManualDisconnect = false
    private var didReportDisconnect = false

    /// Exponential backoff (5s to 60s) with jitter, so a relay restart doesn't trigger
    /// synchronized reconnect waves from every client.
    var reconnectDelay: TimeInterval {
        lock.lock()
        let failures = consecutiveFailures
        lock.unlock()
        let backoff = min(5.0 * pow(2.0, Double(failures)), 60.0)
        return backoff / 2 + Double.random(in: 0...(backoff / 2))
    }

    init(url: URL) {
        self.url = url
        super.init()
    }

    // MARK: - Connect

    func connect() {
        stateQueue.async { [weak self] in
            guard let self else { return }
            self.isManualDisconnect = false
            self.didReportDisconnect = false
            guard !self.isConnected else { return }

            self.stopConnectTimeout()
            self.stopPingLoop()
            self.task?.cancel(with: .goingAway, reason: nil)

            let newTask = self.session.webSocketTask(with: self.url)
            self.task = newTask
            self.receiveLoop(for: newTask)
            newTask.resume()
            self.startConnectTimeout(for: newTask)
        }
    }

    func disconnect() {
        stateQueue.async { [weak self] in
            self?.shutDownSocket()
        }
    }

    /// Permanently closes this connection. URLSession holds its delegate strongly, so a
    /// connection that is being discarded must invalidate its session or it never deallocates.
    func close() {
        stateQueue.async { [self] in
            shutDownSocket()
            session.invalidateAndCancel()
        }
    }

    private func shutDownSocket() {
        isManualDisconnect = true
        didReportDisconnect = true
        setConnected(false)
        stopConnectTimeout()
        stopPingLoop()
        task?.cancel(with: .normalClosure, reason: nil)
        task = nil
    }

    // MARK: - Send NIP-01 Messages

    func sendREQ(id: String, filters: [NostrFilter]) {
        var message: [Any] = ["REQ", id]
        for filter in filters {
            guard let data = try? JSONEncoder().encode(filter),
                  let object = try? JSONSerialization.jsonObject(with: data) else { continue }
            message.append(object)
        }
        send(message)
    }

    func sendCLOSE(subscriptionId: String) {
        send(["CLOSE", subscriptionId])
    }

    /// NIP-42: called with the relay's challenge. Only set by code that can answer it.
    var onAuthChallenge: ((String) -> Void)?

    /// NIP-42: sends a signed kind 22242 event answering the relay's challenge.
    func sendAUTH(_ event: NostrEvent) {
        guard let data = try? JSONEncoder().encode(event),
              let object = try? JSONSerialization.jsonObject(with: data) else { return }
        send(["AUTH", object])
    }

    func sendEVENT(_ event: NostrEvent) {
        guard let data = try? JSONEncoder().encode(event),
              let object = try? JSONSerialization.jsonObject(with: data) else { return }
        send(["EVENT", object])
    }

    // MARK: - Private

    private func send(_ message: [Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: message, options: [.withoutEscapingSlashes]),
              let text = String(data: data, encoding: .utf8) else { return }
        stateQueue.async { [weak self] in
            guard let self, self.isConnected, let task = self.task else { return }
            task.send(.string(text)) { [host = self.url.host ?? ""] error in
                if let error {
                    log.error("[Relay:\(host, privacy: .private)] send error: \(error.localizedDescription, privacy: .private)")
                }
            }
        }
    }

    private func setConnected(_ value: Bool) {
        lock.lock()
        connected = value
        if value { consecutiveFailures = 0 }
        lock.unlock()
    }

    private func receiveLoop(for webSocketTask: URLSessionWebSocketTask) {
        webSocketTask.receive { [weak self] result in
            guard let self, webSocketTask === self.task else { return }
            switch result {
            case .success(let message):
                if case .string(let text) = message {
                    self.handleMessage(text)
                }
                self.receiveLoop(for: webSocketTask)
            case .failure(let error):
                self.reportDisconnect(error: error)
            }
        }
    }

    private func reportDisconnect(error: Error?) {
        guard !isManualDisconnect, !didReportDisconnect else { return }

        didReportDisconnect = true
        lock.lock()
        connected = false
        consecutiveFailures += 1
        lock.unlock()
        stopConnectTimeout()
        stopPingLoop()

        if let error {
            log.debug("[Relay:\(self.url.host ?? "", privacy: .private)] disconnected: \(error.localizedDescription, privacy: .private)")
        }

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.delegate?.relayDidDisconnect(self, error: error)
        }
    }

    private func startConnectTimeout(for webSocketTask: URLSessionWebSocketTask) {
        stopConnectTimeout()

        let timer = DispatchSource.makeTimerSource(queue: stateQueue)
        timer.schedule(deadline: .now() + 12.0)
        timer.setEventHandler { [weak self, weak webSocketTask] in
            guard let self, let webSocketTask,
                  webSocketTask === self.task,
                  !self.isConnected,
                  !self.isManualDisconnect else { return }
            webSocketTask.cancel(with: .goingAway, reason: nil)
            self.reportDisconnect(error: RelayConnectionError.connectTimeout)
        }
        connectTimeoutTimer = timer
        timer.resume()
    }

    private func stopConnectTimeout() {
        connectTimeoutTimer?.cancel()
        connectTimeoutTimer = nil
    }

    private func startPingLoop() {
        stopPingLoop()

        let timer = DispatchSource.makeTimerSource(queue: stateQueue)
        timer.schedule(deadline: .now() + 12, repeating: 20)
        timer.setEventHandler { [weak self] in
            self?.sendPing()
        }
        pingTimer = timer
        timer.resume()
    }

    private func stopPingLoop() {
        pingTimer?.cancel()
        pingTimer = nil
    }

    private func sendPing() {
        guard isConnected, !isManualDisconnect, let task else { return }
        task.sendPing { [weak self] error in
            guard let self, let error else { return }
            self.stateQueue.async { self.reportDisconnect(error: error) }
        }
    }

    private func handleMessage(_ text: String) {
        guard let data = text.data(using: .utf8),
              let array = try? JSONSerialization.jsonObject(with: data) as? [Any],
              let type = array.first as? String else { return }

        switch type {
        case "EVENT":
            guard array.count >= 3,
                  let subId = array[1] as? String,
                  let eventData = try? JSONSerialization.data(withJSONObject: array[2]),
                  let event = try? JSONDecoder().decode(NostrEvent.self, from: eventData) else { return }

            // Relays are untrusted: drop events whose id/signature don't check out.
            guard event.isValid(verifiedIds: verifiedIds) else {
                log.error("[Relay:\(self.url.host ?? "", privacy: .private)] dropped event with invalid id/signature (kind \(event.kind))")
                return
            }
            // Reject events dated more than 15 minutes ahead, so forged events can't pin
            // themselves to the top of time-sorted feeds.
            guard event.created_at >= 0, event.created_at <= Int(Date().timeIntervalSince1970) + 900 else { return }

            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.delegate?.relay(self, didReceiveEvent: event, subscriptionId: subId)
            }

        case "EOSE":
            guard array.count >= 2, let subId = array[1] as? String else { return }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.delegate?.relay(self, didReceiveEOSE: subId)
            }

        case "OK":
            guard array.count >= 3,
                  let eventId = array[1] as? String,
                  let accepted = array[2] as? Bool else { return }
            let message = array[safe: 3] as? String ?? ""
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.delegate?.relay(self, didReceiveOK: eventId, accepted: accepted, message: message)
            }

        case "AUTH":
            // NIP-42: the relay asks us to prove who we are before it accepts some messages.
            guard array.count >= 2, let challenge = array[1] as? String else { return }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.onAuthChallenge?(challenge)
            }

        case "CLOSED":
            // NIP-01: the relay refuses this subscription. Count it as end-of-stream so
            // the relay isn't waited on until the query times out.
            guard array.count >= 2, let subId = array[1] as? String else { return }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.delegate?.relay(self, didRefuse: subId)
            }

        default:
            break
        }
    }

    // MARK: - URLSessionWebSocketDelegate

    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        guard webSocketTask === task else { return }
        setConnected(true)
        didReportDisconnect = false
        stopConnectTimeout()
        startPingLoop()
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.delegate?.relayDidConnect(self)
        }
    }

    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        guard webSocketTask === task else { return }
        reportDisconnect(error: nil)
    }

    func urlSession(_ session: URLSession, task sessionTask: URLSessionTask, didCompleteWithError error: Error?) {
        guard sessionTask === task, let error else { return }
        reportDisconnect(error: error)
    }
}

// MARK: - Array Safe Subscript

extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}
