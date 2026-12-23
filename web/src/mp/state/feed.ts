// The Listen feed: what's loaded, what's playing, and what plays next. Mirrors iOS FeedViewModel.
import { create } from 'zustand'
import { MINIPICKS_OWNER, now, shortNpub } from '../core/nostr'
import { isDefault, matches, NO_FILTERS, RANGES, type Filters, type Sort } from '../core/filters'
import { feedPlayer, preload, setMediaSession } from '../core/player'
import { clipFrom, ONLY_ME, titleOf, type Clip } from '../core/posts'
import { FILE_KIND, type Message } from '../core/private'
import { pool } from '../core/relays'
import { load, save } from '../core/storage'
import type { NostrEvent } from '../core/nostr'
import { haptic, openSheet, toast, useApp } from './app'
import { me, signedIn, useAuth } from './auth'
import { friendsClips, isOnlyMe, markHeard, noteAudio, useChats } from './chats'
import { useFriends } from './friends'
import { blocked, deleted, heard, hidden, isGone, reported } from './lists'
import { nameOf, profileOf, want } from './people'
import { fetchCounts, setLiked, setReposted, setSaved, useSocial, withCounts } from './social'
import { archivedGlobal, fetchPage, live, type Feed } from './source'

export type Status = 'loading' | 'loaded' | 'more' | 'empty' | 'failed'

interface FeedState {
  feeds: Feed[]
  replies: boolean
  clips: Clip[]
  currentId: string
  status: Status
  hasMore: boolean
  caughtUp: boolean
  newCount: number
  filters: Filters
  /** Looking further back for clips that match the filters. */
  looking: boolean
  sort: Sort
  /** The card whose reply thread is open. */
  thread: string
  set: (patch: Partial<Pick<FeedState, 'thread'>>) => void
}

const FEEDS_KEY = 'mp2.feeds'
const CACHE_KEY = 'mp2.feedCache'
const PAGE = 20

const savedFeeds = load<Feed[]>(FEEDS_KEY, []).filter(f => ['miniPicks', 'following', 'global'].includes(f) && (f !== 'following' || signedIn()))

export const useFeed = create<FeedState>(set => ({
  feeds: savedFeeds.length ? savedFeeds : ['miniPicks'],
  replies: false,
  clips: [],
  currentId: '',
  status: 'loading',
  hasMore: true,
  caughtUp: false,
  newCount: 0,
  filters: NO_FILTERS,
  looking: false,
  sort: 'newest',
  thread: '',
  set: patch => set(patch),
}))

const get = useFeed.getState
const set = useFeed.setState

let generation = 0
let oldest = 0
let emptyPages = 0
let continuation = 0
let continueAfterPage = false
let loadingMore = false
/** Opened without starting: nothing starts by itself until the listener plays a clip or picks a feed. */
let waitsForTap = false
let launch = true
let started = false
/** A reply is being recorded over the feed. */
let hold = false
const failed = new Set<string>()
let pending = new Map<string, Clip>()
let stopLive: (() => void) | null = null
const touched = new Map<string, number>()

export const setHold = (on: boolean) => { hold = on }
/** Opened for something else, like an invite: the feed loads but doesn't start by itself. */
export const startQuiet = () => { waitsForTap = true }

// MARK: What's visible

const isPublic = (c: Clip) => c.friends === undefined
const publicOnly = (clips: Clip[]) => clips.filter(isPublic)
/** Topics and languages are for public clips; a friend's clip always shows. */
export const isVisible = (c: Clip) => isPublic(c) ? !isGone(c) && matches(c, get().filters) : !blocked.has(c.pubkey)
const startsByItself = (c: Clip) => !(c.friends !== undefined && c.pubkey === me()) && isVisible(c) && !heard.has(c) && !failed.has(c.id)
export const currentClip = () => get().clips.find(c => c.id === get().currentId)
const miniPicksOnly = () => get().feeds.length === 1 && get().feeds[0] === 'miniPicks'

/** Where a clip stands in the newest-first list when that isn't its own time (see `fromTheTop`). */
const placed = new Map<string, number>()
/** Clips put on top from search, a link or Ask. They can be old, so paging ignores them. */
const onTop = new Set<string>()
const placeOf = (c: Clip) => placed.get(c.id) ?? c.timestamp

/** The feed starts on the newest clip not heard yet. Clips above it that won't play (heard, or no
 *  longer working) move below this page, so what plays is always the first card. */
