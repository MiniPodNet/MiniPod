package net.minipod.android.core.nostr

/**
 * Reads the amount from a Lightning invoice's human-readable part. Used to confirm that an
 * invoice from a third-party LNURL server charges exactly what the user agreed to pay.
 * Mirrors iOS `Bolt11.swift`.
 */
object Bolt11 {
    /**
     * The invoice amount in millisatoshis. Null if the invoice is malformed, isn't for
     * Bitcoin mainnet, or doesn't state an amount.
     */
    fun amountMsats(invoice: String): Long? {
        var text = invoice.trim().lowercase()
        if (text.startsWith("lightning:")) text = text.removePrefix("lightning:")

        if (!text.startsWith("lnbc")) return null
        val separator = text.lastIndexOf('1')
        if (separator < 4) return null
        var amount = text.substring(4, separator)
        if (amount.isEmpty()) return null

        // Millisatoshis per unit for each multiplier; no multiplier means whole bitcoin.
        var multiplier = 100_000_000_000L
        var divisor = 1L
        when (amount.last()) {
            'm' -> { multiplier = 100_000_000L; amount = amount.dropLast(1) }
            'u' -> { multiplier = 100_000L; amount = amount.dropLast(1) }
            'n' -> { multiplier = 100L; amount = amount.dropLast(1) }
            'p' -> { multiplier = 1L; divisor = 10L; amount = amount.dropLast(1) }
        }

        if (amount.isEmpty() || !amount.all { it.isDigit() } || amount.first() == '0') return null
        val value = amount.toLongOrNull() ?: return null
        // A pico-bitcoin amount must be a whole number of millisatoshis.
        if (value % divisor != 0L) return null
        return runCatching { Math.multiplyExact(value / divisor, multiplier) }.getOrNull()
    }
}
