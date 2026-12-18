import Foundation
import CommonCrypto
import CryptoKit
import Security

// MARK: - NIP-49: password-encrypted private key (ncryptsec)
// The key is encrypted on the device with a password only its owner knows, so the result can be
// kept in Files, a password manager or an email. Other Nostr apps that support NIP-49 open it too.
// Key from password: scrypt (r 8, p 1). Encryption: XChaCha20-Poly1305.

enum NIP49 {
    enum Failure: LocalizedError {
        case notABackup, wrongPassword, tooHeavy, failed

        var errorDescription: String? {
            switch self {
            case .notABackup: return "That isn't a complete encrypted backup. It should start with ncryptsec1."
            case .wrongPassword: return "Wrong password for this backup."
            case .tooHeavy: return "This backup needs more memory than a phone has. Open it on a computer."
            case .failed: return "Couldn't create the backup. Try again."
            }
        }
    }

    /// 2^16 rounds: 64 MB of memory per guess, NIP-49's baseline.
    private static let defaultLogN: UInt8 = 16
    /// 2^20 needs 1 GB, more than iOS lets an app use.
    private static let maxLogN: UInt8 = 19

    /// Slow on purpose; call it off the main thread.
    static func encrypt(privateKey: [UInt8], password: String) throws -> String {
        guard privateKey.count == 32 else { throw Failure.failed }
        let salt = try random(16)
        let nonce = try random(24)
        let security: UInt8 = 0x02      // how the key was handled before isn't tracked
        var key = try scrypt(password: password, salt: salt, logN: defaultLogN)
        defer { wipe(&key) }
        let sealed = try ChaChaPoly.seal(Data(privateKey), using: subkey(key, nonce),
                                         nonce: ietfNonce(nonce), authenticating: Data([security]))
        let payload: [UInt8] = [0x02, defaultLogN] + salt + nonce + [security] + Array(sealed.ciphertext) + Array(sealed.tag)
        return try NIP19.encode(hrp: "ncryptsec", bytes: payload)
    }

    /// Slow on purpose; call it off the main thread.
    static func decrypt(_ text: String, password: String) throws -> [UInt8] {
        guard let decoded = try? NIP19.decode(text.trimmingCharacters(in: .whitespacesAndNewlines)), decoded.hrp == "ncryptsec",
              let bytes = try? NIP19.hexToBytes(decoded.hex), bytes.count == 91, bytes[0] == 0x02 else { throw Failure.notABackup }
        let logN = bytes[1]
        guard logN >= 1 else { throw Failure.notABackup }
        guard logN <= maxLogN else { throw Failure.tooHeavy }
        let salt = Array(bytes[2..<18]), nonce = Array(bytes[18..<42])
        var key = try scrypt(password: password, salt: salt, logN: logN)
        defer { wipe(&key) }
        do {
            let box = try ChaChaPoly.SealedBox(nonce: ietfNonce(nonce), ciphertext: Data(bytes[43..<75]), tag: Data(bytes[75..<91]))
            return Array(try ChaChaPoly.open(box, using: subkey(key, nonce), authenticating: Data([bytes[42]])))
        } catch {
            throw Failure.wrongPassword
        }
    }

    // MARK: XChaCha20: HChaCha20 turns the long nonce into a one-time key for ordinary ChaCha20

    private static func ietfNonce(_ nonce: [UInt8]) throws -> ChaChaPoly.Nonce {
        try ChaChaPoly.Nonce(data: Data([0, 0, 0, 0] + nonce[16..<24]))
    }

