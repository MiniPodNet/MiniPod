import Foundation

// MARK: - NIP-19 Bech32 Encoding/Decoding
// Reference: https://github.com/nostr-protocol/nostr/blob/master/17.md

enum NIP19 {

    // MARK: - Encode

    static func encodePubkey(hexPubkey: String) throws -> String {
        let bytes = try hexToBytes(hexPubkey)
        return try bech32Encode(hrp: "npub", data: bytes)
    }

    static func encodePrivkey(hexPrivkey: String) throws -> String {
        let bytes = try hexToBytes(hexPrivkey)
        return try bech32Encode(hrp: "nsec", data: bytes)
    }

    static func encode(hrp: String, bytes: [UInt8]) throws -> String {
        try bech32Encode(hrp: hrp, data: bytes)
    }

    static func encodeNote(hexId: String) throws -> String {
        let bytes = try hexToBytes(hexId)
        return try bech32Encode(hrp: "note", data: bytes)
    }

    /// Encodes an event pointer as a TLV `nevent1...` string.
    /// Relay hints let a receiving client find the event even when it lives on a
    /// relay outside that client's default set — always pass them when known.
    static func encodeEvent(
        hexId: String,
        relays: [String] = [],
        authorHex: String? = nil,
        kind: Int? = nil
    ) throws -> String {
        let idBytes = try hexToBytes(hexId)
        guard idBytes.count == 32 else {
            throw NIP19Error.invalidFormat("Event id must be 32 bytes")
        }

        var tlv: [UInt8] = [0x00, 32] + idBytes

        for relay in relays {
            let relayBytes = Array(relay.utf8)
            // TLV length field is a single byte; skip hints that can't fit.
            guard !relayBytes.isEmpty, relayBytes.count <= 255 else { continue }
            tlv += [0x01, UInt8(relayBytes.count)] + relayBytes
        }

        if let authorHex,
           let authorBytes = try? hexToBytes(authorHex),
           authorBytes.count == 32 {
            tlv += [0x02, 32] + authorBytes
        }

        if let kind, kind >= 0, kind <= UInt32.max {
            let k = UInt32(kind)
            tlv += [0x03, 4,
                    UInt8((k >> 24) & 0xff), UInt8((k >> 16) & 0xff),
                    UInt8((k >> 8) & 0xff), UInt8(k & 0xff)]
        }

        return try bech32Encode(hrp: "nevent", data: tlv)
    }

    // MARK: - Decode

    struct DecodedEntity {
        let hrp: String      // "npub", "nsec", "note"
        let hex: String      // hex representation of decoded data
    }

    static func decode(_ bech32String: String) throws -> DecodedEntity {
        let (hrp, data) = try bech32Decode(bech32String)
        let bytes = try convertBits(from: 5, to: 8, pad: false, idata: data)
        let hex = bytesToHex(bytes)
        return DecodedEntity(hrp: hrp, hex: hex)
    }

    // MARK: - Bech32 Implementation (BIP173)

    private static let charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private static let charsetRev: [Int8] = {
        var rev = [Int8](repeating: -1, count: 128)
        for (i, c) in charset.enumerated() {
            guard let ascii = c.asciiValue else {
                preconditionFailure("BIP173 charset contains non-ASCII character: \(c)")
            }
            rev[Int(ascii)] = Int8(i)
        }
        return rev
    }()

    private static func bech32Polymod(_ values: [UInt8]) -> UInt32 {
        var chk: UInt32 = 1
        for v in values {
            let b = chk >> 25
            chk = (chk & 0x1ffffff) << 5 ^ UInt32(v)
            for i in 0..<5 {
                if (b >> i) & 1 == 1 {
                    chk ^= [0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3][i]
                }
            }
        }
        return chk
    }

    private static func bech32HrpExpand(_ hrp: String) -> [UInt8] {
        var result = [UInt8]()
        for c in hrp.unicodeScalars {
            result.append(UInt8(c.value >> 5))
        }
        result.append(0)
        for c in hrp.unicodeScalars {
            result.append(UInt8(c.value & 31))
        }
        return result
    }

    private static func bech32Encode(hrp: String, data: [UInt8]) throws -> String {
        let converted = try convertBits(from: 8, to: 5, pad: true, idata: data)
        var combined = bech32HrpExpand(hrp) + converted + [0, 0, 0, 0, 0, 0]
        let polymod = bech32Polymod(combined) ^ 1
        var checksum = [UInt8]()
        for i in 0..<6 {
            checksum.append(UInt8((polymod >> (5 * (5 - i))) & 31))
        }
        let dataWithCheck = converted + checksum
        return hrp + "1" + String(dataWithCheck.map { charset[charset.index(charset.startIndex, offsetBy: Int($0))] })
    }

