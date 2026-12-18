import Foundation

// MARK: - Encryption with the user's key
// Private notes (NIP-17) need the user's key to encrypt and decrypt, not only to sign.
// With a key on the phone this runs here; with a signer app (NIP-46) the signer does it,
// so MiniPod never sees the secret key.

protocol NostrCipher {
    var publicKey: String { get }
    /// NIP-44 v2, from the user to `pubkeyHex`.
    func nip44Encrypt(_ plaintext: String, to pubkeyHex: String) async throws -> String
    /// NIP-44 v2, from `pubkeyHex` to the user.
    func nip44Decrypt(_ payload: String, from pubkeyHex: String) async throws -> String
    /// Old NIP-04 direct messages: read only, MiniPod never sends NIP-04 any more.
    func nip04Decrypt(_ payload: String, from pubkeyHex: String) async throws -> String
}

/// A key that can both sign and encrypt: what sending a private note needs.
typealias PrivateSigner = EventSigner & NostrCipher

extension LocalEventSigner: NostrCipher {
    func nip44Encrypt(_ plaintext: String, to pubkeyHex: String) async throws -> String {
        try NIP44.encrypt(plaintext: plaintext, senderPrivkey: privateKeyBytes, recipientPubkeyHex: pubkeyHex)
    }

    func nip44Decrypt(_ payload: String, from pubkeyHex: String) async throws -> String {
        try NIP44.decrypt(payload: payload, recipientPrivkey: privateKeyBytes, senderPubkeyHex: pubkeyHex)
    }

    func nip04Decrypt(_ payload: String, from pubkeyHex: String) async throws -> String {
        try NIP04.decrypt(encrypted: payload, recipientPrivkey: privateKeyBytes, senderPubkeyHex: pubkeyHex)
    }
}
