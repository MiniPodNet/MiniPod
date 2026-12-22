// Invites: a voice note or a group, inside a private short link (core/links.ts). The format is in
// docs/invites.md and is the same on iPhone and Android.
import { bytesToHex, hexToBytes } from '@noble/hashes/utils'
import { generateSecretKey } from 'nostr-tools'
import { deletePrivateNote, PRIVATE_SERVERS, sha256, uploadPrivateNote } from './blossom'
import { closePrivateLink, LinkError, makePrivateLink, openPrivateLink, readShortLink, shortURL } from './links'
import { loadVoiceNote, type FileRef } from './private'
import { load, save } from './storage'
import { signAs } from '../state/auth'

/** How long a voice note's link works. A group's link works until it's switched off. */
export const NOTE_DAYS = 7
const GROUP = 1, NOTE = 2

export interface Invite {
  /** Who made it (hex): the link's own signature says so. */
  from: string
  /** 8 random bytes as hex: answers name it. */
  id: string
  group?: { id: string; name: string }
  note?: { sha256: string; key: string; nonce: string; duration: number; origin: string }
}

// MARK: What's inside a link

const uuidBytes = (id: string) => hexToBytes(id.replace(/-/g, ''))
const uuidText = (b: Uint8Array) => { const h = bytesToHex(b); return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}` }
/** Characters that are invisible or turn text around could make a name read as something else. */
export const plainText = (t: string) => t.replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/gu, '').trim()
/** UTF-8, cut on a whole character so it fits. */
function shortText(text: string, max: number): Uint8Array {
  let t = [...text]
  for (;;) {
    const b = new TextEncoder().encode(t.join(''))
    if (b.length <= max) return b
    t = t.slice(0, -1)
  }
}

export function encodeInvite(inv: Invite): Uint8Array {
  const out: number[] = [1, ...hexToBytes(inv.id), (inv.group ? GROUP : 0) | (inv.note ? NOTE : 0)]
  if (inv.group) {
    const name = shortText(inv.group.name, 60)
    out.push(...uuidBytes(inv.group.id), name.length, ...name)
  }
  if (inv.note) {
    const origin = shortText(inv.note.origin, 120), d = Math.max(0, Math.min(65535, Math.round(inv.note.duration)))
    out.push(...hexToBytes(inv.note.sha256), ...hexToBytes(inv.note.key), ...hexToBytes(inv.note.nonce), d >> 8, d & 255, origin.length, ...origin)
  }
  return new Uint8Array(out)
}

export function decodeInvite(from: string, b: Uint8Array): Invite | null {
  try {
    let at = 0
    const take = (n: number) => { if (at + n > b.length) throw new Error('short'); const out = b.slice(at, at + n); at += n; return out }
    if (take(1)[0] !== 1) return null
    const inv: Invite = { from, id: bytesToHex(take(8)) }
    const flags = take(1)[0]
    if (flags & GROUP) {
      const id = uuidText(take(16))
      inv.group = { id, name: plainText(new TextDecoder().decode(take(take(1)[0]))) || 'Group' }
    }
    if (flags & NOTE) {
      const sha = bytesToHex(take(32)), key = bytesToHex(take(32)), nonce = bytesToHex(take(12))
      const [hi, lo] = take(2)
      inv.note = { sha256: sha, key, nonce, duration: hi * 256 + lo, origin: new TextDecoder().decode(take(take(1)[0])) }
    }
    return inv
  } catch { return null }
}

/** Opens a /n/ or /g/ link: fetches the locked part, checks who signed it, unlocks it. Throws LinkError. */
export async function openInviteLink(link: string): Promise<Invite> {
  const short = readShortLink(link)
  if (!short || (short.kind !== 'n' && short.kind !== 'g')) throw new LinkError('broken')
  const { from, contents } = await openPrivateLink(short)
  const inv = decodeInvite(from, contents)
  if (!inv || (short.kind === 'g' ? !inv.group : !inv.note || inv.group)) throw new LinkError('broken')
  return inv
}
export const isInviteLink = (link: string) => { const s = readShortLink(link); return s?.kind === 'n' || s?.kind === 'g' }

// MARK: Making one

/** An invite made here. Its note is kept so it can join the chat once the person answers. */
export interface Made {
  id: string; group?: string; createdAt: number; note?: Invite['note']
  /** The group id the link carries: made for the link, so it says nothing about the group itself and
   *  stays the same when the group moves to Marmot. */
  ref?: string
  url: string; code: string
  /** Closes it on the website. */
  offKey: string
  /** The one-time key its file was stored with: deletes the file if nobody answers. */
  fileKey?: string
  /** Switched off, or answered. */
  off?: boolean
  answered?: boolean
  /** The website (and the file server) have been told. */
  tidied?: boolean
}
const madeKey = (me: string) => `mp.invites.${me}`
const made = (me: string) => load<Made[]>(madeKey(me), []).filter(m => m.code)
const change = (me: string, edit: (m: Made) => Made) => save(madeKey(me), made(me).map(edit))
const over = (m: Made) => !!m.off || (!m.group && Date.now() / 1000 - m.createdAt >= NOTE_DAYS * 86400)

const fresh = () => bytesToHex(crypto.getRandomValues(new Uint8Array(8)))
function remember(me: string, m: Made): Made {
  save(madeKey(me), [...made(me).filter(x => !(over(x) && x.tidied) || Date.now() / 1000 - x.createdAt < 30 * 86400), m])
  return m
}

/** A link that carries this voice note, for one person not on MiniPod yet. */
export async function makeNoteLink(me: string, note: { blob: Blob; duration: number }): Promise<Made> {
  const key = crypto.getRandomValues(new Uint8Array(32)), nonce = crypto.getRandomValues(new Uint8Array(12))
  const aes = await crypto.subtle.importKey('raw', key as BufferSource, 'AES-GCM', false, ['encrypt'])
  const data = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce as BufferSource }, aes, new Uint8Array(await note.blob.arrayBuffer()) as BufferSource))
  const fileKey = generateSecretKey()
  const urls = await uploadPrivateNote(new Blob([data], { type: 'application/octet-stream' }), signAs(me), fileKey).catch(() => [])
  if (!urls.length) throw new Error("The voice note couldn't be uploaded. Check your connection and try again.")
  const inv: Invite = { from: me, id: fresh(), note: { sha256: await sha256(data.buffer as ArrayBuffer), key: bytesToHex(key), nonce: bytesToHex(nonce), duration: note.duration, origin: new URL(urls[0]).origin } }
  try {
    const { link, off } = await makePrivateLink('n', encodeInvite(inv), me, signAs(me))
    return remember(me, { id: inv.id, createdAt: Math.floor(Date.now() / 1000), note: inv.note, url: shortURL(link), code: link.code, offKey: off, fileKey: bytesToHex(fileKey) })
  } catch (e) {
    void deletePrivateNote(inv.note!.sha256, fileKey)
    throw e instanceof LinkError ? new Error("Couldn't make the link. Check your connection and try again.") : e
  }
}

/** The group's link: the one it has, or a new one. */
export async function groupLink(me: string, group: { id: string; name: string }): Promise<Made> {
  const [there] = groupInvites(me, group.id).slice(-1)
  if (there) return there
  const inv: Invite = { from: me, id: fresh(), group: { id: crypto.randomUUID(), name: group.name } }
  const { link, off } = await makePrivateLink('g', encodeInvite(inv), me, signAs(me))
  return remember(me, { id: inv.id, group: group.id, ref: inv.group!.id, createdAt: Math.floor(Date.now() / 1000), url: shortURL(link), code: link.code, offKey: off })
}

/** One this device made and still working. */
export function ownInvite(me: string, id: string): Made | undefined {
  const m = made(me).find(x => x.id === id)
  return m && !over(m) ? m : undefined
}
/** Links made here for this group and still working. */
export const groupInvites = (me: string, group: string) => made(me).filter(x => x.group === group && !over(x))
/** Voice-note links nobody has answered yet, newest first. */
export const waitingNoteLinks = (me: string) => made(me).filter(x => !x.group && !over(x)).sort((a, b) => b.createdAt - a.createdAt)

/** A group that moved to Marmot keeps its links. */
export function moveGroupInvites(me: string, from: string, to: string) {
  change(me, x => (x.group === from ? { ...x, group: to } : x))
}
/** Stops this group's links. Answers to them are ignored from now on, even before the website hears. */
export function stopGroupInvites(me: string, group: string) {
  change(me, x => (x.group === group ? { ...x, off: true } : x))
  void tidyInvites(me)
}
export function stopInvite(me: string, id: string, answered = false) {
  change(me, x => (x.id === id ? { ...x, off: true, answered: answered || x.answered } : x))
  void tidyInvites(me)
}

let tidying = false
/** Closes ended links on the website, and deletes the files of notes nobody answered. Anything that
 *  couldn't be reached is tried again next time. (An answered note stays: both people have it in their chat.) */
export async function tidyInvites(me: string) {
  if (tidying || !me) return
  tidying = true
  try {
    for (;;) {
      const m = made(me).find(x => over(x) && !x.tidied)
      if (!m || !(await closePrivateLink(m.code, m.offKey))) return
      if (m.note && m.fileKey && !m.answered) await deletePrivateNote(m.note.sha256, hexToBytes(m.fileKey))
      change(me, x => (x.id === m.id ? { ...x, tidied: true, fileKey: undefined } : x))
    }
  } finally { tidying = false }
}

// MARK: Hearing the note

/** The invite's note as a file. Only the usual private-note servers are ever asked: a link could name
 *  any address, and just asking there would tell its owner where you are. */
export function inviteFile(n: NonNullable<Invite['note']>): FileRef {
  const servers = [...PRIVATE_SERVERS].sort((a, b) => Number(b === n.origin) - Number(a === n.origin))
  return { url: `${servers[0]}/${n.sha256}`, fallbacks: servers.slice(1).map(s => `${s}/${n.sha256}`), key: n.key, nonce: n.nonce, sha256: n.sha256, mime: 'audio/mp4', duration: n.duration || undefined }
}
export async function loadInviteNote(inv: Invite): Promise<Blob> {
  if (!inv.note) throw new Error('This invite has no voice note.')
  return loadVoiceNote(inviteFile(inv.note))
}

// MARK: Waiting for an account

const PENDING = 'mp.pendingInvite'
interface Pending { link: string; inv?: Invite; at: number }
/** An invite opened before signing in: it opens once there's an account. */
export const keepPendingInvite = (link: string, inv?: Invite) => save(PENDING, { link, inv, at: Date.now() } satisfies Pending)
export function peekPendingInvite(): Pending | null {
  const p = load<Pending | null>(PENDING, null)
  return p && typeof p.link === 'string' && Date.now() - p.at < NOTE_DAYS * 86_400_000 ? p : null
}
export const dropPendingInvite = () => save(PENDING, null)
