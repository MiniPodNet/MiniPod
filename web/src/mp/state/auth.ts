// The signed-in account. Reads and writes the same record the web app has always kept, so people
// who are signed in today stay signed in.
import { create } from 'zustand'
import { finalizeEvent, generateSecretKey, getPublicKey, nip19, nip44, verifyEvent } from 'nostr-tools'
import { bytesToHex, hexToBytes } from '@noble/hashes/utils'
import { now, type NostrEvent } from '../core/nostr'
import { RemoteSigner, type RemoteSession } from '../core/nip46'
import { pool } from '../core/relays'
import { load, loadText, save, saveText } from '../core/storage'

interface Login {
  id: string
  type: 'nsec' | 'bunker' | 'extension'
  pubkey: string
  createdAt: string
  data: { nsec: string } | { bunkerPubkey: string; clientNsec: string; relays: string[] } | null
  /** Made here, so nobody has another copy of its key unless it's been backed up. */
  generated?: boolean
}
export interface Template { kind: number; created_at?: number; tags: string[][]; content: string }

interface Extension {
  getPublicKey(): Promise<string>; signEvent(e: Required<Template>): Promise<NostrEvent>
  nip44?: { encrypt(peer: string, text: string): Promise<string>; decrypt(peer: string, text: string): Promise<string> }
}
const extension = () => (window as unknown as { nostr?: Extension }).nostr
export const hasExtension = () => typeof extension()?.signEvent === 'function'

const KEY = 'nostr_logins'
const COPIED_KEY = 'mp2.keyCopied'
const read = () => load<Login[]>(KEY, []).filter(l => l && typeof l.pubkey === 'string' && ['nsec', 'bunker', 'extension'].includes(l.type))

const nsecHex = (nsec: string): Uint8Array => {
  const d = nip19.decode(nsec)
  if (d.type !== 'nsec') throw new Error('not an nsec')
  return d.data
}

let remote: RemoteSigner | null = null

interface Auth {
  login: Login | null
  pubkey: string
  backedUp: boolean
  signIn: (login: Omit<Login, 'id' | 'createdAt'>, signer?: RemoteSigner) => void
  signOut: () => Promise<boolean>
  /** Makes another account on this device the one in use. */
  switchTo: (pubkey: string) => boolean
  markBackedUp: () => void
}

const initial = read()[0] ?? null

// Each account keeps its own wallet and Lightning address. The ones in use are moved aside
// under the old account's key on a switch, and the new account's come back.
const WALLET = ['sharp.nwcURI', 'sharp.lightningAddress']
function swapWallet(old: string, next: string, removed: boolean) {
  if (!old || old === next) return
  for (const k of WALLET) {
    if (removed) localStorage.removeItem(`${k}.${old}`)
    else saveText(`${k}.${old}`, loadText(k))
    saveText(k, next ? loadText(`${k}.${next}`) : '')
  }
}
const isBackedUp = (l: Login | null) => !l?.generated || load<string[]>(COPIED_KEY, []).includes(l.pubkey)

export const useAuth = create<Auth>((set, get) => ({
  login: initial,
  pubkey: initial?.pubkey ?? '',
  backedUp: isBackedUp(initial),
  signIn: (data, signer) => {
    const before = read().find(l => l.pubkey === data.pubkey)
    const login: Login = { ...data, id: `${data.type}:${data.pubkey}`, createdAt: before?.createdAt ?? new Date().toISOString() }
    const list = [login, ...read().filter(l => l.pubkey !== login.pubkey)]
    save(KEY, list)
    // Signed in only once the browser has really kept it: otherwise a reload loses the account,
    // and with a key made here, nobody would have any copy of it.
    if (!read().some(l => l.id === login.id)) {
      if (signer && signer !== remote) signer.close()
      throw new Error("This browser isn't saving anything (private browsing, or storage is full or blocked), so your account would be lost when the page closes. Use a normal window or free some space, then try again.")
    }
    remote?.close()
    remote = signer ?? null
    swapWallet(get().pubkey, login.pubkey, false)
    set({ login, pubkey: login.pubkey, backedUp: isBackedUp(login) })
  },
  signOut: async () => {
    const current = get().login
    if (current?.type === 'bunker') { const s = remote; remote = null; void s?.end() }
    const rest = read().filter(l => l.id !== current?.id)
    save(KEY, rest)
    const next = rest[0] ?? null
    if (current?.type !== 'bunker') remote?.close()
    remote = null
    swapWallet(current?.pubkey ?? '', next?.pubkey ?? '', true)
    set({ login: next, pubkey: next?.pubkey ?? '', backedUp: isBackedUp(next) })
    return !!next
  },
  switchTo: (pubkey) => {
    const target = read().find(l => l.pubkey === pubkey)
    if (!target || pubkey === get().pubkey) return !!target
    // A signer app's session is only let go here, not ended, so switching back still works.
    remote?.close()
    remote = null
    swapWallet(get().pubkey, pubkey, false)
    save(KEY, [target, ...read().filter(l => l.pubkey !== pubkey)])
    set({ login: target, pubkey, backedUp: isBackedUp(target) })
    return true
  },
  markBackedUp: () => {
    const pk = get().pubkey
    save(COPIED_KEY, [...new Set([...load<string[]>(COPIED_KEY, []), pk])])
    set({ backedUp: true })
  },
}))