function fromTheTop(clips: Clip[]): { clips: Clip[]; currentId: string } {
  const at = clips.findIndex(startsByItself)
  if (at < 0) return { clips, currentId: (clips.find(isVisible) ?? clips[0])?.id ?? '' }
  const currentId = clips[at].id
  if (get().sort !== 'newest' || !at) return { clips, currentId }
  const below = Math.min(...clips.filter(c => !onTop.has(c.id)).map(placeOf)) - 0.5
  for (const c of clips.slice(0, at)) { onTop.delete(c.id); placed.set(c.id, below) }
  return { clips: sorted(clips), currentId }
}

/** A clip opened from elsewhere goes on top and stays there when more clips load. */
function putOnTop(clip: Clip) {
  const others = get().clips.filter(c => c.id !== clip.id)
  onTop.add(clip.id)
  placed.set(clip.id, Math.max(now(), ...others.map(placeOf)) + 1)
  set({ clips: [clip, ...others], currentId: clip.id })
}

function sorted(clips: Clip[]): Clip[] {
  const list = [...clips]
  switch (get().sort) {
    case 'newest': return list.sort((a, b) => placeOf(b) - placeOf(a) || b.timestamp - a.timestamp)
    case 'oldest': return list.sort((a, b) => a.timestamp - b.timestamp)
    case 'liked': return list.sort((a, b) => b.likes - a.likes || b.timestamp - a.timestamp)
  }
}

// MARK: Loading

function readCache(feeds: Feed[]): Clip[] {
  const clips: Clip[] = []
  for (const f of feeds) {
    // MiniPicks is always fetched fresh from its curator.
    if (f === 'miniPicks') continue
    const c = load<{ at: number; events: NostrEvent[] } | null>(`${CACHE_KEY}.${f}`, null)
    if (c && c.at > now() - 2 * 3600) clips.push(...c.events.map(clipFrom).filter((x): x is Clip => !!x))
    if (f === 'global') clips.push(...archivedGlobal(undefined, 40))
  }
  const seen = new Set<string>()
  return clips.filter(c => !seen.has(c.id) && seen.add(c.id)).sort((a, b) => b.timestamp - a.timestamp)
}

function writeCache() {
  const { feeds, clips } = get()
  // A mix belongs to none of its feeds.
  if (feeds.length !== 1 || feeds[0] === 'miniPicks') return
  save(`${CACHE_KEY}.${feeds[0]}`, { at: now(), events: clips.filter(c => isPublic(c) && !c.replyTo).slice(0, 40).map(c => c.event) })
}

/** The oldest public clip on screen: where the next page starts. Friends' clips come from elsewhere. */
const oldestOf = (clips: Clip[]) => { const list = publicOnly(clips).filter(c => !onTop.has(c.id) && !dug.has(c.id)); return list.length ? Math.min(...list.map(c => c.timestamp)) : 0 }

const unblocked = (clips: Clip[]) => clips.filter(c => !blocked.has(c.pubkey))

/** One page. MiniPicks skips heard clips, keeping a short tape of them; when everything has been
 *  heard it shows the heard clips rather than an empty feed. */
async function fetchSelection(until?: number): Promise<Clip[]> {
  const { feeds, replies } = get()
  if (!miniPicksOnly()) return unblocked(await fetchPage(feeds, replies, PAGE, until, late))
  const unheard: Clip[] = [], tape: Clip[] = [], all: Clip[] = []
  const seen = new Set<string>()
  const firstPage = until === undefined
  const before = !firstPage && get().caughtUp
  let cursor = until
  for (let i = 0; i < 5; i++) {
    const got = unblocked(await fetchPage(feeds, replies, PAGE, cursor))
    if (!got.length) break
    for (const c of got) {
      if (seen.has(c.id)) continue
      seen.add(c.id)
      if (!heard.has(c)) unheard.push(c)
      else {
        if (firstPage && tape.length < 10) tape.push(c)
        if (all.length < PAGE) all.push(c)
      }
    }
    if (unheard.length >= PAGE || (before && !unheard.length && all.length >= PAGE)) break
    cursor = Math.min(...got.map(c => c.timestamp)) - 1
  }
  if (!unheard.length && (firstPage || before)) { set({ caughtUp: all.length > 0 }); return all }
  if (firstPage) set({ caughtUp: false })
  return [...unheard.slice(0, PAGE), ...tape].sort((a, b) => b.timestamp - a.timestamp)
}

