// Likes, reposts, zaps and voice replies on your clips. What's been read stays on this device.
import { create } from 'zustand'
import { Kind, type NostrEvent } from '../core/nostr'
import { pool } from '../core/relays'
import { load, save } from '../core/storage'
import { useAuth } from './auth'
import { want } from './people'

export interface Item { id: string; actor: string; icon: 'like' | 'repost' | 'zap' | 'reply'; text: string; at: number }
interface State { items: Item[]; unread: boolean; loading: boolean }
export const useNotifications = create<State>(() => ({ items: [], unread: false, loading: true }))

const LIMIT = 80
let owner = ''
let stop: (() => void) | null = null
const readKey = () => 'mp2.notifications.read.' + owner
const filter = (pubkey: string) => ({ kinds: [Kind.reaction, Kind.repost, Kind.genericRepost, Kind.zapReceipt, Kind.voiceComment, Kind.voiceReply], '#p': [pubkey], limit: LIMIT })

function toItem(e: NostrEvent): Item | null {
  if (!e.tags.some(t => t[0] === 'p' && t[1] === owner)) return null
  // Receipts are published by wallets; the uppercase P tag names the sender.
  const actor = e.kind === Kind.zapReceipt ? e.tags.find(t => t[0] === 'P')?.[1] ?? e.pubkey : e.pubkey
  if (actor === owner) return null
  const base = { id: e.id, actor, at: e.created_at }
  if (e.kind === Kind.reaction && e.content !== '-') return { ...base, icon: 'like', text: 'liked your clip' }
  if (e.kind === Kind.repost || e.kind === Kind.genericRepost) return { ...base, icon: 'repost', text: 'reposted your clip' }
  if (e.kind === Kind.zapReceipt) return { ...base, icon: 'zap', text: 'zapped you' }
  if (e.kind === Kind.voiceComment || e.kind === Kind.voiceReply) return { ...base, icon: 'reply', text: 'replied with their voice' }
  return null
}

function merge(events: NostrEvent[]) {
  const all = new Map(useNotifications.getState().items.map(i => [i.id, i]))
  for (const e of events) if (!all.has(e.id)) { const i = toItem(e); if (i) all.set(i.id, i) }
  const items = [...all.values()].sort((a, b) => b.at - a.at).slice(0, LIMIT)
  const read = new Set(load<string[]>(readKey(), []))
  want(items.map(i => i.actor))
  useNotifications.setState({ items, unread: items.some(i => !read.has(i.id)) })
}

function observe(pubkey: string) {
  if (pubkey === owner) return
  owner = pubkey
  stop?.()
  stop = null
  useNotifications.setState({ items: [], unread: false, loading: true })
  if (!pubkey) return
  let batch: NostrEvent[] = []
  let timer: ReturnType<typeof setTimeout> | undefined
  stop = pool.subscribe([filter(pubkey)], e => {
    if (owner !== pubkey) return
    batch.push(e)
    clearTimeout(timer)
    timer = setTimeout(() => { merge(batch); batch = [] }, 300)
  })
}
export function startNotifications() {
  useAuth.subscribe(s => observe(s.pubkey))
  observe(useAuth.getState().pubkey)
}

export async function refreshNotifications() {
  if (!owner) return
  merge(await pool.query([filter(owner)], { timeout: 4000 }))
  useNotifications.setState({ loading: false })
}

export function markRead() {
  const { items, unread } = useNotifications.getState()
  if (!unread) return
  const ids = items.map(i => i.id)
  save(readKey(), [...new Set([...ids, ...load<string[]>(readKey(), [])])].slice(0, LIMIT * 4))
  useNotifications.setState({ unread: false })
}