export const me = () => useAuth.getState().pubkey
/** Every account signed in on this device, oldest first. */
export const accounts = (): { pubkey: string; type: Login['type'] }[] =>
  read().sort((a, b) => a.createdAt.localeCompare(b.createdAt)).map(l => ({ pubkey: l.pubkey, type: l.type }))
export const signedIn = () => !!useAuth.getState().pubkey

/** The private key as nsec, when it's kept here (not with a signer or an extension). */
export function myNsec(): string | null {
  const l = useAuth.getState().login
  return l?.type === 'nsec' && l.data && 'nsec' in l.data ? l.data.nsec : null
}
export const mySecret = () => { const n = myNsec(); return n ? nsecHex(n) : null }

function remoteSigner(login: Login): RemoteSigner {
  if (!remote) {
    const d = login.data as { bunkerPubkey: string; clientNsec: string; relays: string[] }
    remote = RemoteSigner.restore({ bunkerPubkey: d.bunkerPubkey, clientKey: bytesToHex(nsecHex(d.clientNsec)), relays: d.relays })
  }
  return remote
}

/** NIP-44 with the account's key, wherever it's kept. Private chats and Ask's memory use it. */
export async function encrypt44(peer: string, text: string): Promise<string> {
  const { login } = useAuth.getState()
  if (!login) throw new Error('Sign in first')
  if (login.type === 'nsec') return nip44.encrypt(text, nip44.getConversationKey(nsecHex((login.data as { nsec: string }).nsec), peer))
  if (login.type === 'extension') {
    const ext = extension()
    if (!ext?.nip44) throw new Error("Your Nostr extension can't do private chats.")
    return ext.nip44.encrypt(peer, text)
  }
  return remoteSigner(login).nip44Encrypt(peer, text)
}

export async function decrypt44(peer: string, text: string): Promise<string> {
  const { login } = useAuth.getState()
  if (!login) throw new Error('Sign in first')
  if (login.type === 'nsec') return nip44.decrypt(text, nip44.getConversationKey(nsecHex((login.data as { nsec: string }).nsec), peer))
  if (login.type === 'extension') {
    const ext = extension()
    if (!ext?.nip44) throw new Error("Your Nostr extension can't do private chats.")
    return ext.nip44.decrypt(peer, text)
  }
  return remoteSigner(login).nip44Decrypt(peer, text)
}

export async function sign(t: Template): Promise<NostrEvent> {
  const { login } = useAuth.getState()
  if (!login) throw new Error('Sign in first')
  const template = { kind: t.kind, created_at: t.created_at ?? now(), tags: t.tags, content: t.content }
  let event: NostrEvent
  if (login.type === 'nsec') {
    event = finalizeEvent(template, nsecHex((login.data as { nsec: string }).nsec)) as NostrEvent
  } else if (login.type === 'extension') {
    const ext = extension()
    if (!ext) throw new Error("Your Nostr extension isn't available. Turn it on and try again.")
    event = await ext.signEvent(template)
  } else {
    event = await remoteSigner(login).sign({ ...template, pubkey: login.pubkey })
  }
  if (event.pubkey !== login.pubkey || !verifyEvent(event as never)) throw new Error("That couldn't be signed with your account")
  return event
}

/** Signs and sends. True once a relay says it kept it. */
export async function publish(t: Template): Promise<NostrEvent | null> {
  const event = await sign(t)
  return (await pool.publish(event)) ? event : null
}

// MARK: Ways in

export function createAccount(): string {
  const key = generateSecretKey()
  const nsec = nip19.nsecEncode(key)
  useAuth.getState().signIn({ type: 'nsec', pubkey: getPublicKey(key), data: { nsec }, generated: true })
  return nsec
}

export function signInWithKey(text: string) {
  const raw = text.trim()
  if (/^npub1/i.test(raw)) throw new Error("That's your public key (npub). Signing in needs the private one, which starts with nsec1.")
  let key: Uint8Array
  try { key = /^[0-9a-f]{64}$/i.test(raw) ? hexToBytes(raw.toLowerCase()) : nsecHex(raw.toLowerCase()) } catch {
    throw new Error("That isn't a private key. It should start with nsec1.")
  }
  useAuth.getState().signIn({ type: 'nsec', pubkey: getPublicKey(key), data: { nsec: nip19.nsecEncode(key) } })
}

export async function signInWithExtension() {
  const ext = extension()
  if (!ext) throw new Error('No Nostr extension found in this browser.')
  const pubkey = (await ext.getPublicKey()).toLowerCase()
  useAuth.getState().signIn({ type: 'extension', pubkey, data: null })
}

export function signInWithSigner(signer: RemoteSigner, pubkey: string) {
  const s: RemoteSession = signer.session
  useAuth.getState().signIn({
    type: 'bunker', pubkey,
    data: { bunkerPubkey: s.bunkerPubkey, clientNsec: nip19.nsecEncode(hexToBytes(s.clientKey)), relays: s.relays },
  }, signer)
}
