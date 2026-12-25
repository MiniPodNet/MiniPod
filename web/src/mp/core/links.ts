// Short links (docs/invites.md): minipod.net/c/… clip, /p/… person, /n/…#key voice note, /g/…#key group.
// For the private ones the website only keeps a locked copy: the key is after the #, which is never
// sent anywhere. Each is signed by whoever made it, and that's checked here, not only by the website.
import { bytesToHex } from '@noble/hashes/utils'
import { sha256 as hash } from '@noble/hashes/sha256'
import { nip19, verifyEvent } from 'nostr-tools'
import { isHex64, now, npubOf, type NostrEvent } from './nostr'
import { load, save } from './storage'

const SITE = 'https://minipod.net'
const API = '/api/links'
export type LinkKind = 'c' | 'p' | 'n' | 'g'
/** profile: someone's page, shared by anyone (/p/<code>?profile). Without it, a /p/ link is that person's own invite. */
export interface ShortLink { kind: LinkKind; code: string; key?: string; profile?: true }
export interface ClipPointer { id: string; author: string; eventKind: number; relays: string[] }

const text = new TextEncoder()
const shaHex = (t: string) => bytesToHex(hash(text.encode(t)))
export const b64url = (bytes: Uint8Array) => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
export function fromB64url(t: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]*$/.test(t)) throw new Error('not base64url')
  const plain = t.replace(/-/g, '+').replace(/_/g, '/')
  return Uint8Array.from(atob(plain + '='.repeat((4 - (plain.length % 4)) % 4)), c => c.charCodeAt(0))
}

/** Reads a short link. Null if it isn't one. A private link without its key is `key: undefined`. */
export function readShortLink(link: string): ShortLink | null {
  try {
    const url = new URL(link.trim())
    const path = url.protocol === 'minipod:' ? `/${url.host}${url.pathname}` : url.pathname
    // minipod.net, or the site this page is on (a copy of MiniPod run elsewhere, or while testing).
    const here = typeof location !== 'undefined' && url.host === location.host
    if (url.protocol !== 'minipod:' && !here && !/^(www\.)?minipod\.net$/i.test(url.host)) return null
    const m = /^\/([cpng])\/([0-9A-Za-z]{11})(?:\/([A-Za-z0-9_-]{22}))?\/?$/.exec(path)
    if (!m) return null
    const kind = m[1] as LinkKind
    if (kind === 'p' && url.searchParams.has('profile')) return { kind, code: m[2], profile: true }
    if (kind === 'c' || kind === 'p') return { kind, code: m[2] }
    const key = m[3] ?? /^#([A-Za-z0-9_-]{22})/.exec(url.hash)?.[1]
    return { kind, code: m[2], key }
  } catch { return null }
}
export const shortURL = (l: ShortLink) => `${SITE}/${l.kind}/${l.code}${l.profile ? '?profile' : ''}${l.key ? '#' + l.key : ''}`

export type LinkTrouble = 'closed' | 'broken' | 'offline'
export class LinkError extends Error {
  constructor(public why: LinkTrouble) {
    super(why === 'closed' ? 'This link has ended. Ask for a new one.' : why === 'broken' ? 'This link is broken or incomplete. Ask for a new one.' : "Couldn't open the link. Check your connection and try again.")
  }
}

