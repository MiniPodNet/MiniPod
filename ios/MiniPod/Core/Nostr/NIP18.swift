import Foundation

// MARK: - NIP-18: Reposts (kind 6 for text notes, kind 16 for everything else)

enum NIP18 {
    static func makeRepost(
        event: NostrEvent,
        relayUrl: String,
        signer: EventSigner
    ) async throws -> NostrEvent {
        let eventJSON = (try? String(data: JSONEncoder().encode(event), encoding: .utf8)) ?? ""
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: event.kind == NostrKind.textNote ? NostrKind.repost : NostrKind.genericRepost,
            tags: [
                ["e", event.id, relayUrl],
                ["p", event.pubkey]
            ] + (event.kind == NostrKind.textNote ? [] : [["k", String(event.kind)]]),
            content: eventJSON
        )
        return try await signer.sign(event: unsigned)
    }
}
