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
  /** "Stay signed in" was off: the key (or signer link) is kept only by the tab that signed in, and
   *  the account and what MiniPod kept for it are deleted once no tab is using it any more. */
  tabOnly?: boolean
}
/** `as`: the account this is for. Set it on anything that waited after it started (an upload, a
 *  relay, a wallet): if another account is in use by the time it's signed, nothing is signed. */
export interface Template { kind: number; created_at?: number; tags: string[][]; content: string; as?: string }

interface Extension {
  getPublicKey(): Promise<string>; signEvent(e: Required<Omit<Template, 'as'>>): Promise<NostrEvent>
  nip44?: { encrypt(peer: string, text: string): Promise<string>; decrypt(peer: string, text: string): Promise<string> }
}
const extension = () => (window as unknown as { nostr?: Extension }).nostr
export const hasExtension = () => typeof extension()?.signEvent === 'function'

const KEY = 'nostr_logins'
const COPIED_KEY = 'mp2.keyCopied'
/** In this tab only (sessionStorage): the keys of accounts signed in without "Stay signed in". */
const TAB_SECRETS = 'mp2.tabSecrets'
const tabSecrets = (): Record<string, Login['data']> => {
  try { return JSON.parse(sessionStorage.getItem(TAB_SECRETS) ?? '{}') as Record<string, Login['data']> } catch { return {} }
}
const saveTabSecrets = (v: Record<string, Login['data']>) => { try { sessionStorage.setItem(TAB_SECRETS, JSON.stringify(v)) } catch { /* private */ } }

const stored = () => load<Login[]>(KEY, []).filter(l => l && typeof l.pubkey === 'string' && ['nsec', 'bunker', 'extension'].includes(l.type))
/** The accounts this tab can use: a tab-only one is listed for every tab but only usable in its own. */
const read = (): Login[] => {
  const secrets = tabSecrets()
  return stored().flatMap(l => !l.tabOnly ? [l] : l.id in secrets ? [{ ...l, data: secrets[l.id] }] : [])
}
/** Writes this tab's list. A tab-only account's key never goes to the shared list, and other tabs'
 *  tab-only accounts (which this tab can't see) stay listed unless `dropped`. */
function write(list: Login[], dropped: string[] = []) {
  const mine = new Set(list.map(l => l.id))
  const others = stored().filter(l => l.tabOnly && !mine.has(l.id) && !dropped.includes(l.id) && !(l.id in tabSecrets()))
  const secrets = tabSecrets()
  for (const l of list) if (l.tabOnly) secrets[l.id] = l.data
  for (const id of dropped) delete secrets[id]
  saveTabSecrets(secrets)
  save(KEY, [...list.map(l => l.tabOnly ? { ...l, data: null } : l), ...others])
}

// A tab holds a lock for each tab-only account it uses; the browser lets go of it when the tab closes.
const held = new Map<string, () => void>()
function holdTabAccount(pk: string) {
  if (held.has(pk) || typeof navigator === 'undefined' || !navigator.locks) return
  navigator.locks.request(`mp2.tab.${pk}`, () => new Promise<void>(release => held.set(pk, release))).catch(() => {})
}
const letGo = (pk: string) => { held.get(pk)?.(); held.delete(pk) }

/** Tab-only accounts no tab is using any more (their tab was closed): what MiniPod kept for each is
 *  deleted with `forget`, then the account comes off the list. If that fails it's tried at the next start. */
export async function forgetClosedTabAccounts(forget: (pk: string) => Promise<boolean>) {
  if (typeof navigator === 'undefined' || !navigator.locks) return
  for (const l of stored().filter(x => x.tabOnly && !(x.id in tabSecrets()))) {
    await navigator.locks.request(`mp2.tab.${l.pubkey}`, { ifAvailable: true }, async lock => {
      if (lock && await forget(l.pubkey).catch(() => false)) write(read(), [l.id])
    }).catch(() => {})
  }
}

const nsecHex = (nsec: string): Uint8Array => {
  const d = nip19.decode(nsec)
  if (d.type !== 'nsec') throw new Error('not an nsec')
  return d.data
}

let remote: RemoteSigner | null = null

/** Where a signer app's request to approve in the browser goes once signed in (sign-in has its own). */
let approval: ((url: string) => void) | null = null
export function onSignerApproval(show: (url: string) => void) {
  approval = show
  return () => { if (approval === show) approval = null }
}
const askApproval = (url: string) => approval?.(url)

interface Auth {
  login: Login | null
  pubkey: string
  backedUp: boolean
  signIn: (login: Omit<Login, 'id' | 'createdAt'>, signer?: RemoteSigner) => void
  /** 'another' when another account on this device took over, 'none' when none is left, 'failed' when
   *  the browser wouldn't save the change (this window lets go of the account anyway). */
  signOut: () => Promise<'another' | 'none' | 'failed'>
  /** Makes another account on this device the one in use. False when it isn't here; throws when the
   *  browser won't save the change, which would bring the other account back on the next start. */
  switchTo: (pubkey: string) => boolean
  markBackedUp: () => void
}

