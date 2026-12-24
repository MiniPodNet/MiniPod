// Profiles (kind 0), loaded in batches and kept on the device so names show at once.
import { useEffect, useState, useSyncExternalStore } from 'react'
import { Kind, MINIPICKS_OWNER, npubOf, PRIMAL_STATS_PUBKEY, publicHttps, shortNpub, type NostrEvent } from '../core/nostr'
import { pool, searchPool } from '../core/relays'
import { load, save } from '../core/storage'
import { publish } from './auth'
import { me } from './auth'

export interface Profile {
  pubkey: string
  name: string
  avatar?: string
  banner?: string
  bio?: string
  nip05?: string
  lightning?: string
  at: number
}

const KEY = 'mp2.people'
const people = new Map<string, Profile>(load<[string, Profile][]>(KEY, []))
const listeners = new Map<string, Set<() => void>>()
const asked = new Map<string, number>()
let queue = new Set<string>()
let timer: ReturnType<typeof setTimeout> | undefined
let saveTimer: ReturnType<typeof setTimeout> | undefined

export function parseProfile(event: NostrEvent): Profile | null {
  try {
    const j = JSON.parse(event.content) as Record<string, unknown>
    const text = (k: string) => { const v = j[k]; return typeof v === 'string' && v.trim() ? v.trim() : undefined }
    return {
      pubkey: event.pubkey,
      name: (text('display_name') ?? text('displayName') ?? text('name') ?? '').slice(0, 80),
      avatar: publicHttps(text('picture')) ?? undefined,
      banner: publicHttps(text('banner')) ?? undefined,
      bio: text('about'), nip05: text('nip05'), lightning: text('lud16'),
      at: event.created_at,
    }
  } catch { return null }
}

function put(p: Profile) {
  const known = people.get(p.pubkey)
  if (known && known.at > p.at) return
  people.delete(p.pubkey)
  people.set(p.pubkey, p)
  for (const l of listeners.get(p.pubkey) ?? []) l()
  clearTimeout(saveTimer)
  saveTimer = setTimeout(() => save(KEY, [...people].slice(-400)), 1500)
}

export const profileOf = (pubkey: string) => people.get(pubkey)
export const nameOf = (pubkey: string, fallback?: string) => people.get(pubkey)?.name || fallback || shortNpub(pubkey)

async function flush() {
  const wanted = [...queue]
  queue = new Set()
  for (let i = 0; i < wanted.length; i += 80) {
    const chunk = wanted.slice(i, i + 80)
    void pool.query([{ kinds: [Kind.metadata], authors: chunk, limit: chunk.length * 2 }], { timeout: 6000 })
      .then(events => events.forEach(e => { const p = parseProfile(e); if (p) put(p) }))
  }
}

/** Asks for profiles not asked for in the last few minutes. */
export function want(pubkeys: string[], force = false) {
  const cutoff = Date.now() - 10 * 60_000
  for (const pk of pubkeys) if (pk && (force || (asked.get(pk) ?? 0) < cutoff)) { asked.set(pk, Date.now()); queue.add(pk) }
  if (queue.size) { clearTimeout(timer); timer = setTimeout(flush, 60) }
}

export async function fetchProfile(pubkey: string): Promise<Profile | undefined> {
  const events = await pool.query([{ kinds: [Kind.metadata], authors: [pubkey], limit: 1 }], { timeout: 5000 })
  events.forEach(e => { const p = parseProfile(e); if (p) put(p) })
  return people.get(pubkey)
}

export function useProfile(pubkey: string): Profile | undefined {
  return useSyncExternalStore(
    l => {
      let set = listeners.get(pubkey)
      if (!set) listeners.set(pubkey, set = new Set())
      set.add(l)
      want([pubkey])
      return () => { set!.delete(l) }
    },
    () => people.get(pubkey),
  )
}

/** Draws again when any of these people's names or pictures arrive. */
export function usePeople(pubkeys: string[]) {
  const [, redraw] = useState(0)
  const key = pubkeys.join()
  useEffect(() => {
    const l = () => redraw(n => n + 1)
    const ids = key ? key.split(',') : []
    for (const pk of ids) { if (!listeners.has(pk)) listeners.set(pk, new Set()); listeners.get(pk)!.add(l) }
    return () => { for (const pk of ids) listeners.get(pk)?.delete(l) }
  }, [key])
}

export function usePerson(pubkey: string, fallback?: { name?: string; avatar?: string }) {
  const p = useProfile(pubkey)
  return { name: p?.name || fallback?.name || shortNpub(pubkey), avatar: p?.avatar ?? fallback?.avatar, profile: p }
}

