import Foundation

// MARK: - NIP-57: Zaps (kind 9735)

enum NIP57 {
    struct ZapRequest {
        let recipientPubkey: String
        let eventId: String
        let amount: Int       // millisatoshis
        let relays: [String]
        let comment: String
    }

    static func makeZapRequest(
        _ zap: ZapRequest,
        signer: EventSigner
    ) async throws -> NostrEvent {
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: 9734,   // zap request (sent to LNURL)
            tags: [
                ["p", zap.recipientPubkey],
                ["e", zap.eventId],
                ["amount", "\(zap.amount)"],
                ["relays"] + zap.relays
            ],
            content: zap.comment
        )
        return try await signer.sign(event: unsigned)
    }
}
