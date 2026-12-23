import Foundation
import secp256k1
import CryptoKit

// MARK: - BlossomUploader
// Implements BUD-01 / BUD-06 Blossom media server upload protocol.

enum BlossomError: LocalizedError {
    case noServerConfigured
    case uploadFailed(Int, String)
    case invalidResponse

    var errorDescription: String? {
        switch self {
        case .noServerConfigured:
            return "No Blossom server configured. Add one in Settings > Relays."
        case .uploadFailed(let code, let message):
            return "Upload failed (\(code)): \(message)"
        case .invalidResponse:
            return "Invalid response from Blossom server."
        }
    }
}

struct BlossomDescriptor: Decodable {
    let url: String
    let sha256: String
    let size: Int
    let type: String?
    let uploaded: Int?
}

// MARK: - BlossomServers

enum BlossomServers {
    /// Used when a user hasn't published their own list of media servers (kind 10063).
    static let fallbacks = [
        "https://blossom.band",
        "https://cdn.satellite.earth",
        "https://nostr.download"
    ]

    /// Servers that take encrypted private notes (most refuse files they can't recognise as audio).
    /// Run by different people: some internet providers block single servers, so each note is
    /// stored on two. Tested 9 Dec 2026.
    static let privateNotes = [
        "https://blossom.ditto.pub",
        "https://nostr.download",
        "https://blossom.data.haus",
        "https://blossom.yakihonne.com"
    ]

    static func normalized(_ raw: String) -> String? {
        guard let url = URLSafety.publicHTTPS(raw) else { return nil }
        return url.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    /// The user's own servers, or the fallbacks if they haven't chosen any.
    static func list(for pubkey: String, relayPool: RelayPool) async -> [String] {
        guard !pubkey.isEmpty else { return fallbacks }
        let filter = NostrFilter(authors: [pubkey], kinds: [NostrKind.blossomServerList], limit: 10)
        let events = await relayPool.query(filters: [filter], timeout: 5.0)
        guard let latest = events.max(by: { $0.created_at < $1.created_at }) else { return fallbacks }

        var seen = Set<String>()
        let servers = latest.tags
            .filter { $0.first == "server" }
            .compactMap { $0[safe: 1].flatMap(normalized) }
            .filter { seen.insert($0).inserted }
        return servers.isEmpty ? fallbacks : servers
    }
}

final class BlossomUploader {
    private let serverURL: String
    private let session: URLSession
    private let signer: EventSigner?

    init(serverURL: String, signer: EventSigner? = nil, session: URLSession = .shared) {
        self.serverURL = serverURL
        self.signer = signer
        self.session = session
    }

    // MARK: - Upload audio file

    /// Uploads a local audio file to the configured Blossom server.
    /// Returns the public URL of the uploaded blob.
    /// `onProgress` is called on the main thread with 0.0–1.0 as bytes are sent.
    func upload(
        fileURL: URL,
        mimeType: String = "audio/m4a",
        onProgress: ((Double) -> Void)? = nil
    ) async throws -> String {
        let data = try Data(contentsOf: fileURL)
        return try await upload(data: data, mimeType: mimeType, onProgress: onProgress)
    }