export async function loadFeed() {
  const mine = ++generation
  stopLive?.()
  stopLive = null
  pending = new Map()
  oldest = 0
  placed.clear()
  onTop.clear()
  emptyPages = 0
  continueAfterPage = false
  loadingMore = false
  dug.clear()
  resetDig()
  set({ clips: [], currentId: '', status: 'loading', hasMore: true, caughtUp: false, newCount: 0, thread: '' })

  firstFetch = true
  const cached = unblocked(readCache(get().feeds))
  if (cached.length) show(cached, false)
  if (playFirst) {
    const id = playFirst
    playFirst = ''
    putAndPlay(id)
  }
  if (pool.connectedCount === 0) await waitForRelay(6000)
  let fetched = await fetchSelection().catch(() => [] as Clip[])
  if (mine !== generation) return
  if (!fetched.length && !get().clips.length) {
    // Relays may have been slow to wake: one more try before saying there's nothing.
    fetched = await fetchSelection().catch(() => [] as Clip[])
    if (mine !== generation) return
  }
  if (get().clips.length) merge(fetched)
  else if (!fetched.length) set({ status: pool.connectedCount ? 'empty' : 'failed', hasMore: false })
  else show(fetched, true)
  firstFetch = false
  placeFriendClips()
  digIfFew()
  // Slow relays answer a moment later. While nobody has started a clip, what they found goes
  // straight in, once, rather than waiting behind "N new" above an older clip.
  setTimeout(() => { if (mine === generation && !started && get().newCount) showNew(false) }, 4000)
}

function waitForRelay(ms: number): Promise<void> {
  return new Promise(done => {
    const stop = pool.onChange(() => { if (pool.connectedCount) finish() })
    const timer = setTimeout(() => finish(), ms)
    function finish() { clearTimeout(timer); stop(); done() }
  })
}

function show(clips: Clip[], autoplay: boolean) {
  oldest = oldestOf(clips)
  set({ ...fromTheTop(sorted(clips)), status: 'loaded', hasMore: true, newCount: 0 })
  started = false
  writeCache()
  listen()
  if (autoplay) autoStart()
  enrich(clips)
}

/** Folds fresh clips into a feed already on screen without moving the clip that's playing. */
function merge(fetched: Clip[]) {
  const { clips } = get()
  const known = new Set(clips.map(c => c.id))
  const unseen = fetched.filter(c => !known.has(c.id))
  if (!started) {
    // Nobody has started a clip yet: the newest go first, and it starts there.
    const list = sorted([...clips, ...unseen])
    oldest = oldestOf(list)
    set(fromTheTop(list))
    writeCache()
    listen()
    autoStart()
  } else {
    const shown = publicOnly(clips)
    const newest = shown.length ? Math.max(...shown.map(c => c.timestamp)) : Infinity
    addPending(unseen.filter(c => c.timestamp > newest))
    const older = unseen.filter(c => c.timestamp <= newest)
    if (older.length) {
      const list = sorted([...clips, ...older])
      oldest = oldestOf(list)
      set({ clips: list })
    }
    writeCache()
    if (!shown.length) listen() // only a friend's clip was on screen until now
  }
  set({ status: 'loaded', hasMore: !!oldest })
  enrich(unseen)
}

function autoStart() {
  const atLaunch = launch
  launch = false
  if (atLaunch && get().feeds.includes('global')) waitsForTap = true
  if (get().clips.some(startsByItself)) {
    set(fromTheTop(get().clips))
    if (!waitsForTap) playCurrent()
    return
  }
  if (waitsForTap || miniPicksOnly()) return
  void startOlder()
}

/** Every loaded clip was heard: look further back for one that wasn't. */
async function startOlder() {
  const mine = generation
  for (let i = 0; i < 4 && get().hasMore; i++) {
    await loadMore()
    if (mine !== generation || started) return
    if (get().clips.some(startsByItself)) { set(fromTheTop(get().clips)); return playCurrent() }
  }
  if (mine === generation) set({ caughtUp: get().clips.some(isVisible) })
}

export async function loadMore() {
  if (!isDefault(get().filters)) return dig()
  if (!get().hasMore || loadingMore || !oldest) return
  loadingMore = true
  const mine = generation
  set({ status: 'more' })
  const more = await fetchSelection(oldest - 1).catch(() => [] as Clip[])
  loadingMore = false
  if (mine !== generation) return
  if (!more.length) {
    // An empty page can just mean relays timed out, so one alone doesn't end the feed.
    if (pool.connectedCount && ++emptyPages >= 2) { set({ hasMore: false }); continueAfterPage = false; placeFriendClips() }
    else if (continueAfterPage) void loadMore()
  } else {
    emptyPages = 0
    const known = new Set(get().clips.map(c => c.id))
    const fresh = more.filter(c => !known.has(c.id))
    oldest = Math.min(oldest, ...more.map(c => c.timestamp))
    for (const c of more) dug.delete(c.id)
    set({ clips: sorted([...get().clips, ...fresh]) })
    placeFriendClips()
    enrich(fresh)
    if (continueAfterPage) {
      const next = nextAfter(get().currentId)
      if (next) { continueAfterPage = false; continuation = 0; set({ currentId: next.id }); playCurrent() }
      else if (get().hasMore && continuation++ < 8) void loadMore()
      else continueAfterPage = false
    }
  }
  set({ status: 'loaded' })
}

