import Foundation
import secp256k1
import UIKit
import os

// MARK: - NIP-46 Errors

enum NIP46Error: LocalizedError {
    case connectionFailed
    case authRequired(url: String)
    case timeout
    case signingFailed
    case invalidResponse
    case remoteError(String)

    /// The signer can't be reached now, so asking it again later can work.
    var signerIsAway: Bool {
        switch self {
        case .connectionFailed, .timeout, .authRequired: return true
        default: return false
        }
    }

    var errorDescription: String? {
        switch self {
        case .connectionFailed:       return "Couldn't reach your signer. Check the connection and try again."
        case .authRequired:           return "Your signer needs you to approve MiniPod first."
        case .timeout:                return "Your signer didn't answer. Open it, approve MiniPod, then try again."
        case .signingFailed:          return "Your signer couldn't sign that."
        case .invalidResponse:        return "Your signer sent an answer MiniPod doesn't understand."
        case .remoteError(let msg):   return "Your signer said: \(msg)"
        }
    }
}

// MARK: - NIP-46 Response model

private struct NIP46Response: Decodable {
    let id: String
    let result: String?
    let error: String?
}

// MARK: - NIP46Client
// Full NIP-46 Nostr Connect implementation.
// • Uses a local keypair for the encrypted channel, kept across launches once approved.
// • Communicates over kind-24133 events on a dedicated relay WebSocket.
// • Conforms to EventSigner so KeyManager can use it transparently.

final class NIP46Client: ObservableObject, EventSigner {

    // MARK: - ConnectionState

    enum ConnectionState: Equatable {
        case disconnected
        case connecting
        case connected
        case awaitingAuth(url: String)
    }

    // MARK: - Published

    @Published private(set) var connectionState: ConnectionState = .disconnected

    // MARK: - EventSigner — user's actual public key (filled after connect)

    private(set) var publicKey: String = ""

    // MARK: - Config

    /// The signer app's key: from the bunker:// link, or learned when a signer answers a
    /// nostrconnect:// invitation (empty until then).
    private(set) var remotePubkeyHex: String
    private(set) var relayURLs: [String]
    let connectSecret: String?

    /// Called when the signer wants the person to approve in a browser. The request keeps waiting
    /// for the answer, as NIP-46 asks. Without it, such a request fails.
    var onAuthURL: ((String) -> Void)?

    /// Once signed in: the signer's approval page opens in the browser, and the request waits for
    /// the yes (nsec.app and others ask there for each new kind of request).
    static func openApprovalPage(_ link: String) {
        guard let url = URL(string: link), url.scheme?.lowercased() == "https" else { return }
        Task { @MainActor in UIApplication.shared.open(url) }
    }

    /// What MiniPod publishes, so a signer can approve it all at once.
    // 443, 30443 and 10051: Marmot private groups (join keys and where they're kept).
    static let permissions = ([0, 3, 5, 6, 7, 13, 16, 443, 1222, 1984, 9734, 10003, 10050, 10051, 22242, 24242, 27235, 30000, 30078, 30443, 31338].map { "sign_event:\($0)" }
        // Private notes (NIP-17): sealing (kind 13) needs encryption by the signer, and reading old
        // NIP-04 messages needs it to decrypt them.
        + ["nip44_encrypt", "nip44_decrypt", "nip04_decrypt"]).joined(separator: ",")

    /// Waiting for a signer to answer a nostrconnect:// invitation.
    private var invitation: (secret: String, since: Int, answer: CheckedContinuation<Void, Error>)?
    private var foregroundObserver: NSObjectProtocol?
    /// Approving often means opening the signer app, and iOS drops this app's connections meanwhile.
    /// Coming back, they open again and pick up answers sent while it was away.
    private var returnObserver: NSObjectProtocol?

    // MARK: - Channel keypair

    private var clientPrivkeyBytes: [UInt8]
    private let clientPubkeyHex: String

