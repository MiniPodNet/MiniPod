// Private chats and groups (NIP-17 inside NIP-59 gift wraps). Voice notes are encrypted here with a
// fresh AES-GCM key before upload, so the file server only ever sees scrambled bytes; the key travels
// inside the gift wrap. A room is the sender plus every `p` tag, up to MAX_PARTICIPANTS people. Mirrors iOS
// PrivateMessageService.swift / NIP17.swift / NIP59.swift and Android PrivateMessageService.kt.
import { finalizeEvent, generateSecretKey, getEventHash, nip44, verifyEvent } from 'nostr-tools'
import { Relay } from 'nostr-tools/relay'
import { bytesToHex, hexToBytes } from '@noble/hashes/utils'
import { isAllowedRelay, now, publicHttps, type NostrEvent } from './nostr'
import { pool } from './relays'
import { deletePrivateNote, uploadPrivateNote } from './blossom'
import { bolt11AmountMsats } from '@/utils/bolt11'
import { decrypt44, encrypt44, me, sign, signAs } from '../state/auth'
import { SignerAway } from './nip46'
import { noteSent } from './push'

export const CHAT_KIND = 14
export const FILE_KIND = 15
export const SEAL_KIND = 13
export const WRAP_KIND = 1059
export const INBOX_KIND = 10050
/** A quiet limit on group size, never shown as a number: past it people see "This group is full". */
export const MAX_PARTICIPANTS = 50
export const GROUP_FULL = 'This group is full.'
/** MiniPod's own tag inside the encrypted note: keeps a group one chat across member changes. */
export const GROUP_TAG = 'minipod-group'
/** MiniPod's tag on a zap inside a chat: a kind 14 note ("⚡ Zapped 100 sats") with the amount and
 *  the paid invoice. MiniPod shows it on the note it points to; other apps show the text. */
export const ZAP_TAG = 'minipod-zap'
/** MiniPod's tag on a clip for Friends: one id shared by every friend's copy. Each friend gets their
 *  own note addressed only to them, so nobody sees who else got it. Other apps show it as a normal
 *  private voice note. In the sender's own copy a second value counts the friends. */
export const CLIP_TAG = 'minipod-clip'
/** In your own copy of a clip for Friends or only you: the one-time key its file was stored with, which can delete it. */
export const FILE_KEY_TAG = 'minipod-file-key'
/** Deletes your own clip, by its clip id, on every device of yours (sealed like the rest). */
export const DELETE_KIND = 5
/** On an answer, heart or zap: the Friends clip it's about. The sender's copy of the clip has another
 *  note id than the friend's, so the `e` tag alone would point to nothing there. */
export const ABOUT_CLIP_TAG = 'minipod-about-clip'
/** On an earlier note re-sent to someone added to a group: who first recorded it. */
export const SHARED_FROM_TAG = 'minipod-shared-from'
/** On the group notice that earlier notes were shared: how many. */
export const SHARED_NOTES_TAG = 'minipod-shared-notes'
/** An answer to an invite link (docs/invites.md): the invite's id, and for a group, which group. */
export const INVITE_TAG = 'minipod-invite'
export const JOIN_TAG = 'minipod-join'
/** "I just joined MiniPod from your link": an empty message, shown as a card, never as a chat. */
export const JOINED_TAG = 'minipod-joined'
export const REACTION_KIND = 7
export const DEFAULT_INBOX = ['wss://relay.primal.net', 'wss://relay.damus.io', 'wss://nos.lol']
// Defaults published before. (auth.nostr1.com closed for good in December 2026.)
const OLD_DEFAULT_INBOXES = [
  ['wss://relay.damus.io', 'wss://nos.lol', 'wss://relay.0xchat.com'],
  ['wss://auth.nostr1.com', 'wss://relay.damus.io', 'wss://nos.lol'],
]

export interface Rumor { id: string; pubkey: string; created_at: number; kind: number; tags: string[][]; content: string }

/** A heart (or "-" to take it back) on a note, sent inside the same room. */
export interface Reaction { id: string; sender: string; target: string; content: string; createdAt: number }
/** A zap inside a chat: who paid, how much, on which note. */
export interface ChatZap { id: string; sender: string; target: string; sats: number }

/** `fallbacks`: where else the same encrypted file is stored (NIP-17 `fallback` tags). */
export interface FileRef { url: string; fallbacks?: string[]; mime?: string; key: string; nonce: string; sha256?: string; duration?: number
  /** Marmot notes: which of the message's files is the audio (Marmot keeps its own keys). */
  attachment?: number }