// MARK: Finding clips that match the filters
// The clips on screen are only the newest few, and a topic may have none among them. So with a
// filter on, the chosen feeds are read further back, heard clips included, and what matches is added.

const ENOUGH = 10
/** Clips found this way. They can be much older than the feed's pages, so paging ignores them. */
const dug = new Set<string>()
let digs = 0
let digCursor: number | undefined
let digDone = false
/** The filters hid the playing clip and left nothing: the first match found plays in its place. */
let playFound = false

function resetDig() {
  digs++
  digCursor = undefined
  digDone = false
  playFound = false
  if (get().looking) set({ looking: false })
}
function digIfFew() {
  if (!isDefault(get().filters) && get().clips.filter(isVisible).length < ENOUGH) void dig()
}

async function dig() {
  if (digDone || get().looking || get().status === 'loading') return
  const mine = digs
  set({ looking: true })
  let added = 0, empty = 0
  for (let page = 0; page < 6 && added < ENOUGH && !digDone; page++) {
    const { feeds, replies, filters } = get()
    const got = unblocked(await fetchPage(feeds, replies, 100, digCursor).catch(() => [] as Clip[]))
    if (mine !== digs) return
    if (!got.length) {
      // One empty page can be a timeout.
      if (++empty < 2) continue
      digDone = pool.connectedCount > 0
      break
    }
    empty = 0
    digCursor = Math.min(...got.map(c => c.timestamp)) - 1
    const window = RANGES.find(r => r.id === filters.range)!.seconds
    if (window && digCursor < now() - window) digDone = true
    const known = new Set(get().clips.map(c => c.id))
    const fresh = got.filter(c => !known.has(c.id) && isVisible(c))
    if (!fresh.length) continue
    added += fresh.length
    for (const c of fresh) dug.add(c.id)
    set({ clips: sorted([...get().clips, ...fresh]) })
    const clip = currentClip()
    if (!clip || !isVisible(clip)) {
      set({ currentId: get().clips.find(isVisible)?.id ?? '' })
      if (playFound) playCurrent()
    }
    playFound = false
    enrich(fresh)
  }
  set({ looking: false })
  if (!continueAfterPage) return
  const next = nextAfter(get().currentId)
  if (next) { continueAfterPage = false; set({ currentId: next.id }); playCurrent() }
  else if (!digDone && continuation++ < 8) void dig()
  else continueAfterPage = false
}

/** Names and counts from relays. Asking about a friend's clip would tell them it exists. */
function enrich(all: Clip[]) {
  const clips = publicOnly(all)
  if (!clips.length) return
  want(clips.map(c => c.pubkey))
  const asked = Date.now()
  void fetchCounts(clips.map(c => c.id)).then(counts => {
    set({
      // A tap made while counting wins over the count.
      clips: get().clips.map(c => counts.has(c.id) && (touched.get(c.id) ?? 0) < asked ? withCounts(c, counts.get(c.id)) : c),
    })
  })
}

// MARK: New clips

function listen() {
  stopLive?.()
  stopLive = null
  const mine = generation
  const since = Math.max(0, ...publicOnly(get().clips).map(c => c.timestamp))
  void live(get().feeds, since, c => addPending([c])).then(stop => { if (mine === generation) stopLive = stop; else stop() })
}

const late = (clips: Clip[]) => {
  if (!get().feeds.includes('global')) return
  const newest = Math.max(0, ...publicOnly(get().clips).map(c => c.timestamp))
  addPending(clips.filter(c => c.timestamp > newest))
}

function addPending(clips: Clip[]) {
  if (!clips.length) return
  const shown = new Set(get().clips.map(c => c.id))
  for (const c of clips) if (!shown.has(c.id)) pending.set(c.id, c)
  countNew()
}

/** Only clips the listener would actually get. */
function countNew() {
  const shown = new Set(get().clips.map(c => c.id))
  const newCount = [...pending.values()].filter(c => !shown.has(c.id) && !heard.has(c) && isVisible(c)).length + newFriendClips().length
  if (newCount !== get().newCount) set({ newCount })
}