    private static func subkey(_ key: [UInt8], _ nonce: [UInt8]) -> SymmetricKey {
        func word(_ bytes: [UInt8], _ i: Int) -> UInt32 {
            UInt32(bytes[i]) | UInt32(bytes[i + 1]) << 8 | UInt32(bytes[i + 2]) << 16 | UInt32(bytes[i + 3]) << 24
        }
        var s: [UInt32] = [0x61707865, 0x3320646e, 0x79622d32, 0x6b206574]
        for i in 0..<8 { s.append(word(key, i * 4)) }
        for i in 0..<4 { s.append(word(nonce, i * 4)) }
        func rotate(_ x: UInt32, _ n: UInt32) -> UInt32 { x << n | x >> (32 - n) }
        func quarter(_ a: Int, _ b: Int, _ c: Int, _ d: Int) {
            s[a] = s[a] &+ s[b]; s[d] = rotate(s[d] ^ s[a], 16)
            s[c] = s[c] &+ s[d]; s[b] = rotate(s[b] ^ s[c], 12)
            s[a] = s[a] &+ s[b]; s[d] = rotate(s[d] ^ s[a], 8)
            s[c] = s[c] &+ s[d]; s[b] = rotate(s[b] ^ s[c], 7)
        }
        for _ in 0..<10 {
            quarter(0, 4, 8, 12); quarter(1, 5, 9, 13); quarter(2, 6, 10, 14); quarter(3, 7, 11, 15)
            quarter(0, 5, 10, 15); quarter(1, 6, 11, 12); quarter(2, 7, 8, 13); quarter(3, 4, 9, 14)
        }
        var out = Data()
        for w in [s[0], s[1], s[2], s[3], s[12], s[13], s[14], s[15]] {
            withUnsafeBytes(of: w.littleEndian) { out.append(contentsOf: $0) }
        }
        return SymmetricKey(data: out)
    }

    // MARK: scrypt (RFC 7914), r 8, p 1, 32-byte key

    private static func scrypt(password: String, salt: [UInt8], logN: UInt8) throws -> [UInt8] {
        // NFKC, so the same password typed on another device gives the same bytes.
        let pass = Array(password.precomposedStringWithCompatibilityMapping.utf8)
        let words = 32 * 8              // one block: 128 * r bytes
        let n = 1 << Int(logN)

        var block = try pbkdf2(pass, salt, count: words * 4)
        let x = UnsafeMutablePointer<UInt32>.allocate(capacity: words)
        let y = UnsafeMutablePointer<UInt32>.allocate(capacity: words)
        defer {
            x.update(repeating: 0, count: words); x.deallocate()
            y.update(repeating: 0, count: words); y.deallocate()
        }
        guard let raw = malloc(n * words * 4) else { throw Failure.tooHeavy }
        defer { memset(raw, 0, n * words * 4); free(raw) }
        let v = raw.bindMemory(to: UInt32.self, capacity: n * words)

        block.withUnsafeBytes { memcpy(x, $0.baseAddress!, words * 4) }     // Apple devices are little-endian
        for i in 0..<n {
            memcpy(v + i * words, x, words * 4)
            blockMix(x, y, words)
        }
        for _ in 0..<n {
            let j = Int(x[words - 16]) & (n - 1)
            let source = v + j * words
            var k = 0
            while k < words { x[k] ^= source[k]; k &+= 1 }
            blockMix(x, y, words)
        }
        block.withUnsafeMutableBytes { _ = memcpy($0.baseAddress!, x, words * 4) }
        defer { wipe(&block) }
        return try pbkdf2(pass, block, count: 32)
    }

    /// Mixes `x` in place, using `y` as scratch space.
    private static func blockMix(_ x: UnsafeMutablePointer<UInt32>, _ y: UnsafeMutablePointer<UInt32>, _ words: Int) {
        withUnsafeTemporaryAllocation(of: UInt32.self, capacity: 16) { buffer in
            let t = buffer.baseAddress!
            memcpy(t, x + (words - 16), 64)
            let blocks = words / 16
            for i in 0..<blocks {
                salsa8(t, xoring: x + i * 16)
                memcpy(y + ((i & 1) * (blocks / 2) + i / 2) * 16, t, 64)
            }
            memcpy(x, y, words * 4)
        }
    }