export interface Message {
  id: string
  sender: string
  /** Everyone in the room, the sender included. */
  participants: string[]
  createdAt: number
  text?: string
  file?: FileRef
  subject?: string
  replyTo?: string
  groupId?: string
  /** Set when the note is a clip for Friends, with its title and (own copy only) how many got it. */
  clipId?: string
  title?: string
  friendCount?: number
  /** Your own copy of a clip: the key its file was stored with, which can delete it. */
  fileKey?: string
  /** The Friends clip this note answers. */
  aboutClip?: string
  /** A note shared again with people added to a group: who first said it. */
  sharedFrom?: string
  /** A group notice that earlier notes were shared with people just added: how many. */
  sharedNotes?: number
  /** Came, or went, by Marmot rather than NIP-17. */
  via?: 'marmot'
  /** Answers an invite link: its id (16 hex). With `join`, it asks to join that group. */
  invite?: string
  join?: string
  joined?: boolean
  /** The voice note an invite link carried: kept only here, never sent, so it can't be hearted. */
  fromInvite?: boolean
}

/** What hearts and zaps are counted under: the same for the sender and every friend. */
export const reactionKey = (m: Message) => m.clipId ?? m.id

const values = (tags: string[][], name: string) => tags.filter(t => t.length > 1 && t[0] === name).map(t => t[1])
const value = (tags: string[][], name: string) => values(tags, name)[0]
export const roomKey = (m: Message) => [...m.participants].sort().join(',')

function makeRumor(pubkey: string, kind: number, tags: string[][], content: string, created_at = now()): Rumor {
  const base = { pubkey, kind, tags, content, created_at }
  return { ...base, id: getEventHash(base) }
}

/** Only a note to one person (or the sender's own copy) can be a Friends clip. */
function clipIdOf(r: Rumor): string | undefined {
  const id = value(r.tags, CLIP_TAG)
  return id && id.length <= 64 && !value(r.tags, GROUP_TAG) && values(r.tags, 'p').length <= 1 ? id : undefined
}

export function parse(r: Rumor): Message | null {
  const participants = [...new Set([...values(r.tags, 'p'), r.pubkey])]
  // Only between two people: an invite answer goes to the one who made the link.
  const invite = participants.length === 2 && /^[0-9a-f]{16}$/.test(value(r.tags, INVITE_TAG) ?? '') ? value(r.tags, INVITE_TAG) : undefined
  const join = invite && /^[0-9a-f-]{36}$/.test(value(r.tags, JOIN_TAG) ?? '') ? value(r.tags, JOIN_TAG) : undefined
  const joined = participants.length === 2 && !join && r.kind === CHAT_KIND && !r.content && value(r.tags, JOINED_TAG) === '1'
  const common = {
    id: r.id, sender: r.pubkey, participants, createdAt: r.created_at,
    subject: value(r.tags, 'subject'), replyTo: r.tags.find(t => t[0] === 'e')?.[1], groupId: value(r.tags, GROUP_TAG),
    ...(invite ? { invite } : {}), ...(join ? { join } : {}), ...(joined ? { joined } : {}),
  }
  if (r.kind === CHAT_KIND) {
    if (value(r.tags, ZAP_TAG) !== undefined) return null
    const shared = Number(value(r.tags, SHARED_NOTES_TAG))
    if (common.groupId && Number.isInteger(shared) && shared >= 0) return { ...common, sharedNotes: shared }
    return { ...common, text: r.content }
  }
  if (r.kind !== FILE_KIND) return null
  const key = value(r.tags, 'decryption-key'), nonce = value(r.tags, 'decryption-nonce')
  if (!key || !nonce || (value(r.tags, 'encryption-algorithm') ?? 'aes-gcm').toLowerCase() !== 'aes-gcm') return null
  const url = publicHttps(r.content)
  if (!url) return null
  const d = Number(value(r.tags, 'duration'))
  const clipId = clipIdOf(r), count = Number(r.tags.find(t => t[0] === CLIP_TAG && t.length > 2)?.[2])
  const clip = { clipId, title: value(r.tags, 'title')?.slice(0, 200), friendCount: clipId && Number.isInteger(count) ? count : undefined, aboutClip: value(r.tags, ABOUT_CLIP_TAG) }
  const fileKey = clip.friendCount !== undefined && /^[0-9a-f]{64}$/.test(value(r.tags, FILE_KEY_TAG) ?? '') ? { fileKey: value(r.tags, FILE_KEY_TAG) } : {}
  // Only inside a group, and never the sender themself (the phone apps share earlier notes this way).
  const from = value(r.tags, SHARED_FROM_TAG)
  const sharedFrom = common.groupId && from && /^[0-9a-f]{64}$/.test(from) && from !== r.pubkey ? from : undefined
  return { ...common, ...clip, ...fileKey, sharedFrom, file: { url, fallbacks: values(r.tags, 'fallback').slice(0, 4).map(u => publicHttps(u)).filter((u): u is string => !!u), mime: value(r.tags, 'file-type'), key, nonce, sha256: value(r.tags, 'x'), duration: Number.isFinite(d) && d > 0 ? d : undefined } }
}

