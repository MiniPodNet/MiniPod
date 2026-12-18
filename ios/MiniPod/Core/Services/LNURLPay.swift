import Foundation

// MARK: - LNURL-pay (Lightning addresses)
// Asks a Lightning address's server for an invoice and checks it charges exactly the amount
// chosen. The server is run by a stranger, so nothing it says is trusted beyond that.

enum LNURLPay {
    /// `zapRequest` is asked for only when the server accepts Nostr zaps; leave it out to pay
    /// without telling anyone (chat zaps).
    static func invoice(lightningAddress: String, amountSats: Int,
                        zapRequest: (() async -> String?)? = nil) async throws -> String {
        let parts = lightningAddress.split(separator: "@", maxSplits: 1)
        guard parts.count == 2 else { throw ZapError.noLightningAddress }

        let username = String(parts[0])
        let domain   = String(parts[1])

        guard !domain.isEmpty,
              !domain.contains("/"), !domain.contains("\\"),
              !domain.contains("#"), !domain.contains("?"), !domain.contains("@")
        else { throw ZapError.noLightningAddress }

        guard let encodedUsername = username.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let lnurlURL = URLSafety.publicHTTPS("https://\(domain)/.well-known/lnurlp/\(encodedUsername)")
        else { throw ZapError.noLightningAddress }

        let (lnurlData, _) = try await URLSession.shared.data(from: lnurlURL)
        guard let info = try? JSONSerialization.jsonObject(with: lnurlData) as? [String: Any],
              let callbackStr = info["callback"] as? String,
              let callbackURL = URLSafety.publicHTTPS(callbackStr),
              var components = URLComponents(url: callbackURL, resolvingAgainstBaseURL: false)
        else { throw ZapError.lnurlFetchFailed }

        // The amount is the value the user chose, so only the receiver's own LNURL limits
        // (in millisats) apply.
        let minSendable = (info["minSendable"] as? Int) ?? 1_000
        let maxSendable = (info["maxSendable"] as? Int) ?? 1_000_000_000
        let (amount, overflow) = amountSats.multipliedReportingOverflow(by: 1_000)
        guard !overflow, amount > 0 else { throw ZapError.invoiceFetchFailed }
        guard amount >= minSendable else { throw ZapError.amountBelowMinimum(minSendable / 1_000) }
        guard amount <= maxSendable else { throw ZapError.amountAboveMaximum(maxSendable / 1_000) }
        let allowsNostr = (info["allowsNostr"] as? Bool) ?? false

        var queryItems = components.queryItems ?? []
        queryItems.append(URLQueryItem(name: "amount", value: "\(amount)"))
        if allowsNostr, let zapRequest, let json = await zapRequest() {
            queryItems.append(URLQueryItem(name: "nostr", value: json))
        }
        components.queryItems = queryItems
        guard let invoiceURL = components.url else { throw ZapError.invoiceFetchFailed }

        let (invoiceData, _) = try await URLSession.shared.data(from: invoiceURL)
        guard let invoiceInfo = try? JSONSerialization.jsonObject(with: invoiceData) as? [String: Any],
              let bolt11 = invoiceInfo["pr"] as? String
        else { throw ZapError.invoiceFetchFailed }

        guard Bolt11.amountMsats(bolt11) == amount else { throw ZapError.invoiceAmountMismatch }
        return bolt11
    }
}
