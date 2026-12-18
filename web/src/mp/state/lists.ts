// Lists kept on this device only: heard, deleted, reported, hidden and blocked. Each account has its own.
import { useSyncExternalStore } from 'react'
import type { Clip } from '../core/posts'
import { IdStore } from '../core/storage'
import { accounts, useAuth } from './auth'

const heardIds = new IdStore('minipod.minipicks.listened.ids.v1', 5000)
const heardUrls = new IdStore('minipod.minipicks.listened.urls.v1', 5000)
export const deleted = new IdStore('mp2.deleted')
export const reported = new IdStore('mp2.reported')
export const hidden = new IdStore('mp2.hidden')
export const blocked = new IdStore('sharp.blockedUsers', 5000)

const follow = (pubkey: string) => IdStore.switchAccount(pubkey, accounts().length === 1)
follow(useAuth.getState().pubkey)
useAuth.subscribe((a, b) => { if (a.pubkey !== b.pubkey) follow(a.pubkey) })

const urlKey = (raw: string) => { try { const u = new URL(raw.trim()); return (u.origin + u.pathname + u.search).toLowerCase() } catch { return '' } }

/** Clips already listened to, in any feed. They never play by themselves again. */
export const heard = {
  has: (clip: Pick<Clip, 'id' | 'audioUrl'>) => heardIds.has(clip.id) || heardUrls.has(urlKey(clip.audioUrl)),
  add: (clip: Pick<Clip, 'id' | 'audioUrl'>) => { const u = urlKey(clip.audioUrl); if (u) heardUrls.add(u); heardIds.add(clip.id) },
  clear: () => { heardIds.clear(); heardUrls.clear() },
  subscribe: heardIds.subscribe, snapshot: heardIds.snapshot,
}

/** Re-renders when the list changes. */
export const useList = (s: { subscribe: (l: () => void) => () => void; snapshot: () => number }) => useSyncExternalStore(s.subscribe, s.snapshot)

export const isGone = (clip: Pick<Clip, 'id' | 'pubkey'>) =>
  deleted.has(clip.id) || reported.has(clip.id) || hidden.has(clip.id) || blocked.has(clip.pubkey)
