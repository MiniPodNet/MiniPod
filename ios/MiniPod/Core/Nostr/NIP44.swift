import Foundation
import CryptoKit

// MARK: - NIP-44 v2: Versioned Encryption
// Used by the NIP-46 remote signer channel.
//
// Differs from NIP-04 in two ways:
//  1. Key derivation: HKDF-SHA256 instead of raw ECDH x-coordinate
//  2. Encryption: ChaCha20 + HMAC-SHA256 instead of AES-256-CBC
//
// Wire format: base64( 0x02 || nonce[32] || ciphertext || mac[32] )
//
// Spec: https://github.com/nostr-protocol/nips/blob/master/44.md

enum NIP44 {

    enum Error: LocalizedError {
        case invalidPubkey
        case encryptionFailed
        case invalidPayload
        case invalidVersion
        case invalidMac
        case decryptionFailed

        var errorDescription: String? {
            switch self {
            case .invalidPubkey:    return "Invalid public key for NIP-44 ECDH"
            case .encryptionFailed: return "NIP-44 encryption failed"
            case .invalidPayload:   return "Invalid NIP-44 payload"
            case .invalidVersion:   return "Unsupported NIP-44 version (only v2 supported)"
            case .invalidMac:       return "NIP-44 MAC verification failed"
            case .decryptionFailed: return "NIP-44 decryption or unpadding failed"
            }
        }
    }

    // MARK: - Public API

    /// Encrypt `plaintext` from sender's private key to recipient's x-only pubkey hex.
    static func encrypt(
        plaintext: String,
        senderPrivkey: [UInt8],
        recipientPubkeyHex: String
    ) throws -> String {
        let convKey = try conversationKey(privkey: senderPrivkey, pubkeyHex: recipientPubkeyHex)
        return try encryptWithConversationKey(plaintext: plaintext, conversationKey: convKey)
    }

    /// Decrypt a NIP-44 v2 `payload` using recipient's private key and sender's x-only pubkey hex.
    static func decrypt(
        payload: String,
        recipientPrivkey: [UInt8],
        senderPubkeyHex: String
    ) throws -> String {
        let convKey = try conversationKey(privkey: recipientPrivkey, pubkeyHex: senderPubkeyHex)
        return try decryptWithConversationKey(payload: payload, conversationKey: convKey)
    }

    // MARK: - Conversation Key (HKDF-Extract)
    // Can be cached per (privkey, pubkey) pair for performance.

    /// Derives a 32-byte conversation key: HKDF-Extract(IKM=ecdh(priv, pub), salt="nip44-v2")
    static func conversationKey(privkey: [UInt8], pubkeyHex: String) throws -> [UInt8] {
        // Reuse NIP-04's ECDH to get the shared x-coordinate
        let sharedX = try NIP04.ecdhSharedSecret(privkey: privkey, pubkeyHex: pubkeyHex)

        // HKDF-Extract(IKM = sharedX, salt = "nip44-v2")
        // = HMAC-SHA256(key = "nip44-v2", data = sharedX)
        let saltKey = SymmetricKey(data: Data("nip44-v2".utf8))
        let prk = HMAC<SHA256>.authenticationCode(for: Data(sharedX), using: saltKey)
        return Array(prk)  // 32 bytes
    }

    // MARK: - Encrypt with Known Conversation Key

    static func encryptWithConversationKey(
        plaintext: String,
        conversationKey: [UInt8]
    ) throws -> String {
        // Random 32-byte nonce
        var nonce = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, 32, &nonce) == errSecSuccess else {
            throw Error.encryptionFailed
        }

        let keys = deriveMessageKeys(conversationKey: conversationKey, nonce: nonce)
        let plainBytes = Array(plaintext.utf8)
        // NIP-44 only carries 1 to 65,535 bytes; the length is stored in two bytes.
        guard (1...65_535).contains(plainBytes.count) else { throw Error.encryptionFailed }
        let padded = pad(plainBytes)
        let ciphertext = chacha20(key: keys.chachaKey, nonce: keys.chachaNonce, counter: 0, input: padded)

