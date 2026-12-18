import Foundation

// MARK: - NIP-51: Lists (kind 10003 bookmarks)

enum NIP51 {
    static func makeBookmarkList(
        tags: [[String]],
        content: String,
        signer: EventSigner
    ) async throws -> NostrEvent {
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: NostrKind.bookmarkList,
            tags: tags,
            content: content
        )
        return try await signer.sign(event: unsigned)
    }
}