    // MARK: - WebSocket
    // NIP-46 signers may be reachable on any of the relays listed in the bunker URI,
    // so we connect to all of them and broadcast requests to every open socket.

    private var sockets: [URLSessionWebSocketTask] = []
    private var urlSession: URLSession?
    private var subscriptionId = ""

    // MARK: - Pending continuations

    private var pendingRequests: [String: CheckedContinuation<String, Error>] = [:]
    private let queue = DispatchQueue(label: "net.minipod.nip46", qos: .userInitiated)

    // MARK: - Channel encryption scheme
    // The current NIP-46 spec requires NIP-44 for all payloads; NIP-44-only signers
    // (Aegis, Clave) cannot even read a NIP-04 request, so NIP-44 must be the default.
    // We mirror whichever scheme the signer's first decryptable reply used, which keeps
    // legacy NIP-04 signers working. Guarded by `queue`. Mirrors Android Nip46Client.
    private enum ChannelEncryption { case nip04, nip44 }
    private var channelEncryption: ChannelEncryption = .nip44

    private static let log = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "net.minipod",
        category: "NIP46"
    )

    // MARK: - Init

    var clientPrivkeyHex: String { NIP19.bytesToHex(clientPrivkeyBytes) }

    init(remotePubkeyHex: String, relayURLs: [String], connectSecret: String?, clientPrivkey: [UInt8]? = nil) throws {
        self.remotePubkeyHex = remotePubkeyHex
        self.relayURLs = relayURLs
        self.connectSecret = connectSecret

        let channelKey = try clientPrivkey.map { try secp256k1.Signing.PrivateKey(dataRepresentation: Data($0)) }
            ?? secp256k1.Signing.PrivateKey()
        clientPrivkeyBytes = Array(channelKey.dataRepresentation)
        clientPubkeyHex = NIP19.bytesToHex(channelKey.publicKey.xonly.bytes)
        returnObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main
        ) { [weak self] _ in
            guard let self, !self.remotePubkeyHex.isEmpty, self.clientPrivkeyBytes.count == 32 else { return }
            self.reopenSockets()
        }
    }

    deinit { if let returnObserver { NotificationCenter.default.removeObserver(returnObserver) } }

    // MARK: - Connect

    func connect() async throws {
        guard !relayURLs.compactMap({ URL(string: $0) }).isEmpty else {
            throw NIP46Error.connectionFailed
        }

        DispatchQueue.main.async { self.connectionState = .connecting }
        openSockets()

        // ── Step 1: connect ──────────────────────────────────────────────────
        // Per NIP-46 the first param is the remote-signer pubkey (from the bunker://
        // URI), not our channel key — strict signers (Aegis, Clave) reject
        // the request otherwise. Wait generously: interactive signers only ack after
        // the user approves the connection on the signer device.
        let connectId = UUID().uuidString
        let metadata = #"{"name":"MiniPod","url":"https://minipod.net"}"#
        let params = [remotePubkeyHex, connectSecret ?? "", Self.permissions, metadata]
        let connectJSON = buildRequest(id: connectId, method: "connect", params: params)
        try sendEncryptedEvent(json: connectJSON)

        _ = try await waitForResponse(id: connectId, timeout: 120)
        try await finishConnecting()
    }

    /// Asks who the account is, and which relays the signer prefers.
    private func finishConnecting() async throws {
        let pubkeyReqId = UUID().uuidString
        let pubkeyJSON  = buildRequest(id: pubkeyReqId, method: "get_public_key", params: [])
        try sendEncryptedEvent(json: pubkeyJSON)
        let userPubkey = try await waitForResponse(id: pubkeyReqId, timeout: 20)
        guard userPubkey.count == 64, (try? NIP19.hexToBytes(userPubkey)) != nil else { throw NIP46Error.invalidResponse }

        publicKey = userPubkey.lowercased()
        await switchRelays()
        DispatchQueue.main.async { self.connectionState = .connected }
    }

    /// The signer decides where it listens (NIP-46). Older signers don't know the request, which is fine.
    private func switchRelays() async {
        let id = UUID().uuidString
        guard (try? sendEncryptedEvent(json: buildRequest(id: id, method: "switch_relays", params: []))) != nil,
              let answer = try? await waitForResponse(id: id, timeout: 3),
              let data = answer.data(using: .utf8),
              let relays = try? JSONDecoder().decode([String].self, from: data) else { return }
        let usable = relays.filter(RelayURLValidator.isAllowed)
        guard !usable.isEmpty, Set(usable) != Set(relayURLs) else { return }
        relayURLs = usable
        reopenSockets()
    }

    // MARK: - Signing in with a signer app (nostrconnect://)

    /// The invitation a signer app opens or scans. `secret` proves the answer is to this invitation.
    /// Without permissions it makes a smaller code to scan; the signer then asks as it goes.
    func invitationURI(secret: String, permissions: Bool = true) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        func escaped(_ text: String) -> String { text.addingPercentEncoding(withAllowedCharacters: allowed) ?? text }
        let relays = relayURLs.map { "relay=\(escaped($0))" }.joined(separator: "&")
        return "nostrconnect://\(clientPubkeyHex)?\(relays)&secret=\(escaped(secret))"
            + (permissions ? "&perms=\(escaped(Self.permissions))" : "") + "&name=MiniPod&url=\(escaped("https://minipod.net"))"
    }

    /// Listens until a signer accepts the invitation, then asks it who the account is.
    func waitForSigner(secret: String, timeout: TimeInterval = 300) async throws {
        DispatchQueue.main.async { self.connectionState = .connecting }
        // Approving happens in another app, so iOS may pause this one: ask for time to keep
        // listening, and listen again on the way back.
        let background = await MainActor.run { () -> BackgroundTime in
            let time = BackgroundTime()
            time.begin()
            return time
        }
        foregroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main
        ) { [weak self] _ in self?.reopenSockets() }
        defer {
            if let observer = foregroundObserver { NotificationCenter.default.removeObserver(observer) }
            foregroundObserver = nil
            Task { @MainActor in background.end() }
        }

        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            queue.sync { invitation = (secret, Int(Date().timeIntervalSince1970) - 10, continuation) }
            openSockets()
            Task {
                try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
                self.queue.async { self.endInvitation(.failure(NIP46Error.timeout)) }
            }
        }
        try await finishConnecting()
    }

    /// Must run on `queue`.
    private func endInvitation(_ result: Result<Void, Error>) {
        guard let waiting = invitation else { return }
        invitation = nil
        waiting.answer.resume(with: result)
    }

    /// A signed-in session written as a bunker:// link, for the next launch.
    var sessionURI: String {
        let relays = relayURLs.map { "relay=" + ($0.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? $0) }
        return "bunker://\(remotePubkeyHex)?" + relays.joined(separator: "&")
    }

    /// Tells the signer this session is over, then closes it.
    func endSession() {
        guard !publicKey.isEmpty else { disconnect(); return }
        try? sendEncryptedEvent(json: buildRequest(id: UUID().uuidString, method: "logout", params: []))
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { self.disconnect() }
    }

    private func reopenSockets() {
        let old = queue.sync { () -> [URLSessionWebSocketTask] in
            let current = sockets
            sockets = []
            return current
        }
        old.forEach { $0.cancel(with: .goingAway, reason: nil) }
        openSockets()
    }

    /// Continues a session the signer already approved, without a new connect handshake.
    func resume(userPubkey: String) {
        publicKey = userPubkey
        openSockets()
        DispatchQueue.main.async { self.connectionState = .connected }
    }

    private func openSockets() {
        let relayURLObjects = relayURLs.compactMap { URL(string: $0) }
        let session = urlSession ?? URLSession(configuration: .default)
        urlSession = session
        subscriptionId = "nip46-\(UUID().uuidString.prefix(8))"

        // Subscribe to kind-24133 events from the remote signer to our client pubkey
        var filter: [String: Any] = ["kinds": [24133], "#p": [clientPubkeyHex]]
        if remotePubkeyHex.isEmpty {
            // Whoever answers the invitation; also an answer sent while this app was paused.
            filter["since"] = queue.sync { invitation?.since } ?? Int(Date().timeIntervalSince1970)
        } else {
            filter["authors"] = [remotePubkeyHex]
            // Answers from the last two minutes too: the signer may have answered while the
            // connection was down (MiniPod paused while the person approved in the signer app).
            // Answers to nothing waiting are ignored.
            filter["since"] = Int(Date().timeIntervalSince1970) - 120
        }
        let reqString: String? = {
            guard let data = try? JSONSerialization.data(withJSONObject: ["REQ", subscriptionId, filter]) else { return nil }
            return String(data: data, encoding: .utf8)
        }()

        // Open a socket to every relay listed in the bunker URI; the signer may be on any of them.
        var opened: [URLSessionWebSocketTask] = []
        for relayURL in relayURLObjects {
            let task = session.webSocketTask(with: relayURL)
            opened.append(task)
        }
        queue.sync { self.sockets = opened }
        for task in opened {
            task.resume()
            if let reqString { task.send(.string(reqString)) { _ in } }
            receiveLoop(on: task)
        }
    }

    func disconnect() {
        let toClose = queue.sync { () -> [URLSessionWebSocketTask] in
            let s = self.sockets
            self.sockets = []
            return s
        }
        for socket in toClose { socket.cancel(with: .normalClosure, reason: nil) }
        urlSession?.invalidateAndCancel()
        urlSession = nil
        // Zero the ephemeral private key bytes in memory before releasing the array.
        for i in clientPrivkeyBytes.indices { clientPrivkeyBytes[i] = 0 }
        clientPrivkeyBytes = []
        // Fail any pending requests
        queue.async {
            for (_, cont) in self.pendingRequests {
                cont.resume(throwing: NIP46Error.connectionFailed)
            }
            self.pendingRequests.removeAll()
            self.endInvitation(.failure(NIP46Error.connectionFailed))
        }
        DispatchQueue.main.async { self.connectionState = .disconnected }
    }

    // MARK: - EventSigner

    func sign(event: UnsignedEvent) async throws -> NostrEvent {
        // Serialize the unsigned event as a JSON object for the remote signer
        let eventObj: [String: Any] = [
            "pubkey":     event.pubkey,
            "created_at": event.created_at,
            "kind":       event.kind,
            "tags":       event.tags,
            "content":    event.content
        ]
        guard let eventData = try? JSONSerialization.data(withJSONObject: eventObj),
              let eventJSON = String(data: eventData, encoding: .utf8)
        else { throw NIP46Error.signingFailed }

        let requestId  = UUID().uuidString
        let requestJSON = buildRequest(id: requestId, method: "sign_event", params: [eventJSON])
        try sendEncryptedEvent(json: requestJSON)

        // Some signers (Primal) ask the person about each clip or note, which takes a moment.
        let resultJSON = try await waitForResponse(id: requestId, timeout: 90)

        guard let data   = resultJSON.data(using: .utf8),
              let signed = try? JSONDecoder().decode(NostrEvent.self, from: data)
        else { throw NIP46Error.signingFailed }

        // The remote signer must return our own event, correctly signed by the user's key.
        // Verify before trusting it (defends against a malicious relay swapping the result).
        // And it must be what was asked for: a signer that changed the words or tags signed something else.
        guard signed.pubkey == publicKey, signed.isValid(),
              signed.kind == event.kind, signed.content == event.content, signed.tags == event.tags else {
            throw NIP46Error.signingFailed
        }

        return signed
    }

    // MARK: - Private helpers

    private func buildRequest(id: String, method: String, params: [String]) -> String {
        // Let Foundation handle all JSON escaping (quotes, backslashes, control chars,
        // unicode) so embedded event JSON and arbitrary strings can't corrupt the request.
        let object: [String: Any] = ["id": id, "method": method, "params": params]
        if let data = try? JSONSerialization.data(withJSONObject: object),
           let json = String(data: data, encoding: .utf8) {
            return json
        }
        return "{\"id\":\"\(id)\",\"method\":\"\(method)\",\"params\":[]}"
    }

    private func sendEncryptedEvent(json: String) throws {
        // iOS drops sockets while the app is suspended, so reopen them when signing resumes.
        if queue.sync(execute: { sockets.isEmpty }) { openSockets() }

        let scheme = queue.sync { channelEncryption }
        let encrypted: String
        switch scheme {
        case .nip44:
            encrypted = try NIP44.encrypt(
                plaintext: json,
                senderPrivkey: clientPrivkeyBytes,
                recipientPubkeyHex: remotePubkeyHex
            )
        case .nip04:
            encrypted = try NIP04.encrypt(
                message: json,
                senderPrivkey: clientPrivkeyBytes,
                recipientPubkeyHex: remotePubkeyHex
            )
        }

        let unsigned = UnsignedEvent(
            pubkey: clientPubkeyHex,
            created_at: Int(Date().timeIntervalSince1970),
            kind: 24133,
            tags: [["p", remotePubkeyHex]],
            content: encrypted
        )
        let signer = LocalEventSigner(privateKeyBytes: clientPrivkeyBytes, publicKeyHex: clientPubkeyHex)

        let socketsSnapshot = queue.sync { sockets }
        Task {
            guard let event     = try? await signer.sign(event: unsigned),
                  let eventData = try? JSONEncoder().encode(event),
                  let eventJSON = String(data: eventData, encoding: .utf8)
            else { return }
            // Broadcast to every connected relay; whichever the signer is listening on wins.
            for socket in socketsSnapshot {
                socket.send(.string("[\"EVENT\",\(eventJSON)]")) { _ in }
            }
        }
    }

    private func waitForResponse(id: String, timeout: TimeInterval) async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { self.pendingRequests[id] = continuation }
            Task {
                try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
                self.queue.async {
                    if let cont = self.pendingRequests.removeValue(forKey: id) {
                        cont.resume(throwing: NIP46Error.timeout)
                    }
                }
            }
        }
    }

    private func receiveLoop(on socket: URLSessionWebSocketTask) {
        socket.receive { [weak self, weak socket] result in
            guard let self, let socket else { return }
            switch result {
            case .success(let msg):
                if case .string(let text) = msg { self.handleMessage(text) }
                self.receiveLoop(on: socket)
            case .failure(let error):
                Self.log.error("NIP-46 receive error: \(error.localizedDescription, privacy: .private)")
                // Only report disconnected once every socket has dropped.
                self.queue.async {
                    self.sockets.removeAll { $0 === socket }
                    if self.sockets.isEmpty {
                        DispatchQueue.main.async { self.connectionState = .disconnected }
                    }
                }
            }
        }
    }

    private func handleMessage(_ text: String) {
        guard let data = text.data(using: .utf8),
              let arr  = try? JSONSerialization.jsonObject(with: data) as? [Any],
              arr.count >= 3,
              let type = arr[0] as? String, type == "EVENT",
              let eventDict    = arr[2] as? [String: Any],
              let kind         = eventDict["kind"] as? Int, kind == 24133,
              let content      = eventDict["content"] as? String,
              let senderPubkey = eventDict["pubkey"] as? String,
              senderPubkey == remotePubkeyHex || remotePubkeyHex.isEmpty,
              // Cleared when the session is closed.
              clientPrivkeyBytes.count == 32
        else { return }

        // Signers reply with NIP-44 (modern) or NIP-04 (legacy). Try NIP-44 first, fall back
        // to NIP-04, and remember which worked so our outgoing requests use the same scheme.
        let decrypted: String
        if let viaNip44 = try? NIP44.decrypt(
            payload: content,
            recipientPrivkey: clientPrivkeyBytes,
            senderPubkeyHex: senderPubkey
        ) {
            decrypted = viaNip44
            queue.async { self.channelEncryption = .nip44 }
        } else if let viaNip04 = try? NIP04.decrypt(
            encrypted: content,
            recipientPrivkey: clientPrivkeyBytes,
            senderPubkeyHex: senderPubkey
        ) {
            decrypted = viaNip04
            queue.async { self.channelEncryption = .nip04 }
        } else {
            Self.log.error("NIP-46: response decrypt failed (tried NIP-44 and NIP-04)")
            return
        }

        guard let responseData = decrypted.data(using: .utf8) else {
            Self.log.error("NIP-46: decrypted payload is not valid UTF-8")
            return
        }

        let response: NIP46Response
        do {
            response = try JSONDecoder().decode(NIP46Response.self, from: responseData)
        } catch {
            Self.log.error("NIP-46: response JSON decode failed — \(error.localizedDescription, privacy: .private)")
            return
        }

        queue.async {
            if let waiting = self.invitation {
                // Only a signer that saw the invitation knows its secret; anything else is ignored.
                guard response.result == waiting.secret else { return }
                self.remotePubkeyHex = senderPubkey
                self.endInvitation(.success(()))
                return
            }
            guard let cont = self.pendingRequests.removeValue(forKey: response.id) else { return }
            // Some signers (nsec.app lineage) reply result="auth_url" with the URL in the
            // `error` field: an out-of-band challenge, not a failure. Surface it so the
            // user can approve in the browser and retry. Mirrors Android Nip46Client.
            if response.result == "auth_url" {
                let url = response.error ?? ""
                DispatchQueue.main.async { self.connectionState = .awaitingAuth(url: url) }
                if let onAuthURL = self.onAuthURL {
                    // The answer comes later under the same id.
                    self.pendingRequests[response.id] = cont
                    DispatchQueue.main.async { onAuthURL(url) }
                    return
                }
                cont.resume(throwing: NIP46Error.authRequired(url: url))
                return
            }
            if let err = response.error, !err.isEmpty {
                cont.resume(throwing: NIP46Error.remoteError(err))
            } else {
                cont.resume(returning: response.result ?? "")
            }
        }
    }
}

