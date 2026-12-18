import Foundation
import secp256k1
import CommonCrypto

// MARK: - NIP-04: Encrypted Direct Messages
// Encryption: AES-256-CBC with PKCS7 padding.
// Shared secret: x-coordinate of secp256k1 ECDH(sender_privkey, recipient_pubkey).
// Wire format: base64(ciphertext) + "?iv=" + base64(iv)

enum NIP04 {

    enum Error: LocalizedError {
        case invalidPubkey
        case invalidFormat
        case encryptionFailed
        case decryptionFailed

        var errorDescription: String? {
            switch self {
            case .invalidPubkey:    return "Invalid public key for NIP-04 ECDH"
            case .invalidFormat:    return "Invalid NIP-04 ciphertext format (expected base64?iv=base64)"
            case .encryptionFailed: return "AES-256-CBC encryption failed"
            case .decryptionFailed: return "AES-256-CBC decryption failed"
            }
        }
    }

    // MARK: - Public API

    /// Encrypt `message` from sender's private key to recipient's x-only pubkey hex.
    static func encrypt(
        message: String,
        senderPrivkey: [UInt8],
        recipientPubkeyHex: String
    ) throws -> String {
        let sharedSecret = try ecdhSharedSecret(privkey: senderPrivkey, pubkeyHex: recipientPubkeyHex)

        var iv = [UInt8](repeating: 0, count: 16)
        guard SecRandomCopyBytes(kSecRandomDefault, 16, &iv) == errSecSuccess else {
            throw Error.encryptionFailed
        }

        let ciphertext = try aesCBC(
            operation: CCOperation(kCCEncrypt),
            data: Array(message.utf8),
            key: sharedSecret,
            iv: iv
        )

        let cipherB64 = Data(ciphertext).base64EncodedString()
        let ivB64 = Data(iv).base64EncodedString()
        return "\(cipherB64)?iv=\(ivB64)"
    }

    /// Decrypt a NIP-04 `encrypted` string using recipient's private key and sender's x-only pubkey hex.
    static func decrypt(
        encrypted: String,
        recipientPrivkey: [UInt8],
        senderPubkeyHex: String
    ) throws -> String {
        let parts = encrypted.components(separatedBy: "?iv=")
        guard parts.count == 2,
              let cipherData = Data(base64Encoded: parts[0]),
              let ivData = Data(base64Encoded: parts[1])
        else { throw Error.invalidFormat }

        let sharedSecret = try ecdhSharedSecret(privkey: recipientPrivkey, pubkeyHex: senderPubkeyHex)

        let plainBytes = try aesCBC(
            operation: CCOperation(kCCDecrypt),
            data: Array(cipherData),
            key: sharedSecret,
            iv: Array(ivData)
        )

        guard let message = String(bytes: plainBytes, encoding: .utf8) else {
            throw Error.decryptionFailed
        }
        return message
    }

    // MARK: - ECDH

    /// Returns the 32-byte x-coordinate of ECDH(privkey, pubkey).
    /// swift-secp256k1 returns a 33-byte compressed point. NIP-04 and NIP-44 both need the
    /// bare x-coordinate, so the leading parity byte is dropped.
    static func ecdhSharedSecret(privkey: [UInt8], pubkeyHex: String) throws -> [UInt8] {
        guard privkey.count == 32 else { throw Error.invalidPubkey }
        let pubBytes = try NIP19.hexToBytes(pubkeyHex)
        guard pubBytes.count == 32 else { throw Error.invalidPubkey }

        // Nostr pubkeys are x-only (32 bytes); add 0x02 prefix → compressed (33 bytes).
        let compressedPubkey = Data([0x02]) + Data(pubBytes)

        let privKey = try secp256k1.KeyAgreement.PrivateKey(dataRepresentation: Data(privkey))
        let pubKey  = try secp256k1.KeyAgreement.PublicKey(
            dataRepresentation: compressedPubkey,
            format: .compressed
        )
        let sharedSecret = try privKey.sharedSecretFromKeyAgreement(with: pubKey, format: .compressed)
        let bytes = sharedSecret.withUnsafeBytes { Array($0) }
        guard bytes.count == 33 else { throw Error.invalidPubkey }
        return Array(bytes.dropFirst())
    }

    // MARK: - AES-256-CBC

    private static func aesCBC(
        operation: CCOperation,
        data: [UInt8],
        key: [UInt8],
        iv: [UInt8]
    ) throws -> [UInt8] {
        // Output buffer: input size + one block for padding
        var outLen = 0
        var outBuf = [UInt8](repeating: 0, count: data.count + kCCBlockSizeAES128)

        let status = CCCrypt(
            operation,
            CCAlgorithm(kCCAlgorithmAES),
            CCOptions(kCCOptionPKCS7Padding),
            key, key.count,
            iv,
            data, data.count,
            &outBuf, outBuf.count,
            &outLen
        )

        guard status == kCCSuccess else {
            throw operation == CCOperation(kCCEncrypt) ? Error.encryptionFailed : Error.decryptionFailed
        }
        return Array(outBuf.prefix(outLen))
    }
}