/** You deleted one of your clips: the note every device of yours reads. */
export interface Deletion { sender: string; clipId: string }
export function parseDeletion(r: Rumor): Deletion | null {
  const clipId = r.kind === DELETE_KIND ? clipIdOf(r) : undefined
  return clipId ? { sender: r.pubkey, clipId } : null
}

const lastE = (tags: string[][]) => [...tags].reverse().find(t => t.length > 1 && t[0] === 'e')?.[1]

export function parseReaction(r: Rumor): Reaction | null {
  const target = value(r.tags, ABOUT_CLIP_TAG) ?? lastE(r.tags)
  return r.kind === REACTION_KIND && target ? { id: r.id, sender: r.pubkey, target, content: r.content, createdAt: r.created_at } : null
}

/** The amount must match the invoice it carries, so a wrong tag can't show another number. */
export function parseZap(r: Rumor): ChatZap | null {
  const sats = Number(value(r.tags, ZAP_TAG)), target = lastE(r.tags), invoice = value(r.tags, 'bolt11')
  if (r.kind !== CHAT_KIND || !Number.isInteger(sats) || sats <= 0 || !target) return null
  if (invoice && bolt11AmountMsats(invoice) !== sats * 1000) return null
  return { id: r.id, sender: r.pubkey, target: value(r.tags, ABOUT_CLIP_TAG) ?? target, sats }
}

// MARK: Gift wrap (NIP-59)

/** Seals and wraps carry a random time up to two days back, so relays can't line copies up by time. */
const blurred = () => now() - Math.floor(Math.random() * (2 * 24 * 60 * 60))

async function giftWrap(rumor: Rumor, recipient: string): Promise<NostrEvent> {
  // Only the note's author may seal it: both steps refuse if another account is in use by then.
  const sealed = await encrypt44(recipient, JSON.stringify(rumor), rumor.pubkey)
  const seal = await sign({ kind: SEAL_KIND, created_at: blurred(), tags: [], content: sealed, as: rumor.pubkey })
  const throwaway = generateSecretKey()
  const content = nip44.encrypt(JSON.stringify(seal), nip44.getConversationKey(throwaway, recipient))
  return finalizeEvent({ kind: WRAP_KIND, created_at: blurred(), tags: [['p', recipient]], content }, throwaway) as NostrEvent
}

/** Opens a wrap addressed to the user; the rumor's author must be the one who signed the seal. */
async function unwrap(wrap: NostrEvent): Promise<Rumor | null> {
  try {
    if (wrap.kind !== WRAP_KIND || !verifyEvent(wrap as never)) return null
    const seal = JSON.parse(await decrypt44(wrap.pubkey, wrap.content)) as NostrEvent
    if (seal.kind !== SEAL_KIND || !verifyEvent(seal as never)) return null
    const r = JSON.parse(await decrypt44(seal.pubkey, seal.content)) as Rumor
    if (r.pubkey !== seal.pubkey || !Array.isArray(r.tags) || typeof r.kind !== 'number') return null
    const id = getEventHash({ pubkey: r.pubkey, kind: r.kind, tags: r.tags, content: r.content ?? '', created_at: r.created_at })
    // A clock a little ahead is fine. A later date would pin the note to the top, so it gets the wrap's
    // time instead. (The note's own id still comes from the date it was written with.)
    const created_at = r.created_at > now() + 900 ? Math.min(wrap.created_at, now()) : r.created_at
    return { ...r, created_at, content: r.content ?? '', id }
  } catch (e) {
    // A signer that didn't answer isn't "not for us": the caller stops asking and tries later.
    if (e instanceof SignerAway) throw e
    return null
  }
}

// MARK: Relays

/** For reading the user's own inbox, where the relay has to know whose it is. */
const authSigner = (t: { kind: number; created_at: number; tags: string[][]; content: string }) => sign(t) as never

async function connect(url: string): Promise<Relay | null> {
  try {
    const relay = await Promise.race([Relay.connect(url), new Promise<never>((_, no) => setTimeout(() => no(new Error('timeout')), 6000))])
    return relay
  } catch { return null }
}

/** Reads from given relays, signing in (NIP-42) where the relay asks, as inbox relays often do.
 *  `onAnswer` gets each relay's events as it finishes, so a slow relay doesn't hold up the others.
 *  Returns false when no relay answered: "couldn't check", not "nothing there". */
async function queryRelays(relays: string[], filter: Record<string, unknown>, onAnswer: (found: NostrEvent[]) => void, timeout = 8000): Promise<boolean> {
  let answered = false
  await Promise.all(relays.filter(isAllowedRelay).map(async url => {
    const relay = await connect(url)
    if (!relay) return
    const found = new Map<string, NostrEvent>()
    const once = () => new Promise<boolean>(resolve => {
      let closedForAuth = false
      const sub = relay.subscribe([filter as never], {
        onevent: e => { found.set(e.id, e as NostrEvent) },
        oneose: () => { answered = true; sub.close(); resolve(false) },
        onclose: reason => { closedForAuth = /auth-required/.test(reason ?? ''); resolve(closedForAuth) },
      })
      setTimeout(() => { sub.close(); resolve(false) }, timeout)
    })
    try {
      if (await once()) { await relay.auth(authSigner); await once() }
    } catch { /* one relay is not the whole inbox */ }
    relay.close()
    if (found.size) { answered = true; onAnswer([...found.values()]) }
  }))
  return answered
}

