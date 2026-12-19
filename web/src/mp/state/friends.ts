// The people who can hear the clips you send to Friends. Only you know who is on the list: it's a
// NIP-51 follow set (kind 30000, d = "minipod-friends") whose names are encrypted to your own key, so
// it follows you to your phone and nobody else can read it. Nobody is told when they're added or
// removed. Mirrors iOS FriendList.swift and Android FriendList.kt.
import { create } from 'zustand'
import { Kind, now } from '../core/nostr'
import { pool } from '../core/relays'
import { load, save } from '../core/storage'
import { decrypt44, encrypt44, me, publish, useAuth } from './auth'
import { want } from './people'

const LIST_ID = 'minipod-friends'
/** Every friend gets their own encrypted copy, so a very long list would be slow to send. */
export const FRIENDS_LIMIT = 30
export const FRIENDS_FULL = `You can have up to ${FRIENDS_LIMIT} friends.`
const NOT_SAVED = "Couldn't save your friends. Check your connection and try again."
const cacheKey = (pk: string) => 'mp2.friends.' + pk

export const useFriends = create<{ friends: string[]; saving: boolean }>(() => ({ friends: [], saving: false }))

let owner = ''
/** The list was read from relays, so saving can't replace a longer one with a stale copy. */
let loaded = false
let loading: Promise<boolean> | undefined
let savedAt = 0

function accountChanged(pubkey: string) {
  if (pubkey === owner) return
  owner = pubkey
  loaded = false
  loading = undefined
  savedAt = 0
  const friends = pubkey ? load<string[]>(cacheKey(pubkey), []) : []
  useFriends.setState({ friends, saving: false })
  want(friends)
  if (pubkey) void ensure()
}

function show(friends: string[], at: number) {
  savedAt = at
  save(cacheKey(owner), friends)
  useFriends.setState({ friends })
  want(friends)
}

/** Reads the newest list. True when it's sure to be the newest (or known not to exist): enough relays
 *  answered, or they still have the one this browser already knew. */
function ensure(): Promise<boolean> {
  const pk = owner
  if (loading) return loading
  const run = (async () => {
    try {
      const { events, sure: enough } = await pool.queryStatus([{ authors: [pk], kinds: [Kind.followSet], '#d': [LIST_ID], limit: 1 }], { timeout: 6000, quorum: 0.8 })
      if (pk !== me() || pk !== owner) return false
      const newest = events.filter(e => e.pubkey === pk && e.kind === Kind.followSet).sort((a, b) => b.created_at - a.created_at)[0]
      if (!newest) { if (enough) loaded = true; return enough }
      const sure = enough || (loaded && newest.created_at >= savedAt)
      if (newest.created_at > savedAt) {
        const tags = newest.content ? JSON.parse(await decrypt44(pk, newest.content)) as string[][] : []
        if (pk !== me() || pk !== owner) return false
        show([...new Set(tags.filter(t => t[0] === 'p' && /^[0-9a-f]{64}$/.test(t[1] ?? '') && t[1] !== pk).map(t => t[1]))], newest.created_at)
      }
      if (sure) loaded = true
      return sure
    } catch { return false }
  })()
  loading = run
  void run.finally(() => { if (loading === run) loading = undefined })
  return run
}

/** Changes the real list, saves it, and only then shows it: a friend shown as removed must really be
 *  removed before the next clip goes out. */
async function change(edit: (list: string[]) => string[]) {
  const pk = owner
  if (useFriends.getState().saving) throw new Error(NOT_SAVED)
  useFriends.setState({ saving: true })
  try {
    // Read again each time: the list may have changed on the phone since.
    if (!pk || !(await ensure()) || pk !== owner) throw new Error(NOT_SAVED)
    const before = useFriends.getState().friends, next = edit(before)
    if (next.length === before.length && next.every((p, i) => p === before[i])) return
    const at = Math.max(now(), savedAt + 1)
    const sent = await (async () => {
      try {
        // Only this account may encrypt and sign its list: both refuse if another one is in use.
        const content = await encrypt44(pk, JSON.stringify(next.map(p => ['p', p])), pk)
        return await publish({ kind: Kind.followSet, tags: [['d', LIST_ID]], content, created_at: at, as: pk })
      } catch { return null }
    })()
    if (!sent) throw new Error(NOT_SAVED)
    if (pk === owner) show(next, at)
  } finally { if (pk === owner) useFriends.setState({ saving: false }) }
}

export const addFriends = (people: string[]) => change(list => {
  const next = [...new Set([...list, ...people])]
  if (next.length > FRIENDS_LIMIT) throw new Error(FRIENDS_FULL)
  return next
})
export const removeFriend = (person: string) => change(list => list.filter(p => p !== person))

useAuth.subscribe(s => accountChanged(s.pubkey))
accountChanged(useAuth.getState().pubkey)
