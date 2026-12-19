// Follows, saved clips, likes, reposts, deletions, reports and counts.
import { create } from 'zustand'
import { Kind, now, type Filter, type NostrEvent } from '../core/nostr'
import { clipFrom, type Clip } from '../core/posts'
import { RelayPool } from '../core/pool'
import { INDEX_RELAYS, pool } from '../core/relays'
import { load, save } from '../core/storage'
import { zapFrom } from '../core/zap'
import { decrypt44, encrypt44, me, publish, signedIn, useAuth } from './auth'
import { toast } from './app'
import { deleted } from './lists'

// MARK: Lists that are replaced whole (follows, saved). Each change starts from the newest list on the
// relays, so it can't wipe what another app added meanwhile, and a slow or failed load changes nothing.

interface Social {
  /** Public and private follows together: who the Following feed is made of. */
  following: Set<string>
  /** Only the private ones, kept in a list only this account can read. */
  privately: Set<string>
  saved: Set<string>
}
export const useSocial = create<Social>(() => ({ following: new Set(), privately: new Set(), saved: new Set() }))

// Private follows: a NIP-51 follow set (kind 30000) whose list is NIP-44 encrypted to yourself.
// Relays and other people only see an unreadable list; they're never on the public follow list.
const PRIVATE_ID = 'minipod-private-follows'
const COULD_NOT_LOAD = "Couldn't load your follow list, so nothing was changed. Try again"
const isKey = (p: unknown): p is string => typeof p === 'string' && /^[0-9a-f]{64}$/.test(p)

type ListName = 'contacts' | 'bookmarks' | 'hidden'
interface ListState {
  tags: string[][]
  content: string
  /** When the list was made, 0 for none. An older one from a relay never replaces it. */
  at: number
  /** It was once sure to be the real list, not only what this browser remembers. */
  loaded: boolean
}
const KINDS = { contacts: Kind.contacts, bookmarks: Kind.bookmarks, hidden: Kind.followSet }
const CACHE = { contacts: 'mp2.follows.', bookmarks: '', hidden: 'mp2.privateFollows.' }
const empty = (): ListState => ({ tags: [], content: '', loaded: false, at: 0 })

/** Everything of one account. Another account gets a new one, so a late answer can't land in its lists. */
interface Account {
  pubkey: string
  lists: Record<ListName, ListState>
  reading: Partial<Record<ListName, Promise<boolean>>>
  /** Changes run one after the other, each from the list the one before it made. */
  last: Promise<unknown>
  /** Changes shown at once, while the list is read and sent. */
  shown: Set<{ what: 'follow' | 'save'; ids: string[]; on: boolean }>
  /** The key was made in this tab, so no other app can have a list for it. */
  madeHere: boolean
}
const open = (pubkey: string): Account => ({
  pubkey, lists: { contacts: empty(), bookmarks: empty(), hidden: empty() }, reading: {}, last: Promise.resolve(), shown: new Set(), madeHere: false,
})
let account = open('')
const current = (a: Account) => a === account && a.pubkey === me()

const values = (list: ListState, name: string) => list.tags.filter(t => t[0] === name && t[1]).map(t => t[1])

function apply() {
  const { contacts, bookmarks, hidden } = account.lists
  const open = new Set(values(contacts, 'p'))
  // The lock shows only when the person really is off the public list: someone on both is followed
  // publicly, whatever the private list says.
  const privately = new Set(values(hidden, 'p').filter(p => !open.has(p)))
  const following = new Set([...open, ...privately]), saved = new Set(values(bookmarks, 'e'))
  for (const s of account.shown) {
    const set = s.what === 'follow' ? following : saved
    for (const id of s.ids) if (s.on) set.add(id); else set.delete(id)
  }
  useSocial.setState({ following, privately, saved })
}

/** Takes over a list read from relays or just sent, unless a newer one is known. */
function keep(a: Account, name: ListName, list: ListState) {
  if (list.at > a.lists[name].at) {
    a.lists[name] = { ...list, loaded: list.loaded || a.lists[name].loaded }
    if (CACHE[name]) save(CACHE[name] + a.pubkey, values(list, 'p'))
  } else if (list.loaded) a.lists[name].loaded = true
  if (a === account) apply()
}

/** Reads the newest list. True when it's sure to be the newest (or known not to exist): enough relays
 *  answered, or they still have the one this browser already knew. */