/** Delivers a note. A relay that asks for a login gets a throwaway key: signing in as the user would
 *  tell it who sent the note, which the gift wrap is there to hide. */
async function publishTo(relays: string[], event: NostrEvent): Promise<boolean> {
  const throwaway = generateSecretKey()
  const nobody = async (t: { kind: number; created_at: number; tags: string[][]; content: string }) => finalizeEvent(t, throwaway)
  const results = await Promise.all(relays.filter(isAllowedRelay).map(async url => {
    const relay = await connect(url)
    if (!relay) return false
    try {
      await relay.publish(event as never)
      return true
    } catch (e) {
      if (!/auth-required/.test(String(e))) return false
      try { await relay.auth(nobody as never); await relay.publish(event as never); return true } catch { return false }
    } finally { relay.close() }
  }))
  return results.some(Boolean)
}

const inboxCache = new Map<string, { relays: string[]; at: number }>()

export async function inboxRelays(pubkey: string, refresh = false): Promise<string[]> {
  const cached = inboxCache.get(pubkey)
  if (!refresh && cached && now() - cached.at < 30 * 60) return cached.relays
  const events = await pool.query([{ authors: [pubkey], kinds: [INBOX_KIND], limit: 3 }], { timeout: 6000, quorum: 0.6 })
  const newest = events.filter(e => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at)[0]
  const relays = newest ? [...new Set(values(newest.tags, 'relay').map(r => r.trim()).filter(r => r.startsWith('wss://')))] : []
  inboxCache.set(pubkey, { relays, at: now() })
  return relays
}

/** An inbox list plus MiniPod's default inbox relays. Lists made by other apps often name relays that no
 *  longer exist, and some internet providers block single relays; without the extra ones a note could be
 *  "sent" and never be found. */
const withDefaults = (inbox: string[]) => [...new Set([...inbox.slice(0, 8), ...DEFAULT_INBOX].map(r => r.replace(/\/+$/, '')))]

/** Their inbox when they have one; otherwise their read relays plus MiniPod's default inbox. */
async function deliveryRelays(pubkey: string): Promise<string[]> {
  const inbox = await inboxRelays(pubkey)
  if (inbox.length) return withDefaults(inbox)
  const lists = await pool.query([{ authors: [pubkey], kinds: [10002], limit: 3 }], { timeout: 6000, quorum: 0.6 })
  const newest = lists.filter(e => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at)[0]
  const read = (newest?.tags ?? []).filter(t => t[0] === 'r' && t[1]?.startsWith('wss://') && (t.length === 2 || t[2] === 'read')).map(t => t[1])
  return [...new Set([...read.slice(0, 4), ...DEFAULT_INBOX])]
}

/** The user's own inbox; publishes the default list first if they have none. */
export async function ownInbox(): Promise<string[]> {
  const mine = me()
  const existing = await inboxRelays(mine)
  const isOld = OLD_DEFAULT_INBOXES.some(old => existing.length === old.length && existing.every(r => old.includes(r)))
  if (existing.length && !isOld) return withDefaults(existing)
  if (me() !== mine) return DEFAULT_INBOX // another account took over; its own list is left alone
  try {
    const event = await sign({ kind: INBOX_KIND, tags: DEFAULT_INBOX.map(r => ['relay', r]), content: '', as: mine })
    if (await pool.publish(event)) inboxCache.set(mine, { relays: DEFAULT_INBOX, at: now() })
  } catch { /* still read the defaults */ }
  return DEFAULT_INBOX
}

// MARK: Reading

/** Everything in the user's inbox, opened and checked: notes, hearts and zaps. Wraps are back-dated,
 *  so the search starts two days early. `arrived` gets the notes of each relay as it answers. Null when no
 *  relay answered, so the caller asks for the same period again. */
export interface Inbox { messages: Message[]; reactions: Reaction[]; zaps: ChatZap[]; deletions: Deletion[] }
/** Wraps already opened on this page. Each check gets the last two days again; opening them again costs
 *  battery, and with a signer app two requests each. */