        // MAC = HMAC-SHA256(key=hmacKey, data=nonce || ciphertext)
        let macKey = SymmetricKey(data: Data(keys.hmacKey))
        let macInput = Data(nonce + ciphertext)
        let mac = Array(HMAC<SHA256>.authenticationCode(for: macInput, using: macKey))

        // Payload: version(1) || nonce(32) || ciphertext || mac(32)
        let payload = [UInt8(0x02)] + nonce + ciphertext + mac
        return Data(payload).base64EncodedString()
    }

    // MARK: - Decrypt with Known Conversation Key

    static func decryptWithConversationKey(
        payload: String,
        conversationKey: [UInt8]
    ) throws -> String {
        guard let data = Data(base64Encoded: payload, options: .ignoreUnknownCharacters) else {
            throw Error.invalidPayload
        }
        let bytes = Array(data)

        // Minimum: version(1) + nonce(32) + padded_min(34) + mac(32) = 99
        guard bytes.count >= 99 else { throw Error.invalidPayload }
        guard bytes[0] == 0x02 else { throw Error.invalidVersion }

        let nonce      = Array(bytes[1..<33])
        let mac        = Array(bytes[(bytes.count - 32)...])
        let ciphertext = Array(bytes[33..<(bytes.count - 32)])

        let keys = deriveMessageKeys(conversationKey: conversationKey, nonce: nonce)

        // Verify MAC before decrypting (authenticate-then-decrypt)
        let macKey = SymmetricKey(data: Data(keys.hmacKey))
        let macInput = Data(nonce + ciphertext)
        let expectedMac = Array(HMAC<SHA256>.authenticationCode(for: macInput, using: macKey))
        // Constant-time compare: a short-circuiting `==` would leak how many MAC bytes matched.
        guard constantTimeEquals(expectedMac, mac) else { throw Error.invalidMac }

        // Decrypt
        let plainpadded = chacha20(key: keys.chachaKey, nonce: keys.chachaNonce, counter: 0, input: ciphertext)

        // Unpad
        guard let plaintext = unpad(plainpadded) else { throw Error.decryptionFailed }
        return plaintext
    }

    // MARK: - Per-Message Key Derivation

    private struct MessageKeys {
        let chachaKey:   [UInt8]  // 32 bytes → ChaCha20 cipher key
        let chachaNonce: [UInt8]  // 12 bytes → ChaCha20 nonce
        let hmacKey:     [UInt8]  // 32 bytes → HMAC-SHA256 MAC key
    }

    /// Derives per-message keys via HKDF-Expand(PRK=conversationKey, info=nonce, length=76).
    private static func deriveMessageKeys(conversationKey: [UInt8], nonce: [UInt8]) -> MessageKeys {
        let expanded = HKDF<SHA256>.expand(
            pseudoRandomKey: SymmetricKey(data: Data(conversationKey)),
            info: Data(nonce),
            outputByteCount: 76
        )
        let kb: [UInt8] = expanded.withUnsafeBytes { Array($0) }
        return MessageKeys(
            chachaKey:   Array(kb[0..<32]),
            chachaNonce: Array(kb[32..<44]),
            hmacKey:     Array(kb[44..<76])
        )
    }

    // MARK: - Padding (prevents length-based traffic analysis)

    /// Calculates the padded plaintext length per NIP-44 spec.
    private static func calcPaddedLen(_ unpadded: Int) -> Int {
        guard unpadded > 0 else { return 32 }
        if unpadded <= 32 { return 32 }
        // nextPower = 2^(floor(log2(unpadded-1)) + 1)
        let bits = Int.bitWidth - (unpadded - 1).leadingZeroBitCount
        let nextPower = 1 << bits
        let chunk = nextPower <= 256 ? 32 : nextPower / 8
        return chunk * ((unpadded + chunk - 1) / chunk)
    }

    /// Encodes: 2-byte big-endian length || plaintext || zero padding to paddedLen.
    private static func pad(_ plaintext: [UInt8]) -> [UInt8] {
        let paddedLen = calcPaddedLen(plaintext.count)
        var result = [UInt8](repeating: 0, count: 2 + paddedLen)
        result[0] = UInt8(plaintext.count >> 8)
        result[1] = UInt8(plaintext.count & 0xFF)
        for (i, b) in plaintext.enumerated() { result[2 + i] = b }
        return result
    }

    /// Decodes padded plaintext → original UTF-8 string.
    private static func unpad(_ padded: [UInt8]) -> String? {
        guard padded.count >= 2 else { return nil }
        let len = (Int(padded[0]) << 8) | Int(padded[1])
        guard len > 0, padded.count == 2 + calcPaddedLen(len) else { return nil }
        return String(bytes: padded[2..<(2 + len)], encoding: .utf8)
    }

    // MARK: - ChaCha20 Stream Cipher (RFC 7539)
    // Pure Swift implementation. key: 32 bytes, nonce: 12 bytes, counter: UInt32.

    static func chacha20(key: [UInt8], nonce: [UInt8], counter: UInt32, input: [UInt8]) -> [UInt8] {
        var output = [UInt8](repeating: 0, count: input.count)
        var blockCounter = counter
        var offset = 0
        while offset < input.count {
            let block = chacha20Block(key: key, counter: blockCounter, nonce: nonce)
            let n = min(64, input.count - offset)
            for i in 0..<n { output[offset + i] = input[offset + i] ^ block[i] }
            offset += 64
            blockCounter &+= 1
        }
        return output
    }

    private static func chacha20Block(key: [UInt8], counter: UInt32, nonce: [UInt8]) -> [UInt8] {
        // Initial state: 4 constants + 8 key words + 1 counter + 3 nonce words
        var s = [UInt32](repeating: 0, count: 16)
        s[0]  = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for i in 0..<8 { s[4 + i] = le32(key, i * 4) }
        s[12] = counter
        s[13] = le32(nonce, 0); s[14] = le32(nonce, 4); s[15] = le32(nonce, 8)

        var w = s
        for _ in 0..<10 {
            qr(&w, 0, 4, 8, 12); qr(&w, 1, 5, 9, 13); qr(&w, 2, 6, 10, 14); qr(&w, 3, 7, 11, 15)
            qr(&w, 0, 5, 10, 15); qr(&w, 1, 6, 11, 12); qr(&w, 2, 7, 8, 13); qr(&w, 3, 4, 9, 14)
        }
        for i in 0..<16 { w[i] = w[i] &+ s[i] }

        var out = [UInt8](repeating: 0, count: 64)
        for i in 0..<16 {
            out[i*4]   = UInt8(w[i] & 0xFF)
            out[i*4+1] = UInt8((w[i] >> 8)  & 0xFF)
            out[i*4+2] = UInt8((w[i] >> 16) & 0xFF)
            out[i*4+3] = UInt8((w[i] >> 24) & 0xFF)
        }
        return out
    }

    @inline(__always)
    private static func qr(_ s: inout [UInt32], _ a: Int, _ b: Int, _ c: Int, _ d: Int) {
        s[a] = s[a] &+ s[b]; s[d] ^= s[a]; s[d] = s[d] << 16 | s[d] >> 16
        s[c] = s[c] &+ s[d]; s[b] ^= s[c]; s[b] = s[b] << 12 | s[b] >> 20
        s[a] = s[a] &+ s[b]; s[d] ^= s[a]; s[d] = s[d] << 8  | s[d] >> 24
        s[c] = s[c] &+ s[d]; s[b] ^= s[c]; s[b] = s[b] << 7  | s[b] >> 25
    }

    @inline(__always)
    private static func le32(_ b: [UInt8], _ o: Int) -> UInt32 {
        UInt32(b[o]) | (UInt32(b[o+1]) << 8) | (UInt32(b[o+2]) << 16) | (UInt32(b[o+3]) << 24)
    }
}