const initial = read()[0] ?? null
for (const l of read()) if (l.tabOnly) holdTabAccount(l.pubkey)

// Each account keeps its own wallet and Lightning address under keys ending in its public key, so a
// window only ever reads the wallet of the account it shows (see core/zap.ts). Before that, the one in
// use sat in a shared slot; it belonged to the account that was in use, and moves to it once.
const WALLET = ['sharp.nwcURI', 'sharp.lightningAddress']
for (const k of WALLET) {
  const shared = loadText(k)
  if (!shared) continue
  if (initial && !loadText(`${k}.${initial.pubkey}`)) saveText(`${k}.${initial.pubkey}`, shared)
  if (!initial || loadText(`${k}.${initial.pubkey}`)) saveText(k, '')
}
const forgetWallet = (pk: string) => { for (const k of WALLET) saveText(`${k}.${pk}`, '') }

/** Whether the account is still kept in this browser: another window may have signed it out. */
const stillHere = (l: Login) => read().some(x => x.id === l.id)

// Another window signed this account out or deleted everything: this one lets go of it too, keys
// held in memory and all, by starting afresh.
if (typeof window !== 'undefined') window.addEventListener('storage', e => {
  if (e.key !== KEY && e.key !== null) return
  const l = useAuth.getState().login
  if (l && !stillHere(l)) window.location.reload()
})
const isBackedUp = (l: Login | null) => !l?.generated || load<string[]>(COPIED_KEY, []).includes(l.pubkey)

