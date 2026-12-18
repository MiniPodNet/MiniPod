import Foundation

// MARK: - NIP-46: Nostr Connect (Bunker)
// `bunker://` URI parsing. The live remote-signer client is in NIP46Client.swift.

enum BunkerSession {
    struct ParsedURI {
        let remotePubkey: String
        let relays: [String]
        let secret: String?
    }

    static func parseURI(_ uri: String) throws -> ParsedURI {
        guard uri.hasPrefix("bunker://") else {
            throw KeyError.invalidBunkerURI
        }
        // bunker://<pubkey>?relay=wss://...&secret=...
        let withoutScheme = String(uri.dropFirst("bunker://".count))
        // Split on the first '?' only. Relay URLs are percent-encoded, but may contain '?'.
        let qParts = withoutScheme.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
        let pubkey = qParts[0].lowercased()

        guard pubkey.count == 64,
              pubkey.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) })
        else { throw KeyError.invalidBunkerURI }

        var relays: [String] = []
        var secret: String? = nil

        if qParts.count > 1 {
            let params = qParts[1].components(separatedBy: "&")
            for param in params {
                let kv = param.components(separatedBy: "=")
                if kv.count >= 2 {
                    let key = kv[0]
                    let value = kv[1...].joined(separator: "=")
                    if key == "relay", let decoded = value.removingPercentEncoding {
                        if RelayURLValidator.isAllowed(decoded) {
                            relays.append(decoded)
                        }
                    } else if key == "secret" {
                        // NIP-46 secrets are arbitrary tokens (not necessarily 64-hex), so
                        // accept any non-empty percent-decoded value — reject only an empty one.
                        let decoded = value.removingPercentEncoding ?? value
                        guard !decoded.isEmpty else { throw KeyError.invalidBunkerURI }
                        secret = decoded
                    }
                }
            }
        }

        guard !relays.isEmpty else { throw KeyError.invalidBunkerURI }
        return ParsedURI(remotePubkey: pubkey, relays: relays, secret: secret)
    }
}

// MARK: - Relay URL Validation

enum RelayURLValidator {
    /// Relays must use encrypted wss://. Plain ws:// exposes traffic on the network, so it's
    /// only accepted for a relay running on this device, which is useful for development.
    static func isAllowed(_ string: String) -> Bool {
        guard let url = URL(string: string),
              let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(),
              !host.isEmpty else { return false }
        if scheme == "wss" { return true }
        return scheme == "ws" && (host == "localhost" || host == "127.0.0.1" || host == "::1")
    }
}
