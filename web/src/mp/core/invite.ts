// Invite links: https://minipod.net/i/<npub>#<secret>. The format is in docs/invites.md and is the
// same on iPhone and Android. Everything private is after the #, which browsers never send to a server.
import { bytesToHex, hexToBytes } from '@noble/hashes/utils'
import { npubOf, pubkeyFrom } from './nostr'
import { PRIVATE_SERVERS, sha256, uploadPrivateNote } from './blossom'
import { loadVoiceNote, type FileRef } from './private'
import { load, save } from './storage'
import { signAs } from '../state/auth'

/** How long a link keeps working for the person who made it. */
export const INVITE_DAYS = 7
const GROUP = 1, NOTE = 2

export interface Invite {
  /** Who made it (hex). */
  from: string
  /** 8 random bytes as hex: answers name it. */
  id: string
  group?: { id: string; name: string }
  note?: { sha256: string; key: string; nonce: string; duration: number; origin: string }
}

export const inviteURL = (inv: Invite) => `https://minipod.net/i/${npubOf(inv.from)}#${encodeSecret(inv)}`

// MARK: The secret

const b64url = (bytes: Uint8Array) => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
function fromB64url(text: string): Uint8Array {
  const plain = text.replace(/-/g, '+').replace(/_/g, '/')
  const bin = atob(plain + '='.repeat((4 - (plain.length % 4)) % 4))
  return Uint8Array.from(bin, c => c.charCodeAt(0))
}
const uuidBytes = (id: string) => hexToBytes(id.replace(/-/g, ''))
const uuidText = (b: Uint8Array) => { const h = bytesToHex(b); return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}` }
function shortText(text: string, max: number): Uint8Array {
  let bytes = new TextEncoder().encode(text)
  // Cut on a whole character, never inside one.
  while (bytes.length > max) { text = [...text].slice(0, -1).join(''); bytes = new TextEncoder().encode(text) }
  return bytes
}

export function encodeSecret(inv: Invite): string {
  const parts: number[] = [1, ...hexToBytes(inv.id), (inv.group ? GROUP : 0) | (inv.note ? NOTE : 0)]
  if (inv.group) {
    const name = shortText(inv.group.name, 60)
    parts.push(...uuidBytes(inv.group.id), name.length, ...name)
  }
  if (inv.note) {
    const n = inv.note, origin = shortText(n.origin, 120)
    const d = Math.max(0, Math.min(65535, Math.round(n.duration)))
    parts.push(...hexToBytes(n.sha256), ...hexToBytes(n.key), ...hexToBytes(n.nonce), d >> 8, d & 255, origin.length, ...origin)
  }
  return b64url(Uint8Array.from(parts))
}

/** Reads a minipod.net/i/… link (or minipod://i/…). Null if it isn't one or is broken. */
export function parseInvite(link: string): Invite | null {
  try {
    const url = new URL(link.trim())
    const path = url.protocol === 'minipod:' ? `/${url.host}${url.pathname}` : url.pathname
    // minipod.net, or the site this page is on (a copy of MiniPod run elsewhere, or while testing).
    const here = typeof location !== 'undefined' && url.host === location.host
    if (url.protocol !== 'minipod:' && !here && !/^(www\.)?minipod\.net$/i.test(url.host)) return null
    const m = /^\/i\/([^/]+)\/?$/.exec(path)
    const from = m ? pubkeyFrom(decodeURIComponent(m[1])) : null
    if (!from || !url.hash) return null
    const b = fromB64url(url.hash.slice(1))
    let at = 0
    const take = (n: number) => { if (at + n > b.length) throw new Error('short'); const out = b.slice(at, at + n); at += n; return out }
    if (take(1)[0] !== 1) return null
    const inv: Invite = { from, id: bytesToHex(take(8)) }
    const flags = take(1)[0]
    if (flags & GROUP) {
      const id = uuidText(take(16))
      inv.group = { id, name: new TextDecoder().decode(take(take(1)[0])).trim() || 'Group' }
    }
    if (flags & NOTE) {
      const sha = bytesToHex(take(32)), key = bytesToHex(take(32)), nonce = bytesToHex(take(12))
      const [hi, lo] = take(2)
      const origin = new TextDecoder().decode(take(take(1)[0]))
      // Only a plain https server; anything else, and the note is left out.
      if (/^https:\/\/[a-z0-9.-]+(:\d+)?$/i.test(origin)) inv.note = { sha256: sha, key, nonce, duration: hi * 256 + lo, origin }
    }
    return inv
  } catch { return null }
}

// MARK: Making one

/** An invite made here. Its note is kept so it can join the chat once the person answers. */
interface Made { id: string; group?: string; createdAt: number; off?: boolean; note?: Invite['note']
  /** The group id the link carries: made for the link, so it says nothing about the group itself and
   *  stays the same when the group moves to Marmot. */
  ref?: string }
const madeKey = (me: string) => `mp.invites.${me}`
const made = (me: string) => load<Made[]>(madeKey(me), [])

/** Makes an invite (uploading the note, scrambled, if there is one) and remembers it on this device. */
export async function makeInvite(me: string, opts: { group?: { id: string; name: string }; note?: { blob: Blob; duration: number } }): Promise<Invite> {
  const inv: Invite = { from: me, id: bytesToHex(crypto.getRandomValues(new Uint8Array(8))) }
  if (opts.group) inv.group = { id: crypto.randomUUID().toLowerCase(), name: opts.group.name }
  if (opts.note) {
    const key = crypto.getRandomValues(new Uint8Array(32)), nonce = crypto.getRandomValues(new Uint8Array(12))
    const aes = await crypto.subtle.importKey('raw', key as BufferSource, 'AES-GCM', false, ['encrypt'])
    const data = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce as BufferSource }, aes, new Uint8Array(await opts.note.blob.arrayBuffer()) as BufferSource))
    const urls = await uploadPrivateNote(new Blob([data], { type: 'application/octet-stream' }), signAs(me)).catch(() => [])
    if (!urls.length) throw new Error("The voice note couldn't be uploaded. Check your connection and try again.")
    inv.note = { sha256: await sha256(data.buffer as ArrayBuffer), key: bytesToHex(key), nonce: bytesToHex(nonce), duration: opts.note.duration, origin: new URL(urls[0]).origin }
  }
  save(madeKey(me), [...made(me).filter(x => Date.now() / 1000 - x.createdAt < INVITE_DAYS * 86400 * 4), { id: inv.id, group: opts.group?.id, ref: inv.group?.id, createdAt: Math.floor(Date.now() / 1000), note: inv.note }])
  return inv
}

/** One this device made, still within its 7 days and not switched off. */
export function ownInvite(me: string, id: string): Made | undefined {
  const m = made(me).find(x => x.id === id)
  return m && !m.off && Date.now() / 1000 - m.createdAt < INVITE_DAYS * 86400 ? m : undefined
}

/** Links made here for this group and still working. */
export const groupInvites = (me: string, group: string) => made(me).filter(x => x.group === group && !!ownInvite(me, x.id))

/** A group that moved to Marmot keeps its links. */
export function moveGroupInvites(me: string, from: string, to: string) {
  save(madeKey(me), made(me).map(x => (x.group === from ? { ...x, group: to } : x)))
}

/** Stops this group's links: answers to them are then ignored. */
export function stopGroupInvites(me: string, group: string) {
  save(madeKey(me), made(me).map(x => (x.group === group ? { ...x, off: true } : x)))
}

// MARK: Hearing the note

/** Downloads and unscrambles the invite's note. Tries the server in the link, then the usual ones
 *  (files are stored under their fingerprint, so any of them may have it). */
export function inviteFile(n: NonNullable<Invite['note']>): FileRef {
  const servers = [n.origin, ...PRIVATE_SERVERS.filter(s => s !== n.origin)]
  return { url: `${servers[0]}/${n.sha256}`, fallbacks: servers.slice(1).map(s => `${s}/${n.sha256}`), key: n.key, nonce: n.nonce, sha256: n.sha256, mime: 'audio/mp4', duration: n.duration || undefined }
}
export async function loadInviteNote(inv: Invite): Promise<Blob> {
  if (!inv.note) throw new Error('This invite has no voice note.')
  return loadVoiceNote(inviteFile(inv.note))
}

// MARK: Waiting for an account

const PENDING = 'mp.pendingInvite'
/** An invite opened before signing in: it opens once there's an account. */
export const keepPendingInvite = (link: string) => save(PENDING, link)
export function takePendingInvite(): Invite | null {
  const link = load<string | null>(PENDING, null)
  if (!link) return null
  save(PENDING, null)
  return parseInvite(link)
}
export function takePendingLink(): string | null {
  const link = load<string | null>(PENDING, null)
  save(PENDING, null)
  return link && parseInvite(link) ? link : null
}
export const peekPendingInvite = () => { const l = load<string | null>(PENDING, null); return l ? parseInvite(l) : null }
