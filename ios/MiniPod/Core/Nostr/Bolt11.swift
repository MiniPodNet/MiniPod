import Foundation

// MARK: - BOLT-11
// Reads the amount from a Lightning invoice's human-readable part. Used to confirm that an
// invoice from a third-party LNURL server charges exactly what the user agreed to pay.

enum Bolt11 {
    /// All the bitcoin there will ever be, in sats. No real payment is larger, and staying under it
    /// keeps sums and the change to millisatoshis from overflowing, which would crash the app.
    static let maxSats = 2_100_000_000_000_000

    /// The invoice amount in millisatoshis. Nil if the invoice is malformed, isn't for
    /// Bitcoin mainnet, or doesn't state an amount.
    static func amountMsats(_ invoice: String) -> Int? {
        var text = invoice.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if text.hasPrefix("lightning:") { text.removeFirst("lightning:".count) }

        guard text.hasPrefix("lnbc"), let separator = text.lastIndex(of: "1") else { return nil }
        var amount = String(text[text.index(text.startIndex, offsetBy: 4)..<separator])
        guard !amount.isEmpty else { return nil }

        // Millisatoshis per unit for each multiplier; no multiplier means whole bitcoin.
        var multiplier = 100_000_000_000
        var divisor = 1
        switch amount.last {
        case "m": multiplier = 100_000_000; amount.removeLast()
        case "u": multiplier = 100_000; amount.removeLast()
        case "n": multiplier = 100; amount.removeLast()
        case "p": multiplier = 1; divisor = 10; amount.removeLast()
        default: break
        }

        guard !amount.isEmpty, amount.allSatisfy(\.isNumber), amount.first != "0", let value = Int(amount) else {
            return nil
        }
        // A pico-bitcoin amount must be a whole number of millisatoshis.
        guard value % divisor == 0 else { return nil }
        let (msats, overflow) = (value / divisor).multipliedReportingOverflow(by: multiplier)
        return overflow || msats > maxSats * 1_000 ? nil : msats
    }
}