const openedWraps = new Map<string, Rumor>()
export async function fetchMessages(since: number | undefined, arrived: (soFar: Inbox) => void): Promise<Inbox | null> {
  const mine = me()
  const relays = await ownInbox()
  const filter: Record<string, unknown> = { kinds: [WRAP_KIND], '#p': [mine], limit: 500 }
  if (since) filter.since = since - 2 * 24 * 60 * 60
  const out = new Map<string, Message>(), reactions = new Map<string, Reaction>(), zaps = new Map<string, ChatZap>(), deletions = new Map<string, Deletion>()
  const soFar = (): Inbox => ({ messages: [...out.values()], reactions: [...reactions.values()].sort((a, b) => a.createdAt - b.createdAt), zaps: [...zaps.values()], deletions: [...deletions.values()] })
  const opened = new Set<string>() // wraps, so each is decrypted once
  let noAnswer = 0 // requests in a row a signer app left unanswered
  let unopened = 0 // notes the signer didn't open: the check isn't complete until it has
  const open = async (wrap: NostrEvent) => {
    if (opened.has(wrap.id) || !wrap.tags.some(t => t[0] === 'p' && t[1] === mine)) return
    const known = openedWraps.get(mine + wrap.id)
    // After two in a row, asking for every other note would only wait as long each time.
    if (!known && noAnswer >= 2) { unopened++; return }
    let rumor: Rumor | null | undefined = known
    if (!known) {
      try { rumor = await unwrap(wrap); noAnswer = 0 } catch { noAnswer++; unopened++; return }
    }
    opened.add(wrap.id)
    if (rumor && me() === mine) openedWraps.set(mine + wrap.id, rumor)
    if (!rumor || (rumor.pubkey !== mine && !values(rumor.tags, 'p').includes(mine))) return
    const m = parse(rumor)
    if (m) out.set(m.id, m)
    const reaction = parseReaction(rumor)
    if (reaction) reactions.set(reaction.id, reaction)
    const zap = parseZap(rumor)
    if (zap) zaps.set(zap.id, zap)
    const deletion = parseDeletion(rumor)
    if (deletion) deletions.set(deletion.sender + deletion.clipId, deletion)
  }
  // One at a time: a signer app may have to open each one.
  let work = Promise.resolve()
  const answered = await queryRelays(relays, filter, wraps => {
    work = work.then(async () => { for (const wrap of wraps) await open(wrap); arrived(soFar()) })
  })
  await work
  // Null when the signer left any note unopened too: the same period is asked for again.
  return answered && unopened === 0 ? soFar() : null
}

// MARK: Voice note files (AES-256-GCM, 12-byte nonce, tag appended)

async function aesKey(raw: Uint8Array, use: KeyUsage) {
  return crypto.subtle.importKey('raw', raw as BufferSource, 'AES-GCM', false, [use])
}
const sha256Hex = async (data: ArrayBuffer | Uint8Array) => bytesToHex(new Uint8Array(await crypto.subtle.digest('SHA-256', data as BufferSource)))

/** Downloads and decrypts a voice note. Only on play: fetching shows the file server the user's address. */
export async function loadVoiceNote(file: FileRef): Promise<Blob> {
  let last: unknown
  for (const url of [file.url, ...(file.fallbacks ?? [])]) {
    try { return await loadFrom(url, file) } catch (e) { last = e }
  }
  throw last
}

/** The apps record and import up to 100 MB. A server (or a stranger's link) that sends more is cut off. */
const LARGEST_NOTE = 101 * 1024 * 1024
async function bytesUpTo(response: Response, limit: number): Promise<Uint8Array> {
  const tooBig = () => new Error('The voice note is too big')
  if (Number(response.headers.get('content-length') ?? 0) > limit) throw tooBig()
  const reader = response.body?.getReader()
  if (!reader) return new Uint8Array(await response.arrayBuffer())
  // Written straight into one buffer when the size is known, so a large note isn't held twice.
  // (Not when it came compressed: the length is then the compressed one.)
  const said = response.headers.get('content-encoding') ? 0 : Number(response.headers.get('content-length') ?? 0)
  if (said > 0) {
    const out = new Uint8Array(said)
    let at = 0
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      if (at + value.length > said) { void reader.cancel(); throw new Error("The voice note couldn't be downloaded") }
      out.set(value, at)
      at += value.length
    }
    return at === said ? out : out.subarray(0, at)
  }
  const parts: Uint8Array[] = []
  let total = 0
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    total += value.length
    if (total > limit) { void reader.cancel(); throw tooBig() }
    parts.push(value)
  }
  const out = new Uint8Array(total)
  let at = 0
  for (const p of parts.splice(0)) { out.set(p, at); at += p.length }
  return out
}

async function loadFrom(url: string, file: FileRef): Promise<Blob> {
  // AES-256-GCM as the apps send it: a 32-byte key and a 12-byte nonce, nothing else.
  if (!/^[0-9a-f]{64}$/i.test(file.key) || !/^[0-9a-f]{24}$/i.test(file.nonce)) throw new Error('The voice note could not be decrypted')
  // Redirects are refused: a browser can't check where one leads before going there, so a server
  // could send it anywhere (the other copy is tried instead).
  const response = await fetch(url, { signal: AbortSignal.timeout(20_000), redirect: 'error', credentials: 'omit', referrerPolicy: 'no-referrer' })
  if (!response.ok) throw new Error("The voice note couldn't be downloaded")
  const data = await bytesUpTo(response, LARGEST_NOTE)
  if (file.sha256 && (await sha256Hex(data)) !== file.sha256.toLowerCase()) throw new Error("The downloaded voice note doesn't match the message")
  try {
    const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: hexToBytes(file.nonce) as BufferSource }, await aesKey(hexToBytes(file.key), 'decrypt'), data as BufferSource)
    return new Blob([plain], { type: file.mime || 'audio/mp4' })
  } catch { throw new Error('The voice note could not be decrypted') }
}

