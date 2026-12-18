// Checks for what strangers can send the web server: events from relays, and relay addresses
// written inside a clip link. The apps do the same checks themselves; this is for link previews.

import { createHash } from 'node:crypto'
import { lookup } from 'node:dns/promises'
import { isIP } from 'node:net'
import { schnorr } from '@noble/curves/secp256k1'

const HEX64 = /^[0-9a-f]{64}$/
const HEX128 = /^[0-9a-f]{128}$/

/** True only when the event is well formed, its id matches its content and its author signed it. */
export function isSignedEvent(event) {
  try {
    if (!event || typeof event !== 'object') return false
    const { id, pubkey, created_at, kind, tags, content, sig } = event
    if (!HEX64.test(id) || !HEX64.test(pubkey) || !HEX128.test(sig)) return false
    if (!Number.isInteger(created_at) || !Number.isInteger(kind) || typeof content !== 'string') return false
    if (!Array.isArray(tags) || !tags.every((tag) => Array.isArray(tag) && tag.every((v) => typeof v === 'string'))) return false
    const hash = createHash('sha256').update(JSON.stringify([0, pubkey, created_at, kind, tags, content])).digest('hex')
    return hash === id && schnorr.verify(sig, id, pubkey)
  } catch {
    return false
  }
}

/** An address on the open internet: not this machine, a private network or a cloud's internal one. */
export function isPublicAddress(address) {
  const family = isIP(address)
  if (family === 4) {
    const [a, b, c] = address.split('.').map(Number)
    return !(a === 0 || a === 10 || a === 127 || a >= 224
      || (a === 100 && b >= 64 && b <= 127)
      || (a === 169 && b === 254)
      || (a === 172 && b >= 16 && b <= 31)
      || (a === 192 && (b === 168 || (b === 0 && (c === 0 || c === 2))))
      || (a === 198 && (b === 18 || b === 19 || (b === 51 && c === 100)))
      || (a === 203 && b === 0 && c === 113))
  }
  // Global IPv6 is 2000::/3. 2001:0-1ff (Teredo and other special uses), 2001:db8 (examples) and
  // 2002 (6to4) can hide an IPv4 address or lead nowhere.
  if (family === 6) return /^[23][0-9a-f]{3}:/i.test(address) && !/^(2002:|2001:(db8|[01]?[0-9a-f]{1,2}|):)/i.test(address)
  return false
}

/** A relay named in a link: wss on the normal port, with an ordinary public host name. */
export function isPublicRelayUrl(value) {
  let url
  try { url = new URL(value) } catch { return false }
  const host = url.hostname.toLowerCase()
  return url.protocol === 'wss:' && url.port === '' && !url.username && !url.password
    && value.length <= 200
    && /^([a-z0-9]([a-z0-9-]*[a-z0-9])?\.)+[a-z][a-z0-9-]*[a-z0-9]$/.test(host)
    && !/\.(local|localhost|internal|intranet|lan|home|corp|arpa|test|invalid|onion)$/.test(host)
}

/** The relays from a link that are safe to call: public names that only lead to public addresses. */
export async function safeRelayHints(urls, max = 3, resolve = lookup) {
  const candidates = [...new Set(urls)].filter(isPublicRelayUrl).slice(0, max)
  const checked = await Promise.all(candidates.map(async (url) => {
    try {
      const found = await Promise.race([
        resolve(new URL(url).hostname, { all: true }),
        new Promise((_, reject) => setTimeout(() => reject(new Error('slow')), 1500).unref()),
      ])
      return found.length > 0 && found.every(({ address }) => isPublicAddress(address))
    } catch {
      return false
    }
  }))
  return candidates.filter((_, i) => checked[i])
}
