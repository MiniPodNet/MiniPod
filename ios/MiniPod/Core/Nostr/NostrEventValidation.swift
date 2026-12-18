import Foundation
import CryptoKit
import secp256k1

// MARK: - NIP-01 Event Validation
//
// Relays are untrusted transport. Without verifying every incoming event, a malicious
// or compromised relay can forge events attributed to any pubkey — fake feed posts,
// fake profile metadata (kind 0), fake contact/follower lists (kind 3), spoofed
// reactions and zaps. Established clients (Damus, Nostur, …) verify both the event id
// and the Schnorr signature at ingest; this mirrors that `validate_event` step.

/// Bounded cache of event ids whose Schnorr signature has already verified. Shared across
/// the relay pool's connections so the same event arriving from several relays is only
/// signature-checked once. Safe to share because `isValid` still recomputes the id from the
/// event content on every arrival — a cached id can never smuggle different content through.
final class EventVerificationCache {
    private let maxSize: Int
    private var ids = Set<String>()
    private var order: [String] = []
    private let lock = NSLock()

    init(maxSize: Int = 4096) {
        self.maxSize = maxSize
    }

    func contains(_ id: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return ids.contains(id)
    }

    func add(_ id: String) {
        lock.lock(); defer { lock.unlock() }
        guard ids.insert(id).inserted else { return }
        order.append(id)
        if order.count > maxSize {
            let overflow = order.count - maxSize
            for old in order.prefix(overflow) { ids.remove(old) }
            order.removeFirst(overflow)
        }
    }
}

extension NostrEvent {

    /// NIP-01 requires lowercase hex. Enforcing it stops one key being written two ways,
    /// which would slip past the block list because blocked keys are compared as text.
    private static func isLowercaseHex(_ value: String) -> Bool {
        value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    /// Recomputes the event id from its canonical NIP-01 serialization and verifies the
    /// Schnorr signature against `pubkey`. Returns `true` only when both checks pass.
    func isValid(verifiedIds: EventVerificationCache? = nil) -> Bool {
        // Field shapes: id/pubkey are 32-byte hex (64 chars), sig is 64-byte hex (128 chars).
        guard id.count == 64, pubkey.count == 64, sig.count == 128,
              Self.isLowercaseHex(id), Self.isLowercaseHex(pubkey), Self.isLowercaseHex(sig)
        else { return false }

        // 1. Recompute the id: it must equal SHA256 of the canonical serialization. This runs
        //    even on a cache hit — it binds the content to the id, so the cache only ever
        //    skips the signature check, never the content check.
        let unsigned = UnsignedEvent(
            pubkey: pubkey,
            created_at: created_at,
            kind: kind,
            tags: tags,
            content: content
        )
        let computedId = SHA256.hash(data: Data(unsigned.serialized().utf8))
            .map { String(format: "%02x", $0) }.joined()
        guard computedId == id else { return false }

        // 2. Verify the Schnorr signature over the id bytes — skipped when this exact id
        //    already verified (the same event relayed by another connection in the pool).
        if verifiedIds?.contains(id) == true { return true }
        guard let idBytes = try? NIP19.hexToBytes(id), idBytes.count == 32,
              let pubBytes = try? NIP19.hexToBytes(pubkey), pubBytes.count == 32,
              let sigBytes = try? NIP19.hexToBytes(sig), sigBytes.count == 64,
              let signature = try? secp256k1.Schnorr.SchnorrSignature(dataRepresentation: Data(sigBytes))
        else { return false }

        let xonly = secp256k1.Schnorr.XonlyKey(dataRepresentation: Data(pubBytes))
        var message = idBytes
        let ok = xonly.isValid(signature, for: &message)
        if ok { verifiedIds?.add(id) }
        return ok
    }
}
