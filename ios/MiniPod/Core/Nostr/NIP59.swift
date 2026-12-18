import Foundation
import CryptoKit
import secp256k1

// MARK: - NIP-59: Gift Wrap
// A private note travels in three layers:
//   rumor (kind 14/15, never signed) → seal (kind 13, signed by the sender, NIP-44 to the receiver)
//   → gift wrap (kind 1059, signed by a throwaway key, NIP-44 to the receiver, one `p` tag).
// Relays see only the throwaway key, the receiver and a blurred time.
// Spec: https://github.com/nostr-protocol/nips/blob/master/59.md

/// An event that is never signed, so it can't be proven if it leaks. Its id is still the
/// NIP-01 hash, which replies and reactions point to.
struct Rumor: Codable, Equatable {
    let id: String
    let pubkey: String
    let created_at: Int
    let kind: Int
    let tags: [[String]]
    let content: String
    /// Set when the sender's time is in the future, so the note can't pin itself to the top of the chats.
    var arrivedAt: Int?
    /// The time to show and sort by.
    var sentAt: Int { arrivedAt ?? created_at }

    enum CodingKeys: String, CodingKey { case id, pubkey, created_at, kind, tags, content }

    init(pubkey: String, kind: Int, tags: [[String]], content: String,
         createdAt: Int = Int(Date().timeIntervalSince1970)) {
        self.pubkey = pubkey
        self.created_at = createdAt
        self.kind = kind
        self.tags = tags
        self.content = content
        self.id = Rumor.hash(pubkey: pubkey, createdAt: createdAt, kind: kind, tags: tags, content: content)
    }

    /// The id is recomputed from the content rather than trusted: the seal's signature is what
    /// proves who wrote it, and some apps leave the id out.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let pubkey = try c.decode(String.self, forKey: .pubkey)
        let createdAt = try c.decode(Int.self, forKey: .created_at)
        // The sender writes this. Years outside 1970–9999 are refused: sums with them would overflow and crash.
        guard (0...253_402_300_799).contains(createdAt) else {
            throw DecodingError.dataCorruptedError(forKey: .created_at, in: c, debugDescription: "Impossible date")
        }
        let kind = try c.decode(Int.self, forKey: .kind)
        let tags = try c.decodeIfPresent([[String]].self, forKey: .tags) ?? []
        let content = try c.decodeIfPresent(String.self, forKey: .content) ?? ""
        self.init(pubkey: pubkey, kind: kind, tags: tags, content: content, createdAt: createdAt)
    }

    static func hash(pubkey: String, createdAt: Int, kind: Int, tags: [[String]], content: String) -> String {
        let serialized = UnsignedEvent(pubkey: pubkey, created_at: createdAt, kind: kind, tags: tags, content: content).serialized()
        return SHA256.hash(data: Data(serialized.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    func values(_ name: String) -> [String] { tags.filter { $0.first == name && $0.count > 1 }.map { $0[1] } }
    func value(_ name: String) -> String? { values(name).first }
}

enum NIP59 {
    static let sealKind = 13
    static let giftWrapKind = 1059

    enum Error: LocalizedError {
        case notAGiftWrap
        case badSeal
        case badRumor
        case senderMismatch
        case encodingFailed

        var errorDescription: String? {
            switch self {
            case .notAGiftWrap:   return "Not a valid gift wrap"
            case .badSeal:        return "The sealed note inside is broken or unsigned"
            case .badRumor:       return "The note inside could not be read"
            case .senderMismatch: return "The note claims a different sender than the one who sealed it"
            case .encodingFailed: return "Could not encode the note"
            }
        }
    }

    /// NIP-17/59: seals and wraps carry a random time up to two days in the past, so relays
    /// can't line up the copies of one note by time.
    static func blurredTimestamp(now: Int = Int(Date().timeIntervalSince1970)) -> Int {
        now - Int.random(in: 0...(2 * 24 * 60 * 60))
    }

    /// Kind 13: the rumor encrypted by the sender to one receiver and signed by the sender.
    static func seal(_ rumor: Rumor, to recipient: String, signer: PrivateSigner) async throws -> NostrEvent {
        let content = try await signer.nip44Encrypt(try json(rumor), to: recipient)
        let unsigned = UnsignedEvent(pubkey: signer.publicKey, created_at: blurredTimestamp(),
                                     kind: sealKind, tags: [], content: content)
        return try await signer.sign(event: unsigned)
    }

    /// Kind 1059: the seal encrypted with a fresh throwaway key that is used once and forgotten.
    static func wrap(_ seal: NostrEvent, to recipient: String) async throws -> NostrEvent {
        let key = try secp256k1.Signing.PrivateKey()
        let privkey = Array(key.dataRepresentation)
        let pubkey = NIP19.bytesToHex(key.publicKey.xonly.bytes)
        let content = try NIP44.encrypt(plaintext: try json(seal), senderPrivkey: privkey, recipientPubkeyHex: recipient)
        let unsigned = UnsignedEvent(pubkey: pubkey, created_at: blurredTimestamp(), kind: giftWrapKind,
                                     tags: [["p", recipient]], content: content)
        return try await LocalEventSigner(privateKeyBytes: privkey, publicKeyHex: pubkey).sign(event: unsigned)
    }

    /// Seal and wrap one rumor for one receiver.
    static func giftWrap(_ rumor: Rumor, to recipient: String, signer: PrivateSigner) async throws -> NostrEvent {
        try await wrap(try await seal(rumor, to: recipient, signer: signer), to: recipient)
    }

    /// Opens a gift wrap addressed to the user. Checks both signatures and that the rumor's
    /// author is the one who signed the seal, so nobody can send a note in someone else's name.
    static func unwrap(_ wrap: NostrEvent, cipher: NostrCipher) async throws -> Rumor {
        guard wrap.kind == giftWrapKind, wrap.isValid() else { throw Error.notAGiftWrap }
        let sealJSON = try await cipher.nip44Decrypt(wrap.content, from: wrap.pubkey)
        guard let seal = try? JSONDecoder().decode(NostrEvent.self, from: Data(sealJSON.utf8)),
              seal.kind == sealKind, seal.isValid() else { throw Error.badSeal }
        let rumorJSON = try await cipher.nip44Decrypt(seal.content, from: seal.pubkey)
        guard var rumor = try? JSONDecoder().decode(Rumor.self, from: Data(rumorJSON.utf8)) else { throw Error.badRumor }
        guard rumor.pubkey == seal.pubkey else { throw Error.senderMismatch }
        // A clock a little ahead is fine. Otherwise the wrap's time is used, which relays and the app check.
        let now = Int(Date().timeIntervalSince1970)
        if rumor.created_at > now + 900 { rumor.arrivedAt = min(wrap.created_at, now) }
        return rumor
    }

    private static func json<T: Encodable>(_ value: T) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.withoutEscapingSlashes]
        guard let text = String(data: try encoder.encode(value), encoding: .utf8) else { throw Error.encodingFailed }
        return text
    }
}