// MARK: Sending

export class SendError extends Error {}

/** Encrypts, then uploads. The servers only ever see scrambled bytes. */
async function encryptAndUpload(audio: Blob, duration: number, mine: string, fileKey?: Uint8Array): Promise<{ url: string; tags: string[][] }> {
  const plain = new Uint8Array(await audio.arrayBuffer())
  const key = crypto.getRandomValues(new Uint8Array(32)), nonce = crypto.getRandomValues(new Uint8Array(12))
  const data = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce as BufferSource }, await aesKey(key, 'encrypt'), plain as BufferSource))
  const urls = await uploadPrivateNote(new Blob([data], { type: 'application/octet-stream' }), signAs(mine), fileKey).catch(() => [])
  if (!urls.length) throw new SendError("The voice note couldn't be uploaded. Check your connection and try again.")
  return { url: urls[0], tags: [
    ['file-type', (audio.type || 'audio/mp4').split(';')[0]], ['encryption-algorithm', 'aes-gcm'],
    ['decryption-key', bytesToHex(key)], ['decryption-nonce', bytesToHex(nonce)],
    ['x', await sha256Hex(data)], ['ox', await sha256Hex(plain)], ['size', String(data.length)],
    ['duration', String(Math.max(1, Math.round(duration)))],
    ...urls.slice(1).map(u => ['fallback', u]),
  ] }
}

/**
 * Encrypts the audio here, uploads it, and sends one gift-wrapped copy to each person's inbox plus
 * one to the user's own. Checks everyone can receive before uploading anything.
 */
export async function sendVoiceNote(audio: Blob, duration: number, recipients: string[],
  opts: { subject?: string; groupId?: string; replyTo?: string; aboutClip?: string; invite?: string } = {}): Promise<Message> {
  const mine = me()
  const others = [...new Set(recipients)].filter(p => p !== mine)
  if (!others.length) throw new SendError('Choose someone to send the note to.')
  if (others.length + 1 > MAX_PARTICIPANTS) throw new SendError(GROUP_FULL)
  const inboxes = new Map(await Promise.all(others.map(async p => [p, await deliveryRelays(p)] as const)))
  const mineInbox = await ownInbox()

  if (me() !== mine) throw new SendError('The account changed, so nothing was sent.')
  const file = await encryptAndUpload(audio, duration, mine)
  if (me() !== mine) throw new SendError('The account changed, so nothing was sent.')
  const tags = [
    ...others.map(p => ['p', p]), ...file.tags,
    ...(opts.subject ? [['subject', opts.subject]] : []),
    ...(opts.groupId ? [[GROUP_TAG, opts.groupId]] : []),
    ...(opts.replyTo ? [['e', opts.replyTo, '']] : []),
    ...(opts.aboutClip ? [[ABOUT_CLIP_TAG, opts.aboutClip]] : []),
    ...(opts.invite && others.length === 1 ? [[INVITE_TAG, opts.invite]] : []),
  ]
  const rumor = makeRumor(mine, FILE_KIND, tags, file.url)
  const results = await Promise.all([...others, mine].map(async person => {
    try {
      const wrap = await giftWrap(rumor, person)
      if (person === mine) noteSent()
      return [person, await publishTo(person === mine ? mineInbox : inboxes.get(person) ?? [], wrap)] as const
    }
    catch { return [person, false] as const }
  }))
  const failed = results.filter(([p, ok]) => !ok && p !== mine)
  if (failed.length) throw new SendError(failed.length === 1 ? "The note didn't reach this person. Try again." : `The note didn't reach ${failed.length} people. Try again.`)
  return parse(rumor)!
}

// MARK: Clips for Friends

/** A clip on its way to Friends. Kept until everyone has it, so trying again sends only to the people
 *  it missed and nobody gets it twice. */
export class FriendsClip {
  id = crypto.randomUUID().toLowerCase()
  createdAt = now()
  delivered = new Set<string>()
  file?: { url: string; tags: string[][]; fileKey: string }
  /** `onlyMe`: nobody else gets it, whatever the friends list says. */
  constructor(public title: string, public audio: Blob, public duration: number, public sender: string, public friends: string[], readonly onlyMe = false) {}
  get waiting() { return this.friends.filter(p => !this.delivered.has(p)) }
  /** Someone taken off the list before they got the clip no longer gets it. */
  keepOnly(people: string[]) { this.friends = this.friends.filter(p => this.delivered.has(p) || people.includes(p)) }
}