    func upload(
        data: Data,
        mimeType: String = "audio/m4a",
        authorization: String? = nil,
        timeout: TimeInterval = 60,
        onProgress: ((Double) -> Void)? = nil
    ) async throws -> String {
        guard let url = URL(string: serverURL + "/upload") else {
            throw BlossomError.noServerConfigured
        }

        let sha256 = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        #if DEBUG
        // Development only: `-mpPretendUpload` sends nothing, so tests leave nothing on public servers.
        if ProcessInfo.processInfo.arguments.contains("-mpPretendUpload") { return "https://files.example.com/\(sha256).m4a" }
        #endif
        var request = URLRequest(url: url, timeoutInterval: timeout)
        request.httpMethod = "PUT"
        request.setValue(mimeType, forHTTPHeaderField: "Content-Type")
        request.setValue(String(data.count), forHTTPHeaderField: "Content-Length")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        var header = authorization
        if header == nil { header = try await Self.authorizationHeader(sha256: sha256, signer: signer) }
        if let authorization = header {
            request.setValue(authorization, forHTTPHeaderField: "Authorization")
        }

        return try await withCheckedThrowingContinuation { continuation in
            // ObservationBox keeps the KVO token alive until the task finishes.
            final class ObservationBox { var token: NSKeyValueObservation? }
            let box = ObservationBox()

            let task = session.uploadTask(with: request, from: data) { responseData, response, error in
                box.token?.invalidate()
                if let error {
                    continuation.resume(throwing: error); return
                }
                guard let httpResponse = response as? HTTPURLResponse else {
                    continuation.resume(throwing: BlossomError.invalidResponse); return
                }
                guard 200..<300 ~= httpResponse.statusCode else {
                    let body = String(data: responseData ?? Data(), encoding: .utf8) ?? ""
                    continuation.resume(throwing: BlossomError.uploadFailed(httpResponse.statusCode, String(body.prefix(200))))
                    return
                }
                // The server must confirm it stored these exact bytes at a public HTTPS address,
                // because that address gets published permanently under the user's name.
                guard let responseData,
                      let descriptor = try? JSONDecoder().decode(BlossomDescriptor.self, from: responseData),
                      descriptor.sha256.lowercased() == sha256,
                      URLSafety.publicHTTPS(descriptor.url) != nil else {
                    continuation.resume(throwing: BlossomError.invalidResponse); return
                }
                continuation.resume(returning: descriptor.url)
            }

            if let onProgress {
                box.token = task.progress.observe(\.fractionCompleted, options: [.new]) { _, change in
                    DispatchQueue.main.async { onProgress(change.newValue ?? 0) }
                }
            }
            task.resume()
        }
    }

    /// One signed permission to upload this file; it works on any server.
    static func authorizationHeader(sha256: String, signer: EventSigner?, to action: String = "upload") async throws -> String? {
        guard let signer else { return nil }
        let now = Int(Date().timeIntervalSince1970)
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: now,
            kind: NostrKind.blossomAuth,
            tags: [
                ["t", action],
                ["expiration", String(now + 3600)],
                ["x", sha256]
            ],
            content: action == "upload" ? "Upload voice-message.m4a" : "Delete voice note"
        )
        let signed = try await signer.sign(event: unsigned)
        let encoded = try JSONEncoder().encode(signed).base64EncodedString()
        return "Nostr \(encoded)"
    }

    /// Deletes a private note's file with the one-time key it was stored with. Best effort: a server
    /// that can't be reached keeps a scrambled file nobody has the key to. `stored`: where the file is,
    /// asked as well as the usual servers. Returns how many servers said it's deleted.
    @discardableResult
    static func deletePrivateNote(sha256: String, keyHex: String, stored: [String] = []) async -> Int {
        guard let bytes = try? NIP19.hexToBytes(keyHex), let key = try? secp256k1.Signing.PrivateKey(dataRepresentation: Data(bytes)) else { return 0 }
        let signer = LocalEventSigner(privateKeyBytes: bytes, publicKeyHex: NIP19.bytesToHex(key.publicKey.xonly.bytes))
        guard let permission = try? await authorizationHeader(sha256: sha256, signer: signer, to: "delete") else { return 0 }
        let origins = stored.compactMap { URLSafety.publicHTTPS($0) }.compactMap { url in
            url.host.map { "https://" + $0 + (url.port.map { ":\($0)" } ?? "") }
        }
        return await withTaskGroup(of: Bool.self) { group in
            for server in Set(BlossomServers.privateNotes + origins) {
                guard let url = URL(string: "\(server)/\(sha256)") else { continue }
                group.addTask {
                    var request = URLRequest(url: url, timeoutInterval: 10)
                    request.httpMethod = "DELETE"
                    request.setValue(permission, forHTTPHeaderField: "Authorization")
                    let answer = try? await URLSession(configuration: .ephemeral).data(for: request).1 as? HTTPURLResponse
                    return answer.map { (200..<300).contains($0.statusCode) } ?? false
                }
            }
            return await group.reduce(0) { $0 + ($1 ? 1 : 0) }
        }
    }
}