    private static func bech32Decode(_ bech32: String) throws -> (hrp: String, data: [UInt8]) {
        let lower = bech32.lowercased()
        guard let sep = lower.lastIndex(of: "1") else {
            throw NIP19Error.invalidFormat("No separator '1'")
        }
        let hrp = String(lower[lower.startIndex..<sep])
        // BIP173: plain visible ASCII only. Links come from strangers.
        guard !hrp.isEmpty, hrp.unicodeScalars.allSatisfy({ (33...126).contains($0.value) }) else {
            throw NIP19Error.invalidFormat("Invalid prefix")
        }
        let dataPart = String(lower[lower.index(after: sep)...])
        guard dataPart.count >= 6 else { throw NIP19Error.invalidFormat("Too short") }
        var data = [UInt8]()
        for c in dataPart {
            guard let ascii = c.asciiValue, ascii < 128,
                  charsetRev[Int(ascii)] >= 0 else {
                throw NIP19Error.invalidFormat("Invalid character: \(c)")
            }
            data.append(UInt8(charsetRev[Int(ascii)]))
        }
        var combined = bech32HrpExpand(hrp) + data
        guard bech32Polymod(combined) == 1 else {
            throw NIP19Error.invalidChecksum
        }
        return (hrp, Array(data.dropLast(6)))
    }

    private static func convertBits(from fromBits: Int, to toBits: Int, pad: Bool, idata: [UInt8]) throws -> [UInt8] {
        var acc = 0, bits = 0
        var result = [UInt8]()
        let maxv = (1 << toBits) - 1
        for value in idata {
            acc = (acc << fromBits) | Int(value)
            bits += fromBits
            while bits >= toBits {
                bits -= toBits
                result.append(UInt8((acc >> bits) & maxv))
            }
        }
        if pad {
            if bits > 0 { result.append(UInt8((acc << (toBits - bits)) & maxv)) }
        } else if bits >= fromBits || ((acc << (toBits - bits)) & maxv) != 0 {
            throw NIP19Error.invalidFormat("Invalid padding")
        }
        return result
    }

    // MARK: - Hex Utilities

    static func hexToBytes(_ hex: String) throws -> [UInt8] {
        let h = hex.hasPrefix("0x") ? String(hex.dropFirst(2)) : hex
        guard h.count % 2 == 0 else { throw NIP19Error.invalidFormat("Odd hex length") }
        var bytes = [UInt8]()
        var idx = h.startIndex
        while idx < h.endIndex {
            let nextIdx = h.index(idx, offsetBy: 2)
            guard let byte = UInt8(h[idx..<nextIdx], radix: 16) else {
                throw NIP19Error.invalidFormat("Invalid hex character")
            }
            bytes.append(byte)
            idx = nextIdx
        }
        return bytes
    }

    static func bytesToHex(_ bytes: [UInt8]) -> String {
        bytes.map { String(format: "%02x", $0) }.joined()
    }
}

// MARK: - Errors

enum NIP19Error: LocalizedError {
    case invalidFormat(String)
    case invalidChecksum

    var errorDescription: String? {
        switch self {
        case .invalidFormat(let msg): return "Invalid NIP-19 format: \(msg)"
        case .invalidChecksum: return "Invalid NIP-19 checksum"
        }
    }
}

// MARK: - ASCII Extension

private extension Character {
    var asciiValue: UInt8? {
        guard isASCII, let scalar = unicodeScalars.first else { return nil }
        return UInt8(scalar.value)
    }
}

// MARK: - Display names

/// What to call someone. Profiles are optional on Nostr, and many are missing or have an
/// empty name, so the fallback is a shortened npub (the public, shareable form of the key)
/// rather than raw hex, which looks like random numbers.
enum NostrName {
    static func shortNpub(_ hexPubkey: String) -> String {
        guard let npub = try? NIP19.encodePubkey(hexPubkey: hexPubkey), npub.count > 16 else {
            return String(hexPubkey.prefix(8))
        }
        return String(npub.prefix(10)) + "…" + String(npub.suffix(4))
    }

    /// The chosen display name, then the username, then a short npub.
    static func display(from json: [String: Any], pubkey: String) -> String {
        for key in ["display_name", "displayName", "name"] {
            if let value = (json[key] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty {
                return value
            }
        }
        return shortNpub(pubkey)
    }
}
