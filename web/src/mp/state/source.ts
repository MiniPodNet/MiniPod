// Where each feed's clips come from. Mirrors iOS FeedService and NostrFeedSource.
import { Kind, MINIPICKS_OWNER, now, type Filter, type NostrEvent } from '../core/nostr'
import { audioUrlOf, clipFrom, clipsFrom, type Clip } from '../core/posts'
import { pool, searchPool } from '../core/relays'
import { load, save } from '../core/storage'
import { followedPubkeys } from './social'

export type Feed = 'miniPicks' | 'following' | 'global'
export const FEEDS: { id: Feed; title: string }[] = [
  { id: 'miniPicks', title: 'MiniPicks' }, { id: 'following', title: 'Follow' }, { id: 'global', title: 'Global' },
]

// MARK: Global archive. Most audio on Nostr is shared as ordinary notes, which a scan only reaches
// for a short while, so every clip found once is kept (14 days, up to 300).

const ARCHIVE_KEY = 'mp2.global'
const archive = new Map<string, NostrEvent>(load<NostrEvent[]>(ARCHIVE_KEY, []).map(e => [e.id, e]))
let writeTimer: ReturnType<typeof setTimeout> | undefined

function keep(events: NostrEvent[]) {
  if (!events.length) return
  for (const e of events) archive.set(e.id, e)
  const cutoff = now() - 14 * 86400
  const list = [...archive.values()].filter(e => e.created_at > cutoff && JSON.stringify(e).length < 6000)
    .sort((a, b) => b.created_at - a.created_at).slice(0, 300)
  archive.clear()
  for (const e of list) archive.set(e.id, e)
  clearTimeout(writeTimer)
  writeTimer = setTimeout(() => save(ARCHIVE_KEY, [...archive.values()]), 2000)
}
export function archivedGlobal(until: number | undefined, limit: number): Clip[] {
  return clipsFrom([...archive.values()].filter(e => !until || e.created_at <= until)).slice(0, limit)
}
export function clearArchive() { archive.clear(); for (const k of Object.keys(localStorage)) if (k.startsWith('mp2.audioScan.')) localStorage.removeItem(k); localStorage.removeItem(ARCHIVE_KEY) }

const isAudio = (e: NostrEvent) => audioUrlOf(e) !== null
const notReply = (e: NostrEvent) => e.kind !== Kind.text || !e.tags.some(t => t[0] === 'e' && (t[3] === 'reply' || t[3] === 'root'))

// MARK: Feeds by author

export async function clipsBy(authors: string[], limit: number, until?: number): Promise<Clip[]> {
  if (!authors.length) return []
  const filters: Filter[][] = []
  for (let i = 0; i < authors.length; i += 250) {
    const chunk = authors.slice(i, i + 250)
    filters.push([
      { authors: chunk, kinds: [Kind.voice], limit: Math.max(limit * 3, 60), ...(until ? { until } : {}) },
      { authors: chunk, kinds: [Kind.text], limit: Math.max(limit * 8, 120), ...(until ? { until } : {}) },
    ])
  }
  const events = (await Promise.all(filters.map(f => pool.query(f, { timeout: 4500, quorum: 0.8, keep: isAudio })))).flat()
  return clipsFrom(events).slice(0, limit)
}

// MARK: Global

/** The quieter relays, where a scan of ordinary notes reaches back far enough to find audio. */
const NOTE_HOSTS = ['nos.lol', 'nostr.mom']
const noteHosts = () => { const have = pool.hosts; return NOTE_HOSTS.filter(h => have.has(h)) }
const AUDIO_TAGS = ['podcast', 'podcasting', 'audio', 'audiobook', 'radio', 'music', 'voice', 'voicenote', 'interview', 'minipod', 'minipicks']