async function ask(path: string, init: RequestInit = {}, timeout = 10_000): Promise<Response> {
  try { return await fetch(API + path, { ...init, credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer', signal: AbortSignal.timeout(timeout) }) } catch { throw new LinkError('offline') }
}
async function read(code: string): Promise<Record<string, unknown>> {
  const r = await ask('/' + code)
  if (r.status === 410) throw new LinkError('closed')
  if (r.status === 404) throw new LinkError('broken')
  if (!r.ok) throw new LinkError('offline')
  try { return await r.json() as Record<string, unknown> } catch { throw new LinkError('offline') }
}
async function create(body: unknown, timeout?: number): Promise<string> {
  const r = await ask('', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }, timeout)
  const code = r.ok ? ((await r.json().catch(() => ({}))) as { code?: unknown }).code : undefined
  if (typeof code !== 'string' || !/^[0-9A-Za-z]{11}$/.test(code)) throw new LinkError('offline')
  return code
}

// MARK: Public links

const CODES = 'mp.shortLinks'
/** The short link for something public. Kept here once made; the long link when the website can't be asked. */
async function publicLink(name: string, body: unknown, long: string): Promise<string> {
  const known = load<Record<string, string>>(CODES, {})
  if (known[name]) return known[name]
  try {
    const url = shortURL({ kind: name[0] as LinkKind, code: await create(body, 2500) })
    save(CODES, Object.fromEntries([...Object.entries(known), [name, url]].slice(-200)))
    return url
  } catch { return long }
}
export function clipShortLink(p: ClipPointer): Promise<string> {
  let long = `${SITE}/clip/${p.id}`
  try { long = `${SITE}/clip/${nip19.neventEncode({ id: p.id, relays: p.relays, author: p.author, kind: p.eventKind })}` } catch { /* the plain id works too */ }
  return publicLink('c' + p.id, { kind: 'c', ...p }, long)
}
export const personShortLink = (pubkey: string) => publicLink('p' + pubkey, { kind: 'p', pubkey }, `${SITE}/u/${npubOf(pubkey)}`)
/** For sharing someone else: it opens their page. Nobody is told they were invited, or that someone joined. */
export const profileLink = async (pubkey: string) => `${await personShortLink(pubkey)}?profile`

export async function openClipLink(code: string): Promise<ClipPointer> {
  const d = await read(code)
  if (d.kind !== 'c' || !isHex64(String(d.id)) || !isHex64(String(d.author)) || !Array.isArray(d.relays)) throw new LinkError('broken')
  return { id: String(d.id), author: String(d.author), eventKind: Number(d.eventKind), relays: d.relays.filter((r): r is string => typeof r === 'string') }
}
export async function openPersonLink(code: string): Promise<string> {
  const d = await read(code)
  if (d.kind !== 'p' || !isHex64(String(d.pubkey))) throw new LinkError('broken')
  return String(d.pubkey)
}

// MARK: Private links

const context = (kind: string, pubkey: string) => text.encode(`minipod-link:${kind}:${pubkey}`)
const signedText = (kind: string, body: string, off: string) => shaHex(`${kind}.${body}.${off}`)
type Sign = (t: { kind: number; created_at?: number; tags: string[][]; content: string }) => Promise<NostrEvent>

/** Locks the contents with a new key, signs, and leaves the locked copy with the website.
 *  `off` is the secret that closes the link; only this device has it. */
export async function makePrivateLink(kind: 'n' | 'g', contents: Uint8Array, pubkey: string, sign: Sign): Promise<{ link: ShortLink; off: string }> {
  const key = crypto.getRandomValues(new Uint8Array(16)), nonce = crypto.getRandomValues(new Uint8Array(12))
  const aes = await crypto.subtle.importKey('raw', key as BufferSource, 'AES-GCM', false, ['encrypt'])
  const locked = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce as BufferSource, additionalData: context(kind, pubkey) as BufferSource }, aes, contents as BufferSource))
  const body = b64url(new Uint8Array([...nonce, ...locked]))
  const off = bytesToHex(crypto.getRandomValues(new Uint8Array(32))), offHash = shaHex(off)
  const auth = await sign({ kind: 27235, created_at: now(), content: '', tags: [['u', SITE + API], ['method', 'POST'], ['payload', signedText(kind, body, offHash)]] })
  const { id, pubkey: by, created_at, kind: k, tags, content, sig } = auth
  const code = await create({ kind, body, off: offHash, auth: { id, pubkey: by, created_at, kind: k, tags, content, sig } })
  return { link: { kind, code, key: b64url(key) }, off }
}

/** The contents and who really made it. Throws a LinkError when it's closed, broken or not signed right. */
export async function openPrivateLink(link: ShortLink): Promise<{ from: string; contents: Uint8Array }> {
  if (!link.key) throw new LinkError('broken')
  const d = await read(link.code)
  try {
    const { kind, body, off, auth } = d as { kind: string; body: string; off: string; auth: NostrEvent }
    const tag = (n: string) => { const all = auth.tags.filter(t => t[0] === n); return all.length === 1 ? all[0][1] : undefined }
    if (kind !== link.kind || auth.kind !== 27235 || tag('u') !== SITE + API || tag('payload') !== signedText(kind, body, off)) throw new Error()
    // A fresh copy: verifyEvent trusts a mark that could be on the object already.
    if (!verifyEvent(JSON.parse(JSON.stringify({ id: auth.id, pubkey: auth.pubkey, created_at: auth.created_at, kind: auth.kind, tags: auth.tags, content: auth.content, sig: auth.sig })))) throw new Error()
    const bytes = fromB64url(body)
    const aes = await crypto.subtle.importKey('raw', fromB64url(link.key) as BufferSource, 'AES-GCM', false, ['decrypt'])
    const contents = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: bytes.slice(0, 12) as BufferSource, additionalData: context(kind, auth.pubkey) as BufferSource }, aes, bytes.slice(12) as BufferSource)
    return { from: auth.pubkey, contents: new Uint8Array(contents) }
  } catch { throw new LinkError('broken') }
}

/** Closes a link for good. True once the website has removed it (or no longer has it). */
export async function closePrivateLink(code: string, off: string): Promise<boolean> {
  try {
    const r = await ask('/' + code, { method: 'DELETE', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ key: off }) })
    return r.status === 204 || r.status === 404 || r.status === 410
  } catch { return false }
}