function read(a: Account, name: ListName): Promise<boolean> {
  return a.reading[name] ??= (async () => {
    try {
      const kind = KINDS[name]
      const filter: Filter = { authors: [a.pubkey], kinds: [kind], limit: 1, ...(name === 'hidden' ? { '#d': [PRIVATE_ID] } : {}) }
      const newest = (events: NostrEvent[]) => events.filter(e => e.pubkey === a.pubkey && e.kind === kind).sort((x, y) => y.created_at - x.created_at)[0]
      let { events, sure } = await pool.queryStatus([filter], { timeout: 6000, quorum: 0.8 })
      let latest = newest(events)
      // None on the relays in use. An account that started in another app may keep it elsewhere.
      if (!latest && sure && name === 'contacts' && !a.lists.contacts.at && !a.madeHere) {
        const index = new RelayPool(INDEX_RELAYS)
        try { ({ events, sure } = await index.queryStatus([filter], { timeout: 6000, quorum: 0.8 })) } finally { index.close() }
        latest = newest(events)
      }
      if (!current(a)) return false
      const known = a.lists[name]
      if (!latest) { if (sure || a.madeHere) keep(a, name, { ...empty(), loaded: true }); return sure || a.madeHere }
      const loaded = sure || a.madeHere || (known.loaded && latest.created_at >= known.at)
      if (latest.created_at <= known.at) { if (loaded) keep(a, name, { ...empty(), loaded: true }); return loaded }
      let tags = latest.tags
      if (name === 'hidden') {
        const plain = latest.content ? JSON.parse(await decrypt44(a.pubkey, latest.content)) as string[][] : []
        if (!current(a)) return false
        tags = plain.filter(t => t[0] === 'p' && isKey(t[1])).map(t => ['p', t[1]])
      }
      keep(a, name, { tags, content: name === 'hidden' ? '' : latest.content, at: latest.created_at, loaded })
      return loaded
    } catch { return false } finally { a.reading[name] = undefined }
  })()
}

/** Signs and sends the whole list, and only then counts it as the list. */
async function send(a: Account, name: ListName, tags: string[][]): Promise<boolean> {
  const list = a.lists[name]
  // Never older than the list it replaces, or relays would keep the old one.
  const at = Math.max(now(), list.at + 1)
  try {
    const content = name === 'hidden' ? await encrypt44(a.pubkey, JSON.stringify(tags), a.pubkey) : list.content
    if (!current(a)) return false // another account took over; it must not sign this list
    const event = await publish({ kind: KINDS[name], tags: name === 'hidden' ? [['d', PRIVATE_ID]] : tags, content, created_at: at, as: a.pubkey })
    if (event) keep(a, name, { tags, content: list.content, at, loaded: true })
    return !!event
  } catch { return false }
}

/** Shows the change at once, makes it after the ones before it, and takes it back if it failed. */
function change(what: 'follow' | 'save', ids: string[], on: boolean, work: (a: Account) => Promise<boolean>): Promise<boolean> {
  const a = account, shown = { what, ids, on }
  a.shown.add(shown)
  apply()
  const run = a.last.then(() => (current(a) ? work(a) : false)).catch(() => false)
  a.last = run
  return run.finally(() => { a.shown.delete(shown); if (a === account) apply() })
}

const without = (list: ListState, name: string, id: string) => list.tags.filter(t => !(t[0] === name && t[1] === id))
const has = (list: ListState, name: string, id: string) => list.tags.some(t => t[0] === name && t[1] === id)

function accountChanged(pubkey: string) {
  if (pubkey === account.pubkey) return
  account = open(pubkey)
  if (pubkey) {
    // The last known follows show at once; they're never published until the real list loads.
    for (const name of ['contacts', 'hidden'] as const) account.lists[name].tags = load<string[]>(CACHE[name] + pubkey, []).map(p => ['p', p])
    for (const name of ['contacts', 'bookmarks', 'hidden'] as const) void read(account, name)
  }
  apply()
}
useAuth.subscribe(s => accountChanged(s.pubkey))
accountChanged(useAuth.getState().pubkey)

/** Adds or removes someone on the private list. */
async function setHidden(a: Account, pubkey: string, on: boolean): Promise<boolean> {
  if (!(await read(a, 'hidden')) || !current(a)) return false
  if (has(a.lists.hidden, 'p', pubkey) === on) return true
  return send(a, 'hidden', on ? [...a.lists.hidden.tags, ['p', pubkey]] : without(a.lists.hidden, 'p', pubkey))
}

/** Follow someone without it showing on your public list. Moves them off it if they were there. */
export async function followPrivately(pubkey: string): Promise<boolean> {
  let stage: 'read' | 'private' | 'public' = 'read'
  const done = await change('follow', [pubkey], true, async a => {
    if (!(await read(a, 'contacts')) || !current(a)) return false
    stage = 'private'
    // On the private list first, so a failure in between never loses the person.
    if (!(await setHidden(a, pubkey, true))) return false
    stage = 'public'
    return has(a.lists.contacts, 'p', pubkey) ? send(a, 'contacts', without(a.lists.contacts, 'p', pubkey)) : true
  })
  if (!done) toast(stage === 'read' ? COULD_NOT_LOAD : stage === 'private' ? "Couldn't follow. Try again"
    : "They're still on your public follow list, so this isn't private yet. Try again", 'error')
  return done
}