    private static func salsa8(_ t: UnsafeMutablePointer<UInt32>, xoring b: UnsafeMutablePointer<UInt32>) {
        var k = 0
        while k < 16 { t[k] ^= b[k]; k &+= 1 }
        var x0 = t[0], x1 = t[1], x2 = t[2], x3 = t[3], x4 = t[4], x5 = t[5], x6 = t[6], x7 = t[7]
        var x8 = t[8], x9 = t[9], x10 = t[10], x11 = t[11], x12 = t[12], x13 = t[13], x14 = t[14], x15 = t[15]
        var u: UInt32
        for _ in 0..<4 {
            u = x0 &+ x12; x4 ^= u << 7 | u >> 25
            u = x4 &+ x0; x8 ^= u << 9 | u >> 23
            u = x8 &+ x4; x12 ^= u << 13 | u >> 19
            u = x12 &+ x8; x0 ^= u << 18 | u >> 14
            u = x5 &+ x1; x9 ^= u << 7 | u >> 25
            u = x9 &+ x5; x13 ^= u << 9 | u >> 23
            u = x13 &+ x9; x1 ^= u << 13 | u >> 19
            u = x1 &+ x13; x5 ^= u << 18 | u >> 14
            u = x10 &+ x6; x14 ^= u << 7 | u >> 25
            u = x14 &+ x10; x2 ^= u << 9 | u >> 23
            u = x2 &+ x14; x6 ^= u << 13 | u >> 19
            u = x6 &+ x2; x10 ^= u << 18 | u >> 14
            u = x15 &+ x11; x3 ^= u << 7 | u >> 25
            u = x3 &+ x15; x7 ^= u << 9 | u >> 23
            u = x7 &+ x3; x11 ^= u << 13 | u >> 19
            u = x11 &+ x7; x15 ^= u << 18 | u >> 14
            u = x0 &+ x3; x1 ^= u << 7 | u >> 25
            u = x1 &+ x0; x2 ^= u << 9 | u >> 23
            u = x2 &+ x1; x3 ^= u << 13 | u >> 19
            u = x3 &+ x2; x0 ^= u << 18 | u >> 14
            u = x5 &+ x4; x6 ^= u << 7 | u >> 25
            u = x6 &+ x5; x7 ^= u << 9 | u >> 23
            u = x7 &+ x6; x4 ^= u << 13 | u >> 19
            u = x4 &+ x7; x5 ^= u << 18 | u >> 14
            u = x10 &+ x9; x11 ^= u << 7 | u >> 25
            u = x11 &+ x10; x8 ^= u << 9 | u >> 23
            u = x8 &+ x11; x9 ^= u << 13 | u >> 19
            u = x9 &+ x8; x10 ^= u << 18 | u >> 14
            u = x15 &+ x14; x12 ^= u << 7 | u >> 25
            u = x12 &+ x15; x13 ^= u << 9 | u >> 23
            u = x13 &+ x12; x14 ^= u << 13 | u >> 19
            u = x14 &+ x13; x15 ^= u << 18 | u >> 14
        }
        t[0] = t[0] &+ x0; t[1] = t[1] &+ x1; t[2] = t[2] &+ x2; t[3] = t[3] &+ x3
        t[4] = t[4] &+ x4; t[5] = t[5] &+ x5; t[6] = t[6] &+ x6; t[7] = t[7] &+ x7
        t[8] = t[8] &+ x8; t[9] = t[9] &+ x9; t[10] = t[10] &+ x10; t[11] = t[11] &+ x11
        t[12] = t[12] &+ x12; t[13] = t[13] &+ x13; t[14] = t[14] &+ x14; t[15] = t[15] &+ x15
    }

    private static func pbkdf2(_ password: [UInt8], _ salt: [UInt8], count: Int) throws -> [UInt8] {
        var out = [UInt8](repeating: 0, count: count)
        let status = password.withUnsafeBytes { p in
            CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), p.bindMemory(to: CChar.self).baseAddress, password.count,
                                 salt, salt.count, CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 1, &out, count)
        }
        guard status == kCCSuccess else { throw Failure.failed }
        return out
    }

    private static func random(_ count: Int) throws -> [UInt8] {
        var bytes = [UInt8](repeating: 0, count: count)
        guard SecRandomCopyBytes(kSecRandomDefault, count, &bytes) == errSecSuccess else { throw Failure.failed }
        return bytes
    }

    private static func wipe(_ bytes: inout [UInt8]) {
        for i in bytes.indices { bytes[i] = 0 }
    }
}