/** Sends a clip to Friends as separate private notes, a few people at a time, then keeps one copy for
 *  the user. Returns that copy; `clip.waiting` holds anyone it didn't reach. */
export async function sendToFriends(clip: FriendsClip, progress: (sent: number) => void): Promise<Message> {
  const mine = me()
  if (clip.onlyMe || mine !== clip.sender || !clip.friends.length) throw new SendError('Choose someone to send the clip to.')
  const rumor = await clipRumors(clip)
  const waiting = clip.waiting
  for (let i = 0; i < waiting.length; i += 4) {
    await Promise.all(waiting.slice(i, i + 4).map(async person => {
      try {
        const relays = await deliveryRelays(person)
        if (await publishTo(relays, await giftWrap(rumor(person, [CLIP_TAG, clip.id]), person))) clip.delivered.add(person)
      } catch { /* they stay on the waiting list */ }
    }))
    progress(clip.delivered.size)
  }
  if (!clip.delivered.size) throw new SendError("It didn't reach anyone. Check your connection and try again.")
  const own = rumor(mine, [CLIP_TAG, clip.id, String(clip.delivered.size)])
  try {
    const wrap = await giftWrap(own, mine)
    noteSent()
    await publishTo(await ownInbox(), wrap)
  } catch { /* friends have it; only this account's other devices miss it */ }
  return parse(own)!
}

/** Encrypts and uploads the clip once, then makes the private note for one person. */
async function clipRumors(clip: FriendsClip) {
  // The key the file is stored with goes only in your own sealed copy, so any device of yours can
  // delete the file. Friends are never given it.
  if (!clip.file) {
    const fileKey = generateSecretKey()
    clip.file = { ...await encryptAndUpload(clip.audio, clip.duration, clip.sender, fileKey), fileKey: bytesToHex(fileKey) }
  }
  const file = clip.file
  return (person: string, tag: string[]) =>
    makeRumor(clip.sender, FILE_KIND, [['p', person], ...file.tags, tag, ...(clip.title ? [['title', clip.title]] : []), ...(person === clip.sender ? [[FILE_KEY_TAG, file.fileKey]] : [])], file.url, clip.createdAt)
}

/** Keeps a clip for this account alone: the same copy as above, with no friends counted. It's the only
 *  copy, so unlike there it must be stored before this says so. */
export async function keepForMe(clip: FriendsClip): Promise<Message> {
  const mine = me()
  if (!clip.onlyMe || mine !== clip.sender) throw new SendError('The account changed, so nothing was saved.')
  const own = (await clipRumors(clip))(mine, [CLIP_TAG, clip.id, '0'])
  if (me() !== mine) throw new SendError('The account changed, so nothing was saved.')
  const wrap = await giftWrap(own, mine)
  noteSent()
  if (!(await publishTo(await ownInbox(), wrap))) throw new SendError("It couldn't be saved. Check your connection and try again.")
  return parse(own)!
}

/** Deletes your own clip: first a sealed note to yourself, so your other devices drop it too (until a
 *  relay has that, nothing is deleted), then its file. Returns whether every stored copy is gone. */
export async function deleteClip(m: Message): Promise<boolean> {
  const mine = me()
  if (!m.clipId || m.sender !== mine) throw new SendError('The account changed, so nothing was deleted.')
  const wrap = await giftWrap(makeRumor(mine, DELETE_KIND, [['p', mine], ['e', m.id], ['k', String(FILE_KIND)], [CLIP_TAG, m.clipId]], ''), mine)
  noteSent()
  if (!await publishTo(await ownInbox(), wrap)) throw new SendError("It couldn't be deleted. Check your connection and try again.")
  const urls = m.file ? [m.file.url, ...(m.file.fallbacks ?? [])] : []
  if (!m.fileKey || !m.file?.sha256) return false // saved before clips kept this key
  return await deletePrivateNote(m.file.sha256, hexToBytes(m.fileKey), urls).catch(() => 0) >= urls.length
}

// MARK: Sharing earlier group notes

/**
 * Re-sends earlier group notes to people just added, so they can hear what was said before. Each
 * note keeps its time and points at the same scrambled file (nothing is uploaded again), says who
 * first recorded it, and goes only to the new people. Then one notice tells the whole group.
 * Returns the notice. Mirrors iOS PrivateMessageService.shareEarlierNotes.
 */