/// Extra time to keep listening while another app is open. Always given back when iOS says it's
/// up: an app that doesn't is closed.
@MainActor
private final class BackgroundTime {
    private var id = UIBackgroundTaskIdentifier.invalid

    func begin() {
        id = UIApplication.shared.beginBackgroundTask(withName: "Waiting for signer") { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }

    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}

// MARK: - Encryption through the signer app (NIP-46)

extension NIP46Client: NostrCipher {
    /// Asks the signer to run one method and returns its result.
    private func call(_ method: String, _ params: [String], timeout: TimeInterval = 30) async throws -> String {
        let requestId = UUID().uuidString
        try sendEncryptedEvent(json: buildRequest(id: requestId, method: method, params: params))
        return try await waitForResponse(id: requestId, timeout: timeout)
    }

    func nip44Encrypt(_ plaintext: String, to pubkeyHex: String) async throws -> String {
        try await call("nip44_encrypt", [pubkeyHex, plaintext])
    }

    func nip44Decrypt(_ payload: String, from pubkeyHex: String) async throws -> String {
        try await call("nip44_decrypt", [pubkeyHex, payload])
    }

    func nip04Decrypt(_ payload: String, from pubkeyHex: String) async throws -> String {
        try await call("nip04_decrypt", [pubkeyHex, payload])
    }
}
