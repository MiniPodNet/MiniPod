import Foundation
import secp256k1
import os

// MARK: - NWC Errors

enum NWCError: LocalizedError {
    case invalidURI
    case notConnected
    case timeout
    case paymentStatusUnknown
    case notConfirmed
    case walletError(String)

    var errorDescription: String? {
        switch self {
        case .invalidURI:           return "Invalid nostr+walletconnect:// URI"
        case .notConnected:         return "Wallet not connected"
        case .timeout:              return "Your wallet didn't respond. Try again."
        case .paymentStatusUnknown: return "Your wallet didn't confirm the payment. Check your wallet before trying again, as it may still have gone through."
        case .notConfirmed:         return "Payment cancelled"
        case .walletError(let msg): return "Wallet error: \(msg)"
        }
    }
}

// MARK: - NWC Models

private struct NWCResponse: Decodable {
    let result_type: String?
    let result: NWCResult?
    let error: NWCResponseError?
}

private struct NWCResult: Decodable {
    let preimage: String?
    let balance: Int?       // millisatoshis (get_balance)
}

private struct NWCResponseError: Decodable {
    let code: String?
    let message: String?
}

// MARK: - NWCClient
// Implements NIP-47 Nostr Wallet Connect: a kind-23194 request goes to the wallet's relay, and
// a kind-23195 response names that request in its `e` tag. iOS drops sockets while the app is
// suspended, so every request reconnects first if needed.

final class NWCClient: ObservableObject {

    @Published private(set) var isConnected = false

    let walletPubkeyHex: String
    let relayURL: String
    private var clientPrivkeyBytes: [UInt8]
    let clientPubkeyHex: String

    private var ws: URLSessionWebSocketTask?
    private var urlSession: URLSession?
    private var pendingRequests: [String: CheckedContinuation<NWCResponse, Error>] = [:]
    private var usesNip44 = false
    private let queue = DispatchQueue(label: "net.minipod.nwc", qos: .userInitiated)

