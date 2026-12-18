// Nostr basics shared by the web app. Mirrors iOS Core/Nostr.
import { nip19 } from 'nostr-tools'

export interface NostrEvent {
  id: string
  pubkey: string
  created_at: number
  kind: number
  tags: string[][]
  content: string
  sig: string
}

export interface Filter {
  ids?: string[]
  authors?: string[]
  kinds?: number[]
  since?: number
  until?: number
  limit?: number
  search?: string
  [tag: `#${string}`]: string[] | undefined
}

/** Whether `event` is what this filter asked for. Relays are untrusted: one can answer with someone
 *  else's event or another kind, whose signature is just as valid. */
export function matches(f: Filter, event: NostrEvent): boolean {
  if (f.ids && !f.ids.includes(event.id)) return false
  if (f.authors && !f.authors.includes(event.pubkey)) return false
  if (f.kinds && !f.kinds.includes(event.kind)) return false
  if (f.since !== undefined && !(event.created_at >= f.since)) return false
  if (f.until !== undefined && !(event.created_at <= f.until)) return false
  for (const [key, wanted] of Object.entries(f)) {
    if (key[0] !== '#' || !Array.isArray(wanted)) continue
    const name = key.slice(1)
    const want = new Set(wanted.map(v => name === 't' ? String(v).toLowerCase() : v))
    if (!event.tags.some(t => Array.isArray(t) && t[0] === name && want.has(name === 't' ? String(t[1]).toLowerCase() : t[1]))) return false
  }
  return true
}

export const Kind = {
  metadata: 0,
  text: 1,
  contacts: 3,
  deletion: 5,
  repost: 6,
  reaction: 7,
  genericRepost: 16,
  voice: 1222,
  voiceReply: 1244,
  report: 1984,
  zapRequest: 9734,
  zapReceipt: 9735,
  bookmarks: 10003,
  blossomServers: 10063,
  blossomAuth: 24242,
  followSet: 30000,
  bookmarkSet: 30003,
  primalStats: 30382,
  voiceComment: 31338,
} as const

/** The MiniPicks curator: the feed is simply this account's own clips. */
export const MINIPICKS_OWNER = 'da6375bd0713f8b6f1eeb5a8ed9706e9f727df1d53d6c8412c85210ce82cc603'

/** Publishes follower counts (NIP-85, kind 30382) on Primal's relay. */
export const PRIMAL_STATS_PUBKEY = '532d830dffe09c13e75e8b145c825718fc678a4f2a38eed97e1a07869de8e20f'

export const now = () => Math.floor(Date.now() / 1000)

export const isHex64 = (v: string) => /^[0-9a-f]{64}$/.test(v)

export function npubOf(pubkey: string): string {
  try { return nip19.npubEncode(pubkey) } catch { return pubkey }
}

/** People without a name show as a short npub, never as a string of numbers. */
export function shortNpub(pubkey: string): string {
  const npub = npubOf(pubkey)
  return npub.length > 16 ? `${npub.slice(0, 10)}…${npub.slice(-4)}` : npub
}

/** Addresses in posts must be public HTTPS ones: never the listener's own network. */
export function publicHttps(raw: string | undefined | null): string | null {
  if (!raw) return null
  try {
    const url = new URL(raw.trim())
    if (url.protocol !== 'https:' || url.username || url.password) return null
    const host = url.hostname.toLowerCase()
    if (!host.includes('.') || host.startsWith('[')) return null
    if (host.endsWith('.local') || host.endsWith('.localhost') || host.endsWith('.internal')) return null
    if (/^\d+\.\d+\.\d+\.\d+$/.test(host)) return null
    return url.href
  } catch { return null }
}

export function isAllowedRelay(raw: string): boolean {
  try {
    const url = new URL(raw.trim())
    if (url.protocol === 'wss:') return url.hostname.includes('.')
    return url.protocol === 'ws:' && ['localhost', '127.0.0.1'].includes(url.hostname)
  } catch { return false }
}

export const normalizeRelay = (raw: string) => raw.trim().replace(/\/+$/, '').toLowerCase()

export const hostOf = (url: string) => { try { return new URL(url).hostname } catch { return url } }

/** A person's key from an npub, nprofile, nostr: link or hex. */
export function pubkeyFrom(text: string): string | null {
  const q = text.trim().replace(/^nostr:/i, '')
  if (/^[0-9a-f]{64}$/i.test(q)) return q.toLowerCase()
  try {
    const d = nip19.decode(q.toLowerCase())
    if (d.type === 'npub') return d.data
    if (d.type === 'nprofile') return d.data.pubkey
  } catch { /* not a key */ }
  return null
}

/** "2m", "3h", "66d". */
export function age(timestamp: number): string {
  const diff = Date.now() / 1000 - timestamp
  if (diff < 60) return 'now'
  if (diff < 3600) return `${Math.floor(diff / 60)}m`
  if (diff < 86400) return `${Math.floor(diff / 3600)}h`
  return `${Math.floor(diff / 86400)}d`
}

export const clock = (seconds: number) => {
  const s = Math.max(0, Math.floor(seconds || 0))
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
}

export function shortCount(n: number): string {
  const one = (v: number, unit: string) => v.toFixed(1).replace('.0', '') + unit
  if (n >= 1_000_000) return one(n / 1_000_000, 'M')
  if (n >= 10_000) return `${Math.floor(n / 1000)}k`
  if (n >= 1_000) return one(n / 1000, 'k')
  return String(n)
}