export function showNew(play = true) {
  const fresh = [...[...pending.values()].filter(c => !heard.has(c) && !blocked.has(c.pubkey)), ...newFriendClips()]
  pending = new Map()
  set({ newCount: 0 })
  if (!fresh.length) return
  const known = new Set(get().clips.map(c => c.id))
  const list = sorted([...fresh.filter(c => !known.has(c.id)), ...get().clips])
  set({ ...fromTheTop(list), caughtUp: false })
  writeCache()
  listen()
  if (play) { waitsForTap = false; playCurrent() }
  enrich(fresh)
}

// MARK: Clips for Friends
// Part of Follow, but they come from the private inbox and are kept apart from public clips: never
// saved with the feed, and never asked about on relays.

let friendClips: Clip[] = []
/** The friend's clip to play as soon as Follow opens, before its public clips have loaded. */
let playFirst = ''
/** The public clips of this load haven't arrived yet. */
let firstFetch = false
const asClips = new Map<string, Clip>()

/** A friend's clip as a card in Follow. Its audio is opened here, never streamed. */
function asClip(m: Message): Clip {
  const known = asClips.get(m.id)
  if (known) return known
  const clip: Clip = {
    id: m.id, pubkey: m.sender, name: shortNpub(m.sender), title: m.title ?? '', description: '', tags: [], audioUrl: '', friends: isOnlyMe(m, useChats.getState()) ? ONLY_ME : m.friendCount ?? 0,
    duration: Math.round(m.file?.duration ?? 0), timestamp: m.createdAt, likes: 0, zaps: 0, reposts: 0, replies: 0, saves: 0,
    liked: false, saved: false, zapped: false, reposted: false,
    event: { id: m.id, pubkey: m.sender, created_at: m.createdAt, kind: FILE_KIND, tags: [], content: '', sig: '' },
  }
  asClips.set(m.id, clip)
  return clip
}

/** Unheard friends' clips newer than everything shown: they wait behind "1 new", like public ones. */
function newFriendClips(): Clip[] {
  const { clips, feeds } = get()
  if (!feeds.includes('following') || !clips.length) return []
  const shown = new Set(clips.map(c => c.id)), top = Math.max(...clips.map(c => c.timestamp))
  return friendClips.filter(c => c.timestamp > top && !shown.has(c.id) && !heard.has(c) && c.pubkey !== me())
}

/** Puts friends' clips among the public ones by time, keeping the playing clip where it is. */
/** The same clip for Friends, maybe as a newer copy. */
const sameClip = (a: Clip, b: Clip) => a.id === b.id || (!isPublic(a) && !isPublic(b) && a.pubkey === b.pubkey && a.timestamp === b.timestamp)

function placeFriendClips() {
  // Only Listen, on screen with nothing over it, may start a friend's clip by itself.
  const app = useApp.getState()
  if (!started && (app.tab !== 'listen' || app.sheets.length || app.search || app.expanded || document.hidden)) waitsForTap = true
  const { clips, currentId, status, feeds, hasMore } = get()
  const wanted = feeds.includes('following') && signedIn() ? friendClips : []
  if (!clips.length) {
    // Still loading: they're placed once the public clips are there.
    if (!wanted.length || status === 'loading' || status === 'more') return
    const list = sorted(wanted)
    set({ ...fromTheTop(list), status: 'loaded', hasMore: false })
    started = false
    return autoStart()
  }
  const shown = new Set(clips.map(c => c.id)), known = new Set(wanted.map(c => c.id))
  const waiting = new Set(started ? newFriendClips().map(c => c.id) : [])
  // Older than the public clips loaded so far: they come with those pages.
  const from = hasMore ? oldest : 0
  const added = wanted.filter(c => !shown.has(c.id) && !waiting.has(c.id) && c.timestamp >= from && !clips.some(o => o.id === currentId && sameClip(o, c)))
  const kept = clips.filter(c => isPublic(c) || known.has(c.id) || c.id === currentId)
  if (added.length || kept.length !== clips.length) {
    const list = sorted([...kept, ...added])
    // While the newest public clips are still on their way, they start the feed.
    const start = !started && !firstFetch && added.length > 0 && list.some(startsByItself)
    set(start ? fromTheTop(list) : { clips: list })
    if (start && !waitsForTap) playCurrent()
  }
  countNew()
}

/** Goes to a friend's clip in Follow and plays it. */
export function playFriendClip(id: string) {
  refreshFriendClips()
  if (!friendClips.some(c => c.id === id)) return
  if (get().feeds.includes('following')) return putAndPlay(id)
  playFirst = id
  chooseFeeds(['following'])
}