    private static let log = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "net.minipod",
        category: "NWC"
    )

    // MARK: - Init (parse URI)
    // URI format: nostr+walletconnect://<wallet_pubkey>?relay=<url>&secret=<client_privkey_hex>[&lud16=...]

    init(uri: String) throws {
        guard uri.hasPrefix("nostr+walletconnect://") else { throw NWCError.invalidURI }

        let stripped = String(uri.dropFirst("nostr+walletconnect://".count))
        // Split on first '?' only — relay values may themselves contain '?'
        guard let qIdx = stripped.firstIndex(of: "?") else { throw NWCError.invalidURI }

        let pubkeyHex = String(stripped[stripped.startIndex..<qIdx]).lowercased()
        guard pubkeyHex.count == 64 else { throw NWCError.invalidURI }
        walletPubkeyHex = pubkeyHex

        let queryString = String(stripped[stripped.index(after: qIdx)...])
        var relay: String?
        var secret: String?

        for item in queryString.components(separatedBy: "&") {
            guard let eqIdx = item.firstIndex(of: "=") else { continue }
            let key   = String(item[item.startIndex..<eqIdx])
            let value = String(item[item.index(after: eqIdx)...])
                            .removingPercentEncoding ?? String(item[item.index(after: eqIdx)...])
            switch key {
            // A connection may list several relays; the first one is used.
            case "relay":  relay = relay ?? value
            case "secret": secret = value
            default: break
            }
        }

        guard let relay, RelayURLValidator.isAllowed(relay) else { throw NWCError.invalidURI }
        guard let secret, secret.count == 64 else { throw NWCError.invalidURI }

        relayURL = relay
        let secretBytes = try NIP19.hexToBytes(secret)
        clientPrivkeyBytes = secretBytes

        let privKey = try secp256k1.Signing.PrivateKey(dataRepresentation: Data(secretBytes))
        clientPubkeyHex = NIP19.bytesToHex(privKey.publicKey.xonly.bytes)
    }

    // MARK: - Connect / Disconnect

    func connect() {
        guard let url = URL(string: relayURL) else { return }

        let session = urlSession ?? URLSession(configuration: .default)
        urlSession = session
        let task = session.webSocketTask(with: url)
        ws = task
        task.resume()

        // Responses addressed to us, plus the wallet's info event (what it supports).
        let responses: [String: Any] = [
            "kinds": [23195],
            "authors": [walletPubkeyHex],
            "#p": [clientPubkeyHex],
            "limit": 0
        ]
        let info: [String: Any] = [
            "kinds": [13194],
            "authors": [walletPubkeyHex],
            "limit": 1
        ]
        let subscriptionId = "nwc-\(UUID().uuidString.prefix(8))"
        if let data = try? JSONSerialization.data(withJSONObject: ["REQ", subscriptionId, responses, info]),
           let text = String(data: data, encoding: .utf8) {
            task.send(.string(text)) { _ in }
        }

        receiveLoop(on: task)
        DispatchQueue.main.async { self.isConnected = true }
    }

    func disconnect() {
        ws?.cancel(with: .normalClosure, reason: nil)
        ws = nil
        urlSession?.invalidateAndCancel()
        urlSession = nil
        // Zero the private key bytes in memory before releasing the array.
        for i in clientPrivkeyBytes.indices { clientPrivkeyBytes[i] = 0 }
        clientPrivkeyBytes = []
        DispatchQueue.main.async { self.isConnected = false }
        failAllPending(with: NWCError.notConnected)
    }

    // MARK: - NIP-47 Commands

    /// Sends a pay_invoice request and returns the payment preimage on success.
    func payInvoice(_ bolt11: String) async throws -> String {
        guard await PaymentCheck.allows(bolt11) else { throw NWCError.notConfirmed }
        do {
            let response = try await request(method: "pay_invoice", params: ["invoice": bolt11], timeout: 60)
            return response.result?.preimage ?? ""
        } catch NWCError.timeout {
            // The request was sent, so the wallet may have paid it. Saying "failed" here
            // would invite the user to pay twice.
            throw NWCError.paymentStatusUnknown
        }
    }

    // MARK: - Private

    private func request(method: String, params: [String: Any], timeout: TimeInterval) async throws -> NWCResponse {
        if ws == nil || ws?.state != .running {
            connect()
        }
        guard let ws else { throw NWCError.notConnected }

        let object: [String: Any] = ["method": method, "params": params]
        let body = try JSONSerialization.data(withJSONObject: object)
        guard let json = String(data: body, encoding: .utf8) else { throw NWCError.notConnected }

        let nip44 = queue.sync { usesNip44 }
        let encrypted: String
        var tags = [["p", walletPubkeyHex]]
        if nip44 {
            encrypted = try NIP44.encrypt(plaintext: json, senderPrivkey: clientPrivkeyBytes, recipientPubkeyHex: walletPubkeyHex)
            tags.append(["encryption", "nip44_v2"])
        } else {
            encrypted = try NIP04.encrypt(message: json, senderPrivkey: clientPrivkeyBytes, recipientPubkeyHex: walletPubkeyHex)
        }

        let signer = LocalEventSigner(privateKeyBytes: clientPrivkeyBytes, publicKeyHex: clientPubkeyHex)
        let event = try await signer.sign(event: UnsignedEvent(
            pubkey: clientPubkeyHex,
            created_at: Int(Date().timeIntervalSince1970),
            kind: 23194,
            tags: tags,
            content: encrypted
        ))
        let eventData = try JSONEncoder().encode(event)
        guard let eventJSON = String(data: eventData, encoding: .utf8) else { throw NWCError.notConnected }

        let response = try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<NWCResponse, Error>) in
            // Registered before sending, so a fast reply can't arrive with nobody waiting.
            queue.sync { pendingRequests[event.id] = continuation }

            ws.send(.string("[\"EVENT\",\(eventJSON)]")) { [weak self] error in
                guard let error else { return }
                self?.finish(requestId: event.id, with: .failure(error))
            }
            queue.asyncAfter(deadline: .now() + timeout) { [weak self] in
                self?.finish(requestId: event.id, with: .failure(NWCError.timeout))
            }
        }

        if let error = response.error {
            throw NWCError.walletError(error.message ?? error.code ?? "Unknown error")
        }
        return response
    }

    private func finish(requestId: String, with result: Result<NWCResponse, Error>) {
        queue.async {
            self.pendingRequests.removeValue(forKey: requestId)?.resume(with: result)
        }
    }

    private func failAllPending(with error: Error) {
        queue.async {
            for continuation in self.pendingRequests.values { continuation.resume(throwing: error) }
            self.pendingRequests.removeAll()
        }
    }

    private func receiveLoop(on task: URLSessionWebSocketTask) {
        task.receive { [weak self, weak task] result in
            guard let self, let task else { return }
            switch result {
            case .success(let message):
                if case .string(let text) = message { self.handleMessage(text) }
                self.receiveLoop(on: task)
            case .failure:
                // The next request reconnects. Requests already sent keep their own timeout.
                DispatchQueue.main.async { self.isConnected = false }
            }
        }
    }

    private func handleMessage(_ text: String) {
        guard let data = text.data(using: .utf8),
              let array = try? JSONSerialization.jsonObject(with: data) as? [Any],
              array.count >= 3,
              array[0] as? String == "EVENT",
              let eventData = try? JSONSerialization.data(withJSONObject: array[2]),
              let event = try? JSONDecoder().decode(NostrEvent.self, from: eventData),
              event.pubkey == walletPubkeyHex,
              event.isValid() else { return }

        switch event.kind {
        case 13194:
            // Wallets list supported encryption in an "encryption" tag; no tag means NIP-04.
            let schemes = event.tags.first { $0.first == "encryption" }?[safe: 1]?.split(separator: " ") ?? []
            let supportsNip44 = schemes.contains("nip44_v2")
            queue.async { self.usesNip44 = supportsNip44 }

        case 23195:
            guard let requestId = event.tags.first(where: { $0.first == "e" })?[safe: 1],
                  let plaintext = decrypt(event.content),
                  let responseData = plaintext.data(using: .utf8) else {
                Self.log.error("NWC: unreadable wallet response")
                return
            }
            do {
                let response = try JSONDecoder().decode(NWCResponse.self, from: responseData)
                finish(requestId: requestId, with: .success(response))
            } catch {
                Self.log.error("NWC: response decode failed")
            }

        default:
            break
        }
    }

    private func decrypt(_ content: String) -> String? {
        // NIP-04 payloads contain "?iv="; anything else is NIP-44.
        if content.contains("?iv=") {
            return try? NIP04.decrypt(encrypted: content, recipientPrivkey: clientPrivkeyBytes, senderPubkeyHex: walletPubkeyHex)
        }
        return try? NIP44.decrypt(payload: content, recipientPrivkey: clientPrivkeyBytes, senderPubkeyHex: walletPubkeyHex)
    }
}
