import Foundation

// MARK: - NIP-25: Reactions (kind 7)

enum NIP25 {
    static func makeReaction(
        to eventId: String,
        authorPubkey: String,
        emoji: String = "+",
        signer: EventSigner
    ) async throws -> NostrEvent {
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: NostrKind.reaction,
            tags: [
                ["e", eventId],
                ["p", authorPubkey]
            ],
            content: emoji
        )
        return try await signer.sign(event: unsigned)
    }
}