function putAndPlay(id: string) {
  const clip = friendClips.find(c => c.id === id)
  if (!clip) return
  if (!get().clips.some(c => c.id === id)) set({ clips: sorted([...get().clips, clip]), status: get().status === 'loading' ? 'loaded' : get().status })
  countNew()
  waitsForTap = false
  if (get().currentId === id && feedPlayer.current.key === id && feedPlayer.current.state === 'playing') return
  set({ currentId: id })
  playCurrent()
}

function refreshFriendClips() {
  const next = signedIn() ? friendsClips(useChats.getState()).map(asClip) : []
  if (next.length === friendClips.length && next.every((c, i) => c === friendClips[i])) return
  // Your own clip leaves the list only when you delete it, here or on another device. Sent again to a
  // friend who missed it, it's still there: the new copy has the same second.
  const gone = new Set([...friendClips, ...get().clips].filter(c => !isPublic(c) && c.pubkey === me() && !next.some(n => sameClip(n, c))).map(c => c.id))
  friendClips = next
  if (gone.size) dropClips(gone)
  placeFriendClips()
}

/** Deleted clips leave at once, even the playing one: the next clip takes its place. */
function dropClips(gone: Set<string>) {
  for (const id of gone) asClips.delete(id)
  if (gone.has(useApp.getState().expanded?.id ?? '')) useApp.setState({ expanded: null })
  const wasCurrent = gone.has(get().currentId)
  const { clips, currentId } = get()
  const at = clips.findIndex(c => c.id === currentId)
  const stays = (c: Clip) => !gone.has(c.id) && isVisible(c)
  const next = wasCurrent ? clips.slice(at + 1).find(stays) ?? clips.slice(0, Math.max(at, 0)).reverse().find(stays) : undefined
  const wasPlaying = wasCurrent && (feedPlayer.current.state === 'playing' || feedPlayer.current.state === 'loading')
  if (wasCurrent) feedPlayer.stop()
  set({ clips: clips.filter(c => !gone.has(c.id)), ...(wasCurrent ? { currentId: next?.id ?? '' } : {}) })
  if (!get().clips.length && get().status === 'loaded') set({ status: 'empty' })
  if (next && wasPlaying) playCurrent()
}

/** Another account took over: nothing of the last one stays on screen or in the player. */
function forgetFriendClips() {
  friendClips = []
  playFirst = ''
  asClips.clear()
  const clip = currentClip(), clips = publicOnly(get().clips)
  if (clips.length === get().clips.length) return
  if (clip && !isPublic(clip)) { feedPlayer.stop(); useApp.setState({ expanded: null }) }
  set({ clips, currentId: clip && isPublic(clip) ? clip.id : (clips.find(startsByItself) ?? clips[0])?.id ?? '' })
  countNew()
}

const clipAudio = (id: string) => {
  const m = useChats.getState().messages.find(x => x.id === id)
  return m ? noteAudio(m) : Promise.reject(new Error('This clip is gone'))
}

let lastPrivate: unknown[] = []
const privateChanged = () => {
  const s = useChats.getState()
  const now = [s.messages, s.accepted, s.owner, useSocial.getState().following, useFriends.getState().friends, blocked.snapshot()]
  if (now.every((x, i) => x === lastPrivate[i])) return
  lastPrivate = now
  refreshFriendClips()
}
for (const store of [useChats, useSocial, useFriends]) (store.subscribe as (l: () => void) => void)(privateChanged)
blocked.subscribe(privateChanged)

// MARK: Playing

function playCurrent() {
  const clip = currentClip()
  if (!clip) return
  started = true
  if (isPublic(clip)) feedPlayer.load(clip.id, clip.audioUrl)
  else void feedPlayer.open(clip.id, () => clipAudio(clip.id))
  setMediaSession({ title: titleOf(clip), artist: nameOf(clip.pubkey, clip.name), artwork: profileOf(clip.pubkey)?.avatar },
    { next: () => skip(1), previous: () => skip(-1) })
  const next = nextAfter(clip.id)
  if (next) setTimeout(() => { if (get().currentId === clip.id && feedPlayer.current.state === 'playing') { if (isPublic(next)) preload(next.audioUrl); else clipAudio(next.id).catch(() => { /* tried again when it plays */ }) } }, 3500)
  nearEnd()
}

function nearEnd() {
  const { clips, currentId } = get()
  if (clips.findIndex(c => c.id === currentId) >= clips.length - 5) void loadMore()
}

/** The next clip that may play by itself. */
function nextAfter(id: string): Clip | undefined {
  const { clips } = get()
  const at = clips.findIndex(c => c.id === id)
  return clips.slice(at + 1).find(startsByItself)
}

