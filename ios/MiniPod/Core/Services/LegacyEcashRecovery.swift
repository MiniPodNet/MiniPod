import CryptoKit
import Foundation

// MARK: - LegacyEcashRecovery
// MiniPod no longer has an eCash wallet, but earlier versions stored Cashu proofs in the
// Keychain. Those proofs are bearer money that only exist on this device, so they are
// never deleted silently. This reads them and exports standard `cashuA` tokens the user can
// redeem in any Cashu wallet. It makes no network requests.

enum LegacyEcashRecovery {
    struct Balance: Identifiable {
        let mintURL: String
        let sats: Int
        let token: String
        var id: String { mintURL }
    }

    private struct Proof: Codable {
        let id: String
        let amount: Int
        let secret: String
        let C: String
    }

    private struct TokenEntry: Encodable {
        let mint: String
        let proofs: [Proof]
    }

    private struct Token: Encodable {
        let token: [TokenEntry]
        let unit: String
    }

    private static let mintListKey = "minipod.cashu.mints"
    private static let quotesKey = "minipod.cashu.pendingQuotes"
    private static let nutzapKey = "minipod.cashu.nutzap.privkey"

    // Older versions lowercased the whole mint URL, which breaks this case-sensitive path.
    private static let correctedMintURLs = [
        "https://mint.minibits.cash/bitcoin": "https://mint.minibits.cash/Bitcoin"
    ]

    static func balances() -> [Balance] {
        storedMintURLs().compactMap { mintURL in
            guard let json = try? KeychainService.load(key: proofsKey(for: mintURL)),
                  let data = json.data(using: .utf8),
                  let proofs = try? JSONDecoder().decode([Proof].self, from: data),
                  !proofs.isEmpty else { return nil }

            let mint = correctedMintURLs[mintURL] ?? mintURL
            let token = Token(token: [TokenEntry(mint: mint, proofs: proofs)], unit: "sat")
            guard let encoded = try? JSONEncoder().encode(token) else { return nil }
            let base64URL = encoded.base64EncodedString()
                .replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_")
                .replacingOccurrences(of: "=", with: "")
            return Balance(
                mintURL: mint,
                sats: proofs.reduce(0) { $0 + $1.amount },
                token: "cashuA\(base64URL)"
            )
        }
    }

    /// Permanently removes all legacy wallet data from the Keychain and UserDefaults.
    static func deleteAll() {
        for mintURL in storedMintURLs() {
            try? KeychainService.delete(key: proofsKey(for: mintURL))
            try? KeychainService.delete(key: pendingKey(for: mintURL))
        }
        try? KeychainService.delete(key: mintListKey)
        try? KeychainService.delete(key: quotesKey)
        try? KeychainService.delete(key: nutzapKey)
        UserDefaults.standard.removeObject(forKey: quotesKey)
    }

    private static func storedMintURLs() -> [String] {
        guard let json = try? KeychainService.load(key: mintListKey),
              let data = json.data(using: .utf8),
              let urls = try? JSONDecoder().decode([String].self, from: data) else { return [] }
        return urls
    }

    private static func proofsKey(for mintURL: String) -> String {
        "minipod.cashu.proofs.\(shortHash(mintURL))"
    }

    private static func pendingKey(for mintURL: String) -> String {
        "minipod.cashu.pending.\(shortHash(mintURL))"
    }

    private static func shortHash(_ value: String) -> String {
        String(SHA256.hash(data: Data(value.utf8))
            .map { String(format: "%02x", $0) }
            .joined()
            .prefix(16))
    }
}