export const useAuth = create<Auth>((set, get) => ({
  login: initial,
  pubkey: initial?.pubkey ?? '',
  backedUp: isBackedUp(initial),
  signIn: (data, signer) => {
    const before = read().find(l => l.pubkey === data.pubkey)
    const login: Login = { ...data, id: `${data.type}:${data.pubkey}`, createdAt: before?.createdAt ?? new Date().toISOString() }
    const list = [login, ...read().filter(l => l.pubkey !== login.pubkey)]
    write(list, before && before.id !== login.id ? [before.id] : [])
    // Signed in only once the browser has really kept it: otherwise a reload loses the account,
    // and with a key made here, nobody would have any copy of it.
    if (!read().some(l => l.id === login.id) || !stored().some(l => l.id === login.id)) {
      if (signer && signer !== remote) signer.close()
      throw new Error("This browser isn't saving anything (private browsing, or storage is full or blocked), so your account would be lost when the page closes. Use a normal window or free some space, then try again.")
    }
    remote?.close()
    remote = signer ?? null
    if (remote) remote.onAuthUrl = askApproval
    if (login.tabOnly) holdTabAccount(login.pubkey)
    set({ login, pubkey: login.pubkey, backedUp: isBackedUp(login) })
  },
  signOut: async () => {
    const current = get().login
    if (current?.type === 'bunker') { const s = remote; remote = null; void s?.end() }
    const rest = read().filter(l => l.id !== current?.id)
    write(rest, current ? [current.id] : [])
    if (current?.tabOnly) letGo(current.pubkey)
    if (current?.type !== 'bunker') remote?.close()
    remote = null
    if (current) forgetWallet(current.pubkey)
    // If the browser wouldn't write the shorter list, the account would open again on the next
    // start. This window still lets go of it, takes no other account, and says so.
    if (current && stillHere(current)) {
      set({ login: null, pubkey: '', backedUp: true })
      return 'failed'
    }
    const next = rest[0] ?? null
    set({ login: next, pubkey: next?.pubkey ?? '', backedUp: isBackedUp(next) })
    return next ? 'another' : 'none'
  },
  switchTo: (pubkey) => {
    const target = read().find(l => l.pubkey === pubkey)
    if (!target || pubkey === get().pubkey) return !!target
    write([target, ...read().filter(l => l.pubkey !== pubkey)])
    if (read()[0]?.pubkey !== pubkey) throw new Error("This browser isn't saving changes (storage is full or blocked), so the switch wouldn't last. Free some space, then try again.")
    // A signer app's session is only let go here, not ended, so switching back still works.
    remote?.close()
    remote = null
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

/** Thrown when something started for one account would finish under another. */
export class AccountChanged extends Error {
  constructor() { super('You switched accounts while this was getting ready, so nothing was done.') }
}
/** Stops here if `pk` (the account that started this) is no longer the one in use. */
export function stillMe(pk: string) { if (!pk || me() !== pk) throw new AccountChanged() }
/** Signing that only ever signs as `pk`. */
export const signAs = (pk: string) => (t: Template) => sign({ ...t, as: pk })
/** Every account signed in on this device, oldest first. */
export const accounts = (): { pubkey: string; type: Login['type'] }[] =>
  read().sort((a, b) => a.createdAt.localeCompare(b.createdAt)).map(l => ({ pubkey: l.pubkey, type: l.type }))
/** Every account in this browser, also those another tab keeps only for itself. */
export const keptAccounts = (): string[] => [...new Set(stored().map(l => l.pubkey))]
/** The accounts whose key is in this browser, for proving who they are without switching to them. */
export const localKeys = (): { pubkey: string; secret: Uint8Array }[] => read().flatMap(l => {
  try { return l.type === 'nsec' && l.data && 'nsec' in l.data ? [{ pubkey: l.pubkey, secret: nsecHex(l.data.nsec) }] : [] } catch { return [] }
})
export const signedIn = () => !!useAuth.getState().pubkey

/** The private key as nsec, when it's kept here (not with a signer or an extension). */
export function myNsec(): string | null {
  const l = useAuth.getState().login
  return l?.type === 'nsec' && l.data && 'nsec' in l.data ? l.data.nsec : null
}
export const mySecret = () => { const n = myNsec(); return n ? nsecHex(n) : null }

/** Checked again each time the key is used, in case another window signed out while this one slept. */
function ensureHere(login: Login) {
  if (stillHere(login)) return
  window.location.reload()
  throw new Error('This account was signed out in another window')
}

function remoteSigner(login: Login): RemoteSigner {
  if (!remote) {
    const d = login.data as { bunkerPubkey: string; clientNsec: string; relays: string[] }
    remote = RemoteSigner.restore({ bunkerPubkey: d.bunkerPubkey, clientKey: bytesToHex(nsecHex(d.clientNsec)), relays: d.relays })
    remote.onAuthUrl = askApproval
  }
  return remote
}

/** NIP-44 with the account's key, wherever it's kept. Private chats and Ask's memory use it. */
export async function encrypt44(peer: string, text: string, as?: string): Promise<string> {
  const { login } = useAuth.getState()
  if (!login) throw new Error('Sign in first')
  if (as !== undefined && login.pubkey !== as) throw new AccountChanged()
  ensureHere(login)
  if (login.type === 'nsec') return nip44.encrypt(text, nip44.getConversationKey(nsecHex((login.data as { nsec: string }).nsec), peer))
  if (login.type === 'extension') {
    const ext = extension()
    if (!ext?.nip44) throw new Error("Your Nostr extension can't do private chats.")
    return ext.nip44.encrypt(peer, text)
  }
  return remoteSigner(login).nip44Encrypt(peer, text)
}

export async function decrypt44(peer: string, text: string, as?: string): Promise<string> {
  const { login } = useAuth.getState()
  if (!login) throw new Error('Sign in first')
  if (as !== undefined && login.pubkey !== as) throw new AccountChanged()
  ensureHere(login)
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
  if (t.as !== undefined && login.pubkey !== t.as) throw new AccountChanged()
  ensureHere(login)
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
  if (login.type === 'extension' && event?.pubkey && event.pubkey !== login.pubkey) {
    throw new Error('Your Nostr extension is using a different account now. Switch back to it in the extension, or sign in again.')
  }
  if (event?.pubkey !== login.pubkey || !verifyEvent(event as never)) throw new Error("That couldn't be signed with your account")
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

export function signInWithKey(text: string, stay = true) {
  const raw = text.trim()
  if (/^npub1/i.test(raw)) throw new Error("That's your public key (npub). Signing in needs the private one, which starts with nsec1.")
  let key: Uint8Array
  try { key = /^[0-9a-f]{64}$/i.test(raw) ? hexToBytes(raw.toLowerCase()) : nsecHex(raw.toLowerCase()) } catch {
    throw new Error("That isn't a private key. It should start with nsec1.")
  }
  useAuth.getState().signIn({ type: 'nsec', pubkey: getPublicKey(key), data: { nsec: nip19.nsecEncode(key) }, tabOnly: !stay || undefined })
}

export async function signInWithExtension(stay = true) {
  const ext = extension()
  if (!ext) throw new Error('No Nostr extension found in this browser.')
  const pubkey = String(await ext.getPublicKey() ?? '').toLowerCase()
  if (!/^[0-9a-f]{64}$/.test(pubkey)) throw new Error("Your Nostr extension didn't share an account. Unlock it, then try again.")
  useAuth.getState().signIn({ type: 'extension', pubkey, data: null, tabOnly: !stay || undefined })
}

export function signInWithSigner(signer: RemoteSigner, pubkey: string, stay = true) {
  const s: RemoteSession = signer.session
  useAuth.getState().signIn({
    type: 'bunker', pubkey,
    data: { bunkerPubkey: s.bunkerPubkey, clientNsec: nip19.nsecEncode(hexToBytes(s.clientKey)), relays: s.relays },
    tabOnly: !stay || undefined,
  }, signer)
}
