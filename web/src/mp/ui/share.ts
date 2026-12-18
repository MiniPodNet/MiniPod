import { nip19 } from 'nostr-tools'
import { getRelays, MINIPICKS_RELAYS } from '../core/relays'
import { titleOf, type Clip } from '../core/posts'
import { openSheet, toast } from '../state/app'
import { needsAccount } from '../state/feed'
import { blocked } from '../state/lists'
import { copy } from './kit'

/** A clip's web link, with the relays that hold it so the web player always finds it. */
export function clipLink(clip: Clip): string {
  const relays = [...new Set([...MINIPICKS_RELAYS, ...getRelays()])].slice(0, 4)
  try {
    return 'https://minipod.net/clip/' + nip19.neventEncode({ id: clip.id, relays, author: clip.pubkey, kind: clip.event.kind })
  } catch { return 'https://minipod.net/clip/' + clip.id }
}

export async function shareClip(clip: Clip) {
  const url = clipLink(clip)
  if (navigator.share) {
    try { await navigator.share({ title: titleOf(clip), url }); return } catch (e) { if ((e as Error).name === 'AbortError') return }
  }
  await copyLink(clip)
}
export async function copyLink(clip: Clip) {
  toast((await copy(clipLink(clip))) ? 'Link copied' : "Couldn't copy the link", 'success')
}

export function confirmBlock(pubkey: string, name: string, after?: () => void) {
  openSheet({
    type: 'actions', title: `Block ${name}?`, message: "You won't hear their clips anymore.",
    actions: [{ label: 'Block', destructive: true, run: () => { blocked.add(pubkey); toast(`Blocked ${name}`); after?.() } }],
  })
}
export const report = (pubkey: string, name: string, eventId?: string, onDone?: () => void) =>
  openSheet({ type: 'report', target: { pubkey, name, eventId }, onDone })
export const zap = (clip: Clip) => needsAccount(() => openSheet({ type: 'zap', clip }))