export async function shareEarlierNotes(notes: Message[], newPeople: string[], members: string[], groupId: string, subject?: string): Promise<Message> {
  const mine = me()
  const everyone = [...new Set([...members, ...newPeople])].filter(p => p !== mine).sort()
  if (everyone.length + 1 > MAX_PARTICIPANTS) throw new SendError(GROUP_FULL)
  const inboxes = new Map(await Promise.all(newPeople.map(async p => [p, await deliveryRelays(p)] as const)))
  let shared = 0
  for (const note of notes) {
    const f = note.file
    if (!f || note.sharedNotes !== undefined) continue
    const tags = [
      ...everyone.map(p => ['p', p]),
      ...(f.mime ? [['file-type', f.mime]] : []),
      ['encryption-algorithm', 'aes-gcm'], ['decryption-key', f.key], ['decryption-nonce', f.nonce],
      ...(f.sha256 ? [['x', f.sha256]] : []),
      ...(f.fallbacks ?? []).map(u => ['fallback', u]),
      ...(f.duration ? [['duration', String(f.duration)]] : []),
      ...(subject ? [['subject', subject]] : []),
      [GROUP_TAG, groupId], [SHARED_FROM_TAG, note.sharedFrom ?? note.sender],
    ]
    const rumor = makeRumor(mine, FILE_KIND, tags, f.url, note.createdAt)
    const reached = await Promise.all(newPeople.map(async person => {
      try { return await publishTo(inboxes.get(person) ?? [], await giftWrap(rumor, person)) } catch { return false }
    }))
    if (reached.some(Boolean)) shared++
    if (me() !== mine) throw new SendError('The account changed, so sharing stopped.')
  }
  if (!shared && notes.length) throw new SendError("The earlier notes didn't reach them. Try again.")
  const notice = makeRumor(mine, CHAT_KIND, [...everyone.map(p => ['p', p]), [GROUP_TAG, groupId], [SHARED_NOTES_TAG, String(shared)], ...(subject ? [['subject', subject]] : [])], '')
  await sendInRoom(notice, everyone)
  return parse(notice)!
}

const aboutClip = (m: Message) => (m.clipId ? [[ABOUT_CLIP_TAG, m.clipId]] : [])

/** Asks the person who made an invite link to add you to their group. */
export async function sendJoinRequest(inviter: string, invite: string, group: string): Promise<Message> {
  const rumor = makeRumor(me(), CHAT_KIND, [['p', inviter], [INVITE_TAG, invite], [JOIN_TAG, group]], '')
  if (!(await sendInRoom(rumor, [inviter]))) throw new SendError("The request didn't reach them. Try again.")
  return parse(rumor)!
}

/** Tells whoever's link brought you that you've joined. Only sent right after making an account. */
export async function sendJoined(inviter: string, invite?: string): Promise<Message | null> {
  const rumor = makeRumor(me(), CHAT_KIND, [['p', inviter], ...(invite ? [[INVITE_TAG, invite]] : []), [JOINED_TAG, '1']], '')
  return (await sendInRoom(rumor, [inviter])) ? parse(rumor) : null
}

/** Sends a small note to everyone in the room, and a copy to the user's own inbox. */
async function sendInRoom(rumor: Rumor, others: string[]): Promise<boolean> {
  const inboxes = new Map(await Promise.all(others.map(async p => [p, await deliveryRelays(p)] as const)))
  const reachable = others.filter(p => inboxes.get(p)?.length)
  if (!reachable.length) return false
  const mine = me(), mineInbox = await ownInbox()
  const results = await Promise.all([...reachable, mine].map(async person => {
    try {
      const wrap = await giftWrap(rumor, person)
      if (person === mine) noteSent()
      return [person, await publishTo(person === mine ? mineInbox : inboxes.get(person) ?? [], wrap)] as const
    }
    catch { return [person, false] as const }
  }))
  return results.some(([p, ok]) => ok && p !== mine)
}

/** A heart on a note (or "-" to take it back): a kind 7 inside the same room, so only its people see it. */
export async function sendReaction(m: Message, content: string): Promise<boolean> {
  const mine = me()
  const others = m.participants.filter(p => p !== mine).sort()
  return sendInRoom(makeRumor(mine, REACTION_KIND, [...others.map(p => ['p', p]), ['e', m.id], ['k', String(FILE_KIND)], ...aboutClip(m)], content), others)
}

/** A zap on a note, told only to the room. The payment went straight from the wallet to the person;
 *  no zap receipt is published, so nobody outside the chat learns who paid whom. */
export async function sendZapNote(m: Message, sats: number, invoice: string, payer: string): Promise<ChatZap | null> {
  // Told as the person who paid, never as an account switched to while the payment went through.
  const mine = payer
  if (me() !== mine) return null
  const others = m.participants.filter(p => p !== mine).sort()
  const tags = [...others.map(p => ['p', p]), ['e', m.id], [ZAP_TAG, String(sats)], ['bolt11', invoice],
    ...(m.groupId ? [[GROUP_TAG, m.groupId]] : []), ...(m.subject ? [['subject', m.subject]] : []), ...aboutClip(m)]
  const rumor = makeRumor(mine, CHAT_KIND, tags, `⚡ Zapped ${sats} sats`)
  return (await sendInRoom(rumor, others)) ? parseZap(rumor) : null
}
