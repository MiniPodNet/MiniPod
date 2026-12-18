// Checks event ids and signatures off the main thread, so a page of notes never freezes scrolling.
import { verifyEvent, type Event } from 'nostr-tools'

const hex = (v: unknown, length: number) => typeof v === 'string' && v.length === length && /^[0-9a-f]+$/.test(v)

self.onmessage = (message: MessageEvent<{ job: number; events: Event[] }>) => {
  const ok = message.data.events.map(event => {
    try {
      // Lowercase only: one key must not be writable two ways, or a blocked person could return.
      return hex(event.id, 64) && hex(event.pubkey, 64) && hex(event.sig, 128) && verifyEvent(event)
    } catch { return false }
  })
  self.postMessage({ job: message.data.job, ok })
}
