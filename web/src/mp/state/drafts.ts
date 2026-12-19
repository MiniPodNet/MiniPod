// Clips that couldn't be posted, kept on this device. Same place the web app has always kept them.
// Each draft belongs to the account that recorded it: another account on this browser never sees,
// plays or posts it.
import { create } from 'zustand'
import type { Recording } from '../core/recorder'
import { finishWipe, load, save } from '../core/storage'
import { sidePlayer } from '../core/player'
import { accounts, useAuth } from './auth'

export interface Draft { id: string; duration: number; title: string; description: string; tags: string[]; createdAt: number; language?: string
  /** The account that recorded it. Drafts saved before this was kept have none, see `adopt`. */
  owner?: string }
const KEY = 'audio_drafts'
const ADOPTED = 'mp2.draftsOwned'

export const useDrafts = create<{ drafts: Draft[] }>(() => ({ drafts: adopt(load<Draft[]>(KEY, [])) }))

/** Older drafts don't say whose they are. Only once, the first time this version runs, do they go to
 *  the account in this browser if it's the only one: it could already see and post every draft. After
 *  that, or with several accounts, they stay hidden from everyone (and go with "Delete everything").
 *  Who's still signed in later never decides whose they are. */
function adopt(drafts: Draft[]): Draft[] {
  if (load<boolean>(ADOPTED, false)) return drafts
  save(ADOPTED, true)
  const all = accounts()
  if (all.length !== 1 || drafts.every(d => d.owner)) return drafts
  const fixed = drafts.map(d => d.owner ? d : { ...d, owner: all[0].pubkey })
  save(KEY, fixed)
  return fixed
}

/** The drafts of the account in use. */
export function useMyDrafts(): Draft[] {
  const me = useAuth(s => s.pubkey)
  const drafts = useDrafts(s => s.drafts)
  return me ? drafts.filter(d => d.owner === me) : []
}

function db(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const r = indexedDB.open('AudioDraftsDB', 1)
    r.onerror = () => reject(r.error)
    r.onsuccess = () => resolve(r.result)
    r.onupgradeneeded = () => { if (!r.result.objectStoreNames.contains('audioBlobs')) r.result.createObjectStore('audioBlobs') }
  })
}
/** Runs one request and answers once its transaction is complete (so "saved" means saved), then closes the database. */
async function store<T>(mode: IDBTransactionMode, run: (s: IDBObjectStore) => IDBRequest<T>): Promise<T> {
  const d = await db()
  try {
    return await new Promise<T>((resolve, reject) => {
      const t = d.transaction('audioBlobs', mode)
      const r = run(t.objectStore('audioBlobs'))
      t.oncomplete = () => resolve(r.result)
      t.onerror = t.onabort = () => reject(t.error ?? r.error)
    })
  } finally { d.close() }
}

const write = (drafts: Draft[]) => { save(KEY, drafts); useDrafts.setState({ drafts }) }
/** The list as it's saved now: another MiniPod window may have added or removed a draft since this
 *  one last looked, and writing an older copy would drop that window's draft from the list. */
const latest = () => load<Draft[]>(KEY, useDrafts.getState().drafts)
// When another window changes the list, this one shows the change too.
if (typeof window !== 'undefined') window.addEventListener('storage', e => { if (e.key === KEY) useDrafts.setState({ drafts: latest() }) })
const mine = (id: string) => { const me = useAuth.getState().pubkey; return !!me && useDrafts.getState().drafts.some(d => d.id === id && d.owner === me) }

export async function saveDraft(recording: Recording, info: { title: string; tags: string[]; language?: string }) {
  const owner = useAuth.getState().pubkey
  if (!owner) throw new Error('Sign in to save drafts')
  const id = `draft-${Date.now()}-${Math.random().toString(36).slice(2, 11)}`
  await store('readwrite', s => s.put(recording.blob, id))
  const drafts = [{ id, duration: recording.duration, description: '', createdAt: Date.now(), ...info, owner }, ...latest()]
  save(KEY, drafts)
  // Saved only if the list of drafts was really written too: otherwise the recording would be left
  // in the browser with nothing pointing to it.
  if (!load<Draft[]>(KEY, []).some(d => d.id === id)) {
    await store('readwrite', s => s.delete(id)).catch(() => undefined)
    throw new Error("This browser isn't saving anything (storage is full or blocked), so the draft couldn't be kept")
  }
  useDrafts.setState({ drafts })
}
/** The audio of one of your own drafts; nothing for anyone else's. Checked again once read: the
 *  account may have changed while the browser was reading it. */
export async function draftBlob(id: string): Promise<Blob | undefined> {
  const owner = useAuth.getState().pubkey
  if (!mine(id)) return undefined
  const blob = await store('readonly', s => s.get(id) as IDBRequest<Blob | undefined>).catch(() => undefined)
  return useAuth.getState().pubkey === owner && mine(id) ? blob : undefined
}
/** True once the draft is really gone. */
export async function deleteDraft(id: string): Promise<boolean> {
  if (!mine(id)) return false
  return removeDraft(id)
}
/** True once both the recording and its place in the list are gone. If the recording couldn't be
 *  deleted, it stays in the list: that's how it's found to delete again, by hand or at sign-out. */
async function removeDraft(id: string): Promise<boolean> {
  const audioGone = await store('readwrite', s => s.delete(id)).then(() => true, () => false)
  if (!audioGone) return false
  const drafts = latest().filter(d => d.id !== id)
  write(drafts)
  return !load<Draft[]>(KEY, []).some(d => d.id === id)
}

// A draft playing when the account changes stops: it belongs to the account that was in use.
let draftsFor = useAuth.getState().pubkey
useAuth.subscribe(s => {
  if (s.pubkey === draftsFor) return
  draftsFor = s.pubkey
  if (sidePlayer.snapshot().key.startsWith('draft:')) sidePlayer.stop()
})
/** One account's drafts, when it signs out and deletes its things. True once all of them are gone. */
export async function forgetDrafts(owner: string): Promise<boolean> {
  let all = true
  for (const d of latest()) if (d.owner === owner) all = (await removeDraft(d.id)) && all
  return all
}
/** Every draft on this browser, whoever's. True once the drafts database is really gone; if it
 *  isn't, a later start deletes it. */
export async function clearDrafts(): Promise<boolean> {
  for (const d of latest()) await removeDraft(d.id)
  return finishWipe(['AudioDraftsDB'])
}