/** A new account follows the people it chose at sign-up (MiniPicks, whoever's link brought them), in
 *  one list. With nobody chosen nothing is published: the account is only marked as new. */
export async function followOnJoin(pubkeys: string[]): Promise<boolean> {
  // The key was made just now: it has no list yet, so there's nothing to wait for.
  account.madeHere = true
  const people = [...new Set(pubkeys)].filter(p => isKey(p) && p !== account.pubkey)
  if (!people.length) return true
  return change('follow', people, true, async a => {
    const add = people.filter(p => !has(a.lists.contacts, 'p', p))
    // The relays may still be connecting.
    for (let i = 0; i < 4 && add.length; i++) {
      if (await send(a, 'contacts', [...a.lists.contacts.tags, ...add.map(p => ['p', p])])) return true
      if (!current(a)) return false
      await new Promise(r => setTimeout(r, 3000 * (i + 1)))
    }
    return !add.length
  })
}

/** Follows, from the device or the relays. */
export async function followedPubkeys(): Promise<string[]> {
  if (!signedIn()) return []
  const cached = [...useSocial.getState().following]
  if (cached.length) return cached
  if (!account.lists.contacts.loaded) await read(account, 'contacts')
  return [...useSocial.getState().following]
}

export async function toggleFollow(pubkey: string) {
  const on = !useSocial.getState().following.has(pubkey)
  let wasRead = false
  const done = await change('follow', [pubkey], on, async a => {
    if (!(await read(a, 'contacts')) || !current(a)) return false
    wasRead = true
    const { contacts, hidden } = a.lists
    if (on) return has(contacts, 'p', pubkey) || has(hidden, 'p', pubkey) || send(a, 'contacts', [...contacts.tags, ['p', pubkey]])
    // Someone can be on both lists, or on one this browser hadn't read yet.
    if (has(contacts, 'p', pubkey) && !(await send(a, 'contacts', without(contacts, 'p', pubkey)))) return false
    return has(a.lists.hidden, 'p', pubkey) ? setHidden(a, pubkey, false) : true
  })
  if (!done) toast(!wasRead ? COULD_NOT_LOAD : on ? "Couldn't follow. Try again" : "Couldn't unfollow. Try again", 'error')
}

/** Returns false when it couldn't be done (and nothing changed). */
export const setSaved = (id: string, on: boolean): Promise<boolean> => change('save', [id], on, async a => {
  if (!(await read(a, 'bookmarks')) || !current(a)) return false
  const list = a.lists.bookmarks
  return has(list, 'e', id) === on || send(a, 'bookmarks', on ? [...list.tags, ['e', id]] : without(list, 'e', id))
})

export async function savedClips(): Promise<Clip[]> {
  if (!account.lists.bookmarks.loaded) await read(account, 'bookmarks')
  return clipsById(values(account.lists.bookmarks, 'e').reverse())
}

export async function clipsById(ids: string[]): Promise<Clip[]> {
  const unique = [...new Set(ids)]
  const found = new Map<string, NostrEvent>()
  for (let i = 0; i < unique.length; i += 80) {
    const chunk = unique.slice(i, i + 80)
    for (const e of await pool.query([{ ids: chunk, kinds: [Kind.voice, Kind.text], limit: chunk.length }], { timeout: 5000 })) found.set(e.id, e)
  }
  return unique.map(id => found.get(id)).map(e => (e ? clipFrom(e) : null)).filter((c): c is Clip => !!c)
}

// MARK: Likes and reposts. Taking one back is a NIP-09 deletion of every one this account sent.

async function takeBack(kinds: number[], targetId: string): Promise<boolean> {
  // Bound to the account that asked: the search waits, and the deletion is only ever signed by
  // the author of what it deletes.
  const author = me()
  if (!author) return false
  const found = await pool.queryStatus([{ authors: [author], kinds, '#e': [targetId], limit: 20 }], { timeout: 5000, quorum: 0.6 })
  const events = found.events.filter(e => e.pubkey === author)
  if (!events.length) return found.complete
  return !!(await publish({
    as: author,
    kind: Kind.deletion, content: '',
    tags: [...events.map(e => ['e', e.id]), ...[...new Set(events.map(e => String(e.kind)))].map(k => ['k', k])],
  }))
}

export async function setLiked(id: string, author: string, on: boolean): Promise<boolean> {
  try {
    return on ? !!(await publish({ kind: Kind.reaction, content: '+', tags: [['e', id], ['p', author]] })) : await takeBack([Kind.reaction], id)
  } catch { return false }
}

