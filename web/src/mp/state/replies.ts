// Voice replies to one clip.
import { create } from 'zustand'
import { Kind } from '../core/nostr'
import { clipsFrom, type Clip } from '../core/posts'
import { pool } from '../core/relays'
import { deleteEvent, fetchCounts, setLiked, withCounts } from './social'
import { blocked, deleted, reported } from './lists'
import { toast } from './app'
import { patch } from './feed'
import { want } from './people'

interface Replies { lists: Record<string, { items: Clip[]; loading: boolean } | undefined> }
export const useReplies = create<Replies>(() => ({ lists: {} }))

const put = (id: string, items: Clip[], loading: boolean) => useReplies.setState(s => ({ lists: { ...s.lists, [id]: { items, loading } } }))

export async function loadReplies(clipId: string) {
  const before = useReplies.getState().lists[clipId]?.items ?? []
  put(clipId, before, true)
  const events = await pool.query([{ kinds: [Kind.voiceComment, Kind.voiceReply], '#e': [clipId], limit: 200 }], { timeout: 6000 })
  const found = clipsFrom(events).filter(c => !deleted.has(c.id) && !reported.has(c.id) && !blocked.has(c.pubkey))
  const ids = new Set(found.map(c => c.id))
  // One just sent may not be back from the relays yet.
  const items = [...before.filter(c => !ids.has(c.id) && c.timestamp > Date.now() / 1000 - 120), ...found].sort((a, b) => b.timestamp - a.timestamp)
  want(items.map(c => c.pubkey))
  put(clipId, items, false)
  if (!items.length) return
  patch(clipId, c => ({ replies: Math.max(c.replies, items.length) }))
  const counts = await fetchCounts(items.map(c => c.id))
  put(clipId, (useReplies.getState().lists[clipId]?.items ?? items).map(c => withCounts(c, counts.get(c.id))), false)
}

export function addReply(clipId: string, reply: Clip) {
  put(clipId, [reply, ...(useReplies.getState().lists[clipId]?.items ?? [])], false)
  patch(clipId, c => ({ replies: c.replies + 1 }))
}

export function likeReply(clipId: string, reply: Clip) {
  const on = !reply.liked
  const change = (to: boolean) => put(clipId, (useReplies.getState().lists[clipId]?.items ?? [])
    .map(c => (c.id === reply.id ? { ...c, liked: to, likes: Math.max(0, c.likes + (to ? 1 : -1)) } : c)), false)
  change(on)
  void setLiked(reply.id, reply.pubkey, on).then(ok => {
    if (ok) return
    change(!on)
    toast(on ? "Couldn't send your like. Try again" : "Couldn't take back your like. Try again", 'error')
  })
}

export async function deleteReply(clipId: string, reply: Clip) {
  const result = await deleteEvent(reply.id, reply.event.kind)
  if (result === null) return toast("Couldn't delete this reply. Try again", 'error')
  put(clipId, (useReplies.getState().lists[clipId]?.items ?? []).filter(c => c.id !== reply.id), false)
  patch(clipId, c => ({ replies: Math.max(0, c.replies - 1) }))
  toast(result ? 'Reply deleted' : 'Deleted here. Some relays may keep a copy', result ? 'success' : 'info')
}
