/**
 * Reads the amount from a Lightning invoice's human-readable part, in millisatoshis.
 * Returns null if the invoice is malformed, isn't for Bitcoin mainnet, has no amount, or is
 * too large to represent exactly (such an invoice is never a valid zap, so it's refused).
 * Used to confirm a third-party LNURL server charges exactly what the user agreed to pay.
 * Mirrors the native apps' Bolt11 helper.
 */
export function bolt11AmountMsats(invoice: string): number | null {
  let text = invoice.trim().toLowerCase()
  if (text.startsWith('lightning:')) text = text.slice('lightning:'.length)
  if (!text.startsWith('lnbc')) return null

  const separator = text.lastIndexOf('1')
  if (separator < 4) return null
  let amount = text.slice(4, separator)
  if (!amount) return null

  // Millisatoshis per unit for each multiplier; no multiplier means whole bitcoin.
  let multiplier = 100_000_000_000
  let divisor = 1
  const unit = amount[amount.length - 1]
  if (unit === 'm') multiplier = 100_000_000
  else if (unit === 'u') multiplier = 100_000
  else if (unit === 'n') multiplier = 100
  else if (unit === 'p') { multiplier = 1; divisor = 10 }
  if ('munp'.includes(unit)) amount = amount.slice(0, -1)

  if (!/^[1-9][0-9]*$/.test(amount)) return null
  const value = Number(amount)
  if (!Number.isSafeInteger(value)) return null
  // A pico-bitcoin amount must be a whole number of millisatoshis.
  if (value % divisor !== 0) return null
  const msats = (value / divisor) * multiplier
  return Number.isSafeInteger(msats) ? msats : null
}