/** Whose clip link brought someone here: they follow that person when they join. */
export let linkAuthor = ''

/** A shared clip link: the clip plays at the top of Home once the feed is in. */
export async function openLinkClip(id: string) {
  waitsForTap = true
  const events = await pool.query([{ ids: [id] }], { timeout: 7000, quorum: 1 }).catch(() => [])
  const clip = events[0] ? clipFrom(events[0]) : null
  if (!clip) { waitsForTap = false; return toast("Couldn't find that clip. It may have been deleted", 'error') }
  if (!signedIn()) linkAuthor = clip.pubkey
  want([clip.pubkey])
  for (let i = 0; i < 60 && get().status === 'loading'; i++) await new Promise(r => setTimeout(r, 250))
  putOnTop(clip)
  set({ status: get().status === 'loading' || get().status === 'empty' ? 'loaded' : get().status })
  waitsForTap = false
  playCurrent()
}

/** Someone new joined from this person's link: their latest clip comes first on Home (it isn't started). */
export async function putInviterOnTop(pubkey: string) {
  const events = await pool.query([{ kinds: [1222], authors: [pubkey], limit: 5 }], { timeout: 7000, quorum: 1 }).catch(() => [])
  const clip = events.sort((a, b) => b.created_at - a.created_at).map(clipFrom).find(c => !!c)
  if (!clip) return
  want([clip.pubkey])
  // Making the account loads the feed again: after that, or it would be replaced.
  await new Promise(r => setTimeout(r, 1000))
  for (let i = 0; i < 80 && get().status === 'loading'; i++) await new Promise(r => setTimeout(r, 250))
  if (get().clips.some(c => c.id === clip.id)) return
  const playing = get().currentId
  putOnTop(clip)
  set({ status: 'loaded', ...(playing ? { currentId: playing } : {}) })
}

/** A clip found in search or by Ask: it plays at the top of Home. */
export function playClip(clip: Clip) {
  if (get().clips.some(c => c.id === clip.id)) set({ currentId: clip.id })
  else { putOnTop(clip); if (get().status === 'empty') set({ status: 'loaded' }) }
  waitsForTap = false
  playCurrent()
}

/** Play or pause a clip the listener tapped. */
export function play(id: string) {
  waitsForTap = false
  if (get().currentId === id && feedPlayer.current.key === id) return feedPlayer.toggle()
  set({ currentId: id })
  playCurrent()
}

/** The next or previous clip on screen, heard or not: it's the listener's choice. */
export function skip(step: 1 | -1): Clip | undefined {
  const list = get().clips.filter(isVisible)
  const next = list[list.findIndex(c => c.id === get().currentId) + step]
  if (!next) { if (step > 0) void loadMore(); return }
  waitsForTap = false
  set({ currentId: next.id })
  playCurrent()
  return next
}

function advance() {
  const next = nextAfter(get().currentId)
  if (next) { set({ currentId: next.id }); return playCurrent() }
  if (isDefault(get().filters) ? !get().hasMore : digDone) return
  continueAfterPage = true
  continuation = 0
  void loadMore()
}

feedPlayer.onEnded = () => {
  const clip = currentClip()
  if (!clip || feedPlayer.current.key !== clip.id) return
  heard.add(clip)
  if (!hold) advance()
}
feedPlayer.onFailed = () => {
  const clip = currentClip()
  if (!clip || failed.has(clip.id)) return
  failed.add(clip.id)
  advance()
}
feedPlayer.onTime = v => {
  const clip = currentClip()
  if (!clip || v.key !== clip.id || v.state !== 'playing') return
  if (!isPublic(clip)) markHeard(clip.id)
  const length = clip.duration || v.duration
  if (v.time >= (length > 0 ? Math.min(10, length * 0.8) : 10) && !heard.has(clip)) heard.add(clip)
}

// MARK: Choosing

export function chooseFeeds(feeds: Feed[]) {
  if (!feeds.length) return
  waitsForTap = false
  launch = false
  feedPlayer.stop()
  set({ feeds })
  save(FEEDS_KEY, feeds)
  void loadFeed()
}
export function setReplies(on: boolean) { set({ replies: on }); void loadFeed() }
export function setFilters(filters: Filters) {
  resetDig()
  set({ filters })
  const clip = currentClip()
  if (clip && !isVisible(clip)) {
    const wasPlaying = feedPlayer.current.state === 'playing' || feedPlayer.current.state === 'loading'
    moveOff()
    playFound = wasPlaying && !get().clips.some(isVisible)
  }
  countNew()
  digIfFew()
}
export function setSort(sort: Sort) { set({ sort }); set({ clips: sorted(get().clips) }) }