export async function setReposted(clip: Clip, on: boolean): Promise<boolean> {
  try {
    if (!on) return await takeBack([Kind.repost, Kind.genericRepost], clip.id)
    const note = clip.event.kind === Kind.text
    return !!(await publish({
      kind: note ? Kind.repost : Kind.genericRepost, content: JSON.stringify(clip.event),
      tags: [['e', clip.id, 'wss://relay.primal.net'], ['p', clip.pubkey], ...(note ? [] : [['k', String(clip.event.kind)]])],
    }))
  } catch { return false }
}

/** Null when it couldn't be signed; otherwise whether a relay confirmed. Gone from this device either way. */
export async function deleteEvent(id: string, kind: number): Promise<boolean | null> {
  try {
    const event = await publish({ kind: Kind.deletion, content: '', tags: [['e', id], ['k', String(kind)]] })
    deleted.add(id)
    return !!event
  } catch { return null }
}

export const REASONS: { id: string; label: string }[] = [
  { id: 'spam', label: 'Spam' }, { id: 'profanity', label: 'Hate or harassment' }, { id: 'nudity', label: 'Sexual content' },
  { id: 'illegal', label: 'Illegal or dangerous' }, { id: 'impersonation', label: 'Pretending to be someone' }, { id: 'other', label: 'Something else' },
]
export async function sendReport(pubkey: string, eventId: string | undefined, reason: string): Promise<boolean> {
  const tags = eventId ? [['e', eventId, reason], ['p', pubkey]] : [['p', pubkey, reason]]
  return !!(await publish({ kind: Kind.report, tags, content: '' }).catch(() => null))
}

// MARK: Counts. One like, repost or save per person; dislikes and mismatched zaps aren't counted.

export interface Counts { likes: number; reposts: number; zaps: number; replies: number; saves: number; liked: boolean; reposted: boolean; zapped: boolean }
const zero = (): Counts => ({ likes: 0, reposts: 0, zaps: 0, replies: 0, saves: 0, liked: false, reposted: false, zapped: false })

export async function fetchCounts(ids: string[]): Promise<Map<string, Counts>> {
  const all = new Map<string, Counts>()
  const unique = [...new Set(ids)]
  const groups: string[][] = []
  // Small groups, so one popular clip can't use up the limit and leave its neighbours at zero.
  for (let i = 0; i < unique.length; i += 12) groups.push(unique.slice(i, i + 12))
  await Promise.all(groups.map(async group => {
    const wanted = new Set(group)
    const viewer = me()
    const q = (kinds: number[]) => ({ kinds, '#e': group, limit: 500 })
    const events = await pool.query([
      q([Kind.reaction]), q([Kind.repost, Kind.genericRepost]), q([Kind.zapReceipt]), q([Kind.voiceComment, Kind.voiceReply]), q([Kind.bookmarks, Kind.bookmarkSet]),
    ], { timeout: 6000, quorum: 0.8 })
    const stats = new Map(group.map(id => [id, zero()]))
    const counted = new Set<string>()
    const once = (what: string, pubkey: string, id: string) => { const k = what + pubkey + id; if (counted.has(k)) return false; counted.add(k); return true }
    for (const e of events) {
      if (deleted.has(e.id)) continue
      if (e.kind === Kind.reaction) {
        // The reacted-to event is the last e tag (NIP-25).
        const id = [...e.tags].reverse().find(t => t[0] === 'e')?.[1] ?? ''
        if (e.content.trim() === '-' || !wanted.has(id) || !once('like', e.pubkey, id)) continue
        const s = stats.get(id)!
        s.likes++
        if (e.pubkey === viewer) s.liked = true
      } else if (e.kind === Kind.zapReceipt) {
        const z = zapFrom(e)
        if (!z || !wanted.has(z.eventId)) continue
        const s = stats.get(z.eventId)!
        s.zaps += z.sats
        if (z.sender === viewer) s.zapped = true
      } else {
        for (const id of new Set(e.tags.filter(t => t[0] === 'e' && wanted.has(t[1])).map(t => t[1]))) {
          const s = stats.get(id)!
          if (e.kind === Kind.voiceComment || e.kind === Kind.voiceReply) s.replies++
          else if (e.kind === Kind.repost || e.kind === Kind.genericRepost) {
            if (!once('repost', e.pubkey, id)) continue
            s.reposts++
            if (e.pubkey === viewer) s.reposted = true
          } else if (once('save', e.pubkey, id)) s.saves++
        }
      }
    }
    for (const [id, s] of stats) all.set(id, s)
  }))
  return all
}

export const withCounts = (clip: Clip, c: Counts | undefined): Clip => c ? { ...clip, ...c } : clip
