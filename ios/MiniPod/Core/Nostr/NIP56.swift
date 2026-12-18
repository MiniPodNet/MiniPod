import Foundation

// MARK: - NIP-56 reports (kind 1984)
// A public, signed report that relays and apps may act on.

enum NIP56 {
    enum Reason: String, CaseIterable, Identifiable {
        case spam, profanity, nudity, illegal, impersonation, other
        var id: String { rawValue }

        var title: String {
            switch self {
            case .spam: return "Spam"
            case .profanity: return "Hate or harassment"
            case .nudity: return "Sexual content"
            case .illegal: return "Illegal or dangerous"
            case .impersonation: return "Pretending to be someone"
            case .other: return "Something else"
            }
        }
    }

    /// Reports a clip, or the person when `eventId` is nil.
    static func makeReport(pubkey: String, eventId: String?, reason: Reason, signer: EventSigner) async throws -> NostrEvent {
        var tags: [[String]] = []
        if let eventId {
            tags.append(["e", eventId, reason.rawValue])
            tags.append(["p", pubkey])
        } else {
            tags.append(["p", pubkey, reason.rawValue])
        }
        return try await signer.sign(event: UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: 1984,
            tags: tags,
            content: ""
        ))
    }
}