/** The current clip was just hidden: go to the next one. */
export function moveOff() {
  const { clips, currentId } = get()
  const at = clips.findIndex(c => c.id === currentId)
  const next = clips.slice(at + 1).find(isVisible) ?? clips.slice(0, Math.max(at, 0)).reverse().find(isVisible)
  const wasPlaying = feedPlayer.current.state === 'playing' || feedPlayer.current.state === 'loading'
  if (!next) return feedPlayer.stop()
  set({ currentId: next.id })
  if (wasPlaying) playCurrent(); else feedPlayer.stop()
}

// Hiding, reporting, deleting or blocking takes effect at once.
for (const list of [blocked, deleted, reported, hidden]) list.subscribe(() => {
  set({ clips: [...get().clips] })
  const clip = currentClip()
  if (clip && isGone(clip)) moveOff()
})

// Following or unfollowing updates the feed in place.
let lastFollows = useSocial.getState().following
useSocial.subscribe(s => {
  if (s.following === lastFollows) return
  const changed = s.following.size !== lastFollows.size
  lastFollows = s.following
  if (!changed || !get().feeds.includes('following') || get().status === 'loading') return
  if (!get().clips.length) return void loadFeed()
  if (!get().feeds.includes('global')) {
    set({ clips: get().clips.filter(c => c.id === get().currentId || !isPublic(c) || c.replyTo || s.following.has(c.pubkey) || c.pubkey === MINIPICKS_OWNER) })
  }
  const mine = generation
  void fetchSelection().then(f => { if (mine === generation) merge(f) })
})

let lastPubkey = useAuth.getState().pubkey
useAuth.subscribe(s => {
  if (s.pubkey === lastPubkey) return
  lastPubkey = s.pubkey
  forgetFriendClips()
  const { feeds } = get()
  if (!s.pubkey && feeds.includes('following')) return chooseFeeds(feeds.filter(f => f !== 'following').length ? feeds.filter(f => f !== 'following') : ['miniPicks'])
  // What's liked, saved and zapped belongs to one account.
  set({ clips: get().clips.map(c => ({ ...c, liked: false, reposted: false, zapped: false })) })
  if (s.pubkey) enrich(get().clips)
})

// MARK: Actions. The tap shows at once and is undone if no relay took it.

export function patch(id: string, change: (c: Clip) => Partial<Clip>) {
  touched.set(id, Date.now())
  set({ clips: get().clips.map(c => (c.id === id ? { ...c, ...change(c) } : c)) })
  const open = useApp.getState().expanded
  if (open?.id === id) useApp.setState({ expanded: { ...open, ...change(open) } })
}

export function needsAccount(run: () => void) { if (signedIn()) run(); else openSheet({ type: 'signIn' }) }

export function like(clip: Clip) {
  const on = !clip.liked
  haptic()
  patch(clip.id, c => ({ liked: on, likes: Math.max(0, c.likes + (on ? 1 : -1)) }))
  void setLiked(clip.id, clip.pubkey, on).then(ok => {
    if (ok) return
    patch(clip.id, c => ({ liked: !on, likes: Math.max(0, c.likes + (on ? -1 : 1)) }))
    toast(on ? "Couldn't send your like. Try again" : "Couldn't take back your like. Try again", 'error')
  })
}

export function repost(clip: Clip) {
  const on = !clip.reposted
  haptic()
  patch(clip.id, c => ({ reposted: on, reposts: Math.max(0, c.reposts + (on ? 1 : -1)) }))
  void setReposted(clip, on).then(ok => {
    if (ok) return toast(on ? 'Reposted' : 'Repost taken back', 'success')
    patch(clip.id, c => ({ reposted: !on, reposts: Math.max(0, c.reposts + (on ? -1 : 1)) }))
    toast(on ? "Couldn't repost. Try again" : "Couldn't take back your repost. Try again", 'error')
  })
}

export function bookmark(clip: Clip) {
  const on = !useSocial.getState().saved.has(clip.id)
  haptic()
  patch(clip.id, c => ({ saves: Math.max(0, c.saves + (on ? 1 : -1)) }))
  void setSaved(clip.id, on).then(ok => {
    if (ok) return toast(on ? 'Saved' : 'Removed from saved', 'success')
    patch(clip.id, c => ({ saves: Math.max(0, c.saves + (on ? -1 : 1)) }))
    toast("Couldn't update your saved clips. Try again", 'error')
  })
}
