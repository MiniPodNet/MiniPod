import Foundation
import CryptoKit
import secp256k1

// MARK: - EventSigner Protocol

protocol EventSigner {
    var publicKey: String { get }
    func sign(event: UnsignedEvent) async throws -> NostrEvent
}

// MARK: - LocalEventSigner

final class LocalEventSigner: EventSigner {
    let publicKey: String
    let privateKeyBytes: [UInt8]

    init(privateKeyBytes: [UInt8], publicKeyHex: String) {
        self.privateKeyBytes = privateKeyBytes
        self.publicKey = publicKeyHex
    }

    func sign(event: UnsignedEvent) async throws -> NostrEvent {
        let eventId = sha256Hex(event.serialized())
        var eventIdBytes = try NIP19.hexToBytes(eventId)
        guard eventIdBytes.count == 32 else {
            throw KeyError.signingFailed
        }

        let privateKey = try secp256k1.Schnorr.PrivateKey(dataRepresentation: privateKeyBytes)
        let signature = try privateKey.signature(message: &eventIdBytes, auxiliaryRand: nil, strict: true)
        let signatureHex = NIP19.bytesToHex(Array(signature.dataRepresentation))

        return NostrEvent(
            id: eventId,
            pubkey: event.pubkey,
            created_at: event.created_at,
            kind: event.kind,
            tags: event.tags,
            content: event.content,
            sig: signatureHex
        )
    }

    private func sha256Hex(_ string: String) -> String {
        let data = Data(string.utf8)
        let hash = SHA256.hash(data: data)
        return hash.map { String(format: "%02x", $0) }.joined()
    }
}