async function global(limit: number, until?: number, onLate?: (clips: Clip[]) => void): Promise<Clip[]> {
  const u = until ? { until } : {}
  const since = (until ?? now()) - 3 * 86400
  const known = [...new Set([...archive.values()].filter(e => e.kind === Kind.text).map(e => e.pubkey))].slice(0, 150)
  const searchHost = ['relay.ditto.pub'].filter(h => pool.hosts.has(h))
  const jobs: Promise<NostrEvent[]>[] = [
    pool.query([{ kinds: [Kind.voice], limit: 300, ...u }], { timeout: 3500, quorum: 0.6, keep: isAudio }),
    known.length ? pool.query([{ authors: known, kinds: [Kind.text], limit: 300, since, ...u }], { timeout: 3000, quorum: 0.6, keep: isAudio }) : Promise.resolve([]),
  ]
  if (searchHost.length) {
    // Separate queries: not every relay accepts a text search next to another filter.
    jobs.push(pool.query([{ kinds: [Kind.text], search: 'mp3', limit: 100, since, ...u }], { timeout: 3000, quorum: 1, hosts: searchHost, keep: isAudio }))
    jobs.push(pool.query([{ kinds: [Kind.text], '#t': AUDIO_TAGS, limit: 300, since, ...u }], { timeout: 3000, quorum: 1, hosts: searchHost, keep: isAudio }))
  }
  if (until) jobs.push(pool.query([{ kinds: [Kind.text], limit: 500, until }], { timeout: 4000, quorum: 0.8, hosts: noteHosts(), keep: isAudio }))
  else {
    // The slow scan runs behind the feed; what it finds arrives as new clips.
    const scanning = scan()
    // Waited for a moment when little is saved, or what's saved is hours old: otherwise the feed
    // starts on an old clip with the new ones behind "N new".
    const enough = archive.size >= 10 && Math.max(...[...archive.values()].map(e => e.created_at)) > now() - 6 * 3600
    void scanning.then(events => { if (events.length) { keep(events); onLate?.(clipsFrom(events)) } })
    if (!enough) jobs.push(Promise.race([scanning, new Promise<NostrEvent[]>(r => setTimeout(() => r([]), 2500))]))
  }
  const fresh = (await Promise.all(jobs)).flat().filter(notReply)
  keep(fresh)
  const seen = new Set<string>()
  return [...clipsFrom(fresh), ...archivedGlobal(until, limit * 3)]
    .sort((a, b) => b.timestamp - a.timestamp)
    .filter(c => !seen.has(c.id) && seen.add(c.id)).slice(0, limit)
}

let scanRunning: Promise<NostrEvent[]> | null = null
/** Reads the stretch of each quiet relay not read yet, remembering how far it got. */
function scan(): Promise<NostrEvent[]> {
  return scanRunning ??= (async () => {
    const start = now()
    const found = await Promise.all(noteHosts().map(async host => {
      const key = 'mp2.audioScan.' + host
      const floor = Math.max(load<number>(key, 0) - 600, start - 86400)
      let until = start
      const audio: NostrEvent[] = []
      for (let page = 0; page < 8; page++) {
        let oldest = Infinity
        const part = await pool.query([{ kinds: [Kind.text], limit: 500, since: floor, until }], {
          timeout: 5000, quorum: 1, hosts: [host],
          keep: e => { oldest = Math.min(oldest, e.created_at); return isAudio(e) && notReply(e) },
        })
        audio.push(...part)
        if (oldest === Infinity) {
          // Nothing back for a long stretch is a timeout or a rate limit, so the next scan retries.
          if (until - floor < 900) save(key, start)
          return audio
        }
        if (oldest <= floor || oldest >= until) break
        until = oldest - 1
      }
      save(key, start)
      return audio
    }))
    return found.flat()
  })().finally(() => { scanRunning = null })
}

// MARK: Replies

export async function repliesTo(ids: string[], limit: number): Promise<Clip[]> {
  const events: NostrEvent[] = []
  for (let i = 0; i < ids.length; i += 80) {
    events.push(...await pool.query([{ kinds: [Kind.voiceComment, Kind.voiceReply], '#e': ids.slice(i, i + 80), limit }], { timeout: 4500, quorum: 0.8 }))
  }
  return clipsFrom(events).map(c => ({ ...c, replyTo: c.event.tags.find(t => t[0] === 'e')?.[1] })).slice(0, limit)
}

// MARK: One page

async function page(feed: Feed, limit: number, until?: number, onLate?: (c: Clip[]) => void): Promise<Clip[]> {
  if (feed === 'global') return global(limit, until, onLate)
  if (feed === 'miniPicks') return clipsBy([MINIPICKS_OWNER], limit, until)
  return clipsBy(await followedPubkeys(), limit, until)
}