export const isCurator = (pubkey: string) => pubkey === MINIPICKS_OWNER
export const handleOf = (p: Profile | undefined, pubkey: string) => p?.nip05 ? '@' + p.nip05.replace('_@', '') : shortNpub(pubkey)
export { npubOf }

/** Follower and following counts, as published by Primal (NIP-85). */
export async function fetchStats(pubkey: string): Promise<{ followers: number; following: number } | null> {
  const events = await pool.query([{ authors: [PRIMAL_STATS_PUBKEY], kinds: [Kind.primalStats], '#d': [pubkey], limit: 1 }],
    { timeout: 4000, quorum: 0.8 })
  const e = events.sort((a, b) => b.created_at - a.created_at)[0]
  if (!e) return null
  const n = (k: string) => Number(e.tags.find(t => t[0] === k)?.[1] ?? 0) || 0
  return { followers: n('followers_count'), following: n('following_count') }
}

/** How many people someone follows, from their own list. Undefined when no relay has it. */
export async function followCount(pubkey: string): Promise<number | undefined> {
  const events = await pool.query([{ authors: [pubkey], kinds: [3], limit: 1 }], { timeout: 5000, quorum: 0.8 })
  const e = events.sort((a, b) => b.created_at - a.created_at)[0]
  return e && new Set(e.tags.filter(t => t[0] === 'p' && t[1]).map(t => t[1])).size
}

export async function searchPeople(query: string): Promise<Profile[]> {
  const events = await searchPool().query([{ kinds: [Kind.metadata], search: query, limit: 60 }], { timeout: 4000, quorum: 0.34 })
  const found = new Map<string, Profile>()
  for (const e of events) {
    const p = parseProfile(e)
    if (p && (found.get(p.pubkey)?.at ?? 0) <= p.at) found.set(p.pubkey, p)
  }
  for (const p of found.values()) put(p)
  return [...found.values()].slice(0, 20)
}

/** name@domain, looked up at the domain itself. */
export async function resolveNip05(text: string): Promise<string | null> {
  const [name, domain] = text.trim().toLowerCase().split('@')
  if (!name || !domain || /\s/.test(domain)) return null
  for (const d of domain.includes('.') ? [domain] : [`${domain}.net`, `${domain}.com`, `${domain}.org`]) {
    const url = publicHttps(`https://${d}/.well-known/nostr.json?name=${encodeURIComponent(name)}`)
    if (!url) continue
    try {
      const j = await fetch(url, { signal: AbortSignal.timeout(5000), credentials: 'omit' }).then(r => r.json()) as { names?: Record<string, string> }
      const hex = j.names?.[name]?.toLowerCase()
      if (hex && /^[0-9a-f]{64}$/.test(hex)) return hex
    } catch { /* try the next one */ }
  }
  return null
}

/** Changes fields on the profile, starting from the latest one and keeping everything else in it.
 *  Null when the profile couldn't be confirmed, so nothing was changed. */
export async function updateProfile(changes: Record<string, string | undefined>): Promise<boolean> {
  const pubkey = me()
  if (!pubkey) return false
  const { events, complete } = await pool.queryStatus([{ kinds: [Kind.metadata], authors: [pubkey], limit: 1 }], { timeout: 6000, quorum: 0.6 })
  const latest = events.sort((a, b) => b.created_at - a.created_at)[0]
  if (!latest && !complete) return false
  let data: Record<string, unknown> = {}
  if (latest) {
    // An unreadable profile must not be replaced by an almost empty one.
    try { data = JSON.parse(latest.content) } catch { return false }
  }
  for (const [k, v] of Object.entries(changes)) if (v) data[k] = v; else delete data[k]
  // Older apps only read `name`, so an account without one gets it too.
  if (changes.display_name && !data.name) data.name = changes.display_name
  // Signed only by the account whose profile this is, even if another one is in use by now.
  const event = await publish({ kind: Kind.metadata, tags: latest?.tags ?? [], content: JSON.stringify(data), as: pubkey }).catch(() => null)
  if (event) { const p = parseProfile(event); if (p) put(p) }
  return !!event
}

/** The first profile of an account just made here. Relays may still be connecting, so it retries. */
export async function publishNewProfile(name: string, author = me()) {
  if (!author || me() !== author) return
  const content = JSON.stringify({ name, display_name: name })
  put({ pubkey: author, name, at: Math.floor(Date.now() / 1000) })
  // A switch to another account stops the retries: this name is only ever signed by its own account.
  for (let i = 0; i < 4; i++) {
    if (me() !== author) return
    if (await publish({ kind: Kind.metadata, tags: [], content, as: author }).catch(() => null)) return
    await new Promise(r => setTimeout(r, (i + 1) * 3000))
  }
}