const newestFirst = (clips: Clip[]) => {
  const seen = new Set<string>()
  return clips.sort((a, b) => b.timestamp - a.timestamp).filter(c => !seen.has(c.id) && seen.add(c.id))
}

async function withReplies(clips: Clip[], on: boolean): Promise<Clip[]> {
  if (!on || !clips.length) return clips
  return newestFirst([...clips, ...await repliesTo(clips.map(c => c.id), clips.length * 2)])
}

export async function fetchPage(feeds: Feed[], replies: boolean, limit: number, until?: number, onLate?: (c: Clip[]) => void): Promise<Clip[]> {
  if (feeds.length === 1) return withReplies(await page(feeds[0], limit, until, onLate), replies)
  // Each feed's page reaches back a different distance. A mix only goes as far as the shallowest,
  // or the other feeds' clips in between would be skipped.
  const collected: Clip[] = []
  let cursor = until
  for (let round = 0; round < 3; round++) {
    const buckets = await Promise.all(feeds.map(async f => withReplies(await page(f, limit, cursor, onLate), replies)))
    const depths = buckets.filter(b => b.length).map(b => Math.min(...b.map(c => c.timestamp)))
    if (!depths.length) break
    const cutoff = Math.max(...depths)
    collected.push(...buckets.flatMap(b => b.filter(c => c.timestamp >= cutoff)))
    if (collected.length >= limit / 2) break
    cursor = cutoff - 1
  }
  return newestFirst(collected)
}

// MARK: Live

export async function live(feeds: Feed[], since: number, onClip: (c: Clip) => void): Promise<() => void> {
  const stops: (() => void)[] = []
  const receive = (inGlobal: boolean) => (e: NostrEvent) => {
    const clip = clipFrom(e)
    if (!clip) return
    if (inGlobal) keep([e])
    if (clip.timestamp > since) onClip(clip)
  }
  const byAuthors = (authors: string[]) => stops.push(pool.subscribe(
    [{ authors, kinds: [Kind.voice, Kind.text], since, limit: 100 }], receive(false), { keep: isAudio }))
  if (feeds.includes('miniPicks')) byAuthors([MINIPICKS_OWNER])
  if (feeds.includes('following')) { const f = await followedPubkeys(); if (f.length) byAuthors(f.slice(0, 500)) }
  if (feeds.includes('global')) {
    stops.push(pool.subscribe([{ kinds: [Kind.voice], since, limit: 100 }], receive(true), { keep: isAudio }))
    const hosts = noteHosts()
    if (hosts.length) {
      stops.push(pool.subscribe([{ kinds: [Kind.text], since: Math.max(since, now() - 6 * 3600), limit: 500 }], receive(true),
        { hosts, keep: e => isAudio(e) && notReply(e) }))
    }
  }
  return () => stops.forEach(s => s())
}

// MARK: Search

export async function searchClips(query: string): Promise<Clip[]> {
  const q = query.trim().toLowerCase()
  const isTag = q.startsWith('#')
  const word = q.replace(/^#+/, '')
  if (!word) return []
  const oneWord = !/\s/.test(word)
  const [found, recent, tagged] = await Promise.all([
    isTag ? [] : searchPool().query([{ kinds: [Kind.voice, Kind.text], search: q, limit: 300 }], { timeout: 6000, quorum: 0.6, keep: isAudio }),
    // Search relays don't reliably hold voice clips, so recent ones are also matched here.
    pool.query([{ kinds: [Kind.voice], limit: 200 }], { timeout: 5000, keep: isAudio }),
    oneWord ? pool.query([{ kinds: [Kind.voice, Kind.text], '#t': [word], limit: 300 }], { timeout: 5000, keep: isAudio }) : [],
  ])
  const matchesText = (c: Clip) => `${c.title} ${c.description} ${c.tags.join(' ')}`.toLowerCase().includes(word)
  return newestFirst([...clipsFrom(found), ...clipsFrom(tagged), ...clipsFrom(recent).filter(matchesText)]).slice(0, 40)
}
