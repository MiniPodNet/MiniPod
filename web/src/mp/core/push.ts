// Browser notifications for new private and group notes. Off until the person turns them on.
// When on, this browser's push subscription is left on MiniPod's bridge with the person's npub
// (proved with a NIP-98 event). The watcher then sends an empty push when a gift-wrapped note
// arrives for them, whichever of the accounts in this browser it's for; the service worker (public/push-sw.js) shows "New private note". The server
// never sees who sent it or what it says. Mirrors iOS PushNotifications.swift.
import { create } from 'zustand'
import { bridgeUrl, proof } from './ask'
import { load, save } from './storage'
import { keptAccounts, localKeys, me, signAs, useAuth, type Template } from '../state/auth'
import { finalizeEvent, generateSecretKey } from 'nostr-tools'
import { now, type NostrEvent } from './nostr'

const VAPID_PUBLIC = 'BBhCAvLtRXY1i5tOwuqWLYzhSlQJVlb0tTPIve7DjcmC_5bv7t0z4JUcTDVJxUt5Cdg4HCDcikZZrPZmZy3GO4U'
const ON = 'mp2.push.on'
/** One switch for the browser. Before, each account had its own ("mp2.push.<pubkey>"). */
const isOn = () => {
  const known = load<boolean | null>(ON, null)
  if (known !== null) return known
  try { return Object.keys(localStorage).some(k => /^mp2\.push\.[0-9a-f]{64}$/.test(k) && load(k, false)) } catch { return false }
}

export const PUSH_TEXT = {
  question: 'Get notified of new notes?',
  footnote: "Works for every account on this browser. MiniPod's server will know their npubs and when a note arrives for one of them. It never sees who sent it or what it says. Turning this off removes them.",
}

export const pushSupported = () => typeof window !== 'undefined' && 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window

/** On iPhone and iPad, a website can only notify once it's added to the Home Screen. */
export const needsHomeScreen = () => /iPhone|iPad|iPod/.test(navigator.userAgent) && !window.matchMedia('(display-mode: standalone)').matches && !pushSupported()

export const usePush = create<{ on: boolean }>(() => ({ on: false }))
// The accounts this browser's push subscription may be signed up for. Before, one at a time ("owner").
const REGISTERED = 'mp2.push.accounts'
const registered = () => load<string[] | null>(REGISTERED, null) ?? [load('mp2.push.owner', '')].filter(Boolean)
const setRegistered = (list: string[]) => save(REGISTERED, [...new Set(list)])
// Subscriptions whose removal didn't reach the server yet; tried again until it does.
const PENDING_OFF = 'mp2.push.pendingOff'
const sync = (pk: string) => {
  usePush.setState({ on: !!pk && isOn() })
  if (pk) void reconcile(pk)
  // Removals left over from "Delete everything": there's no account to ask with now, and none is
  // needed (holding the subscription is proof enough), so a key made for this alone signs them.
  else if (pendingOff().length) inOrder(async () => { for (const e of pendingOff()) await retryRemoval(e, true) })
}
useAuth.subscribe((s, before) => { if (s.pubkey !== before.pubkey) sync(s.pubkey) })
queueMicrotask(() => sync(useAuth.getState().pubkey))

const base = () => { const u = new URL(bridgeUrl()); return `${u.protocol === 'ws:' ? 'http:' : 'https:'}//${u.host}` }

type SignWith = (t: Template) => Promise<NostrEvent>
const withKey = (secret: Uint8Array): SignWith => async t => finalizeEvent({ ...t, created_at: now() }, secret) as NostrEvent

async function post(path: string, body: unknown, signWith?: SignWith): Promise<boolean> {
  try {
    const url = base() + path
    const data = new TextEncoder().encode(JSON.stringify(body))
    const r = await fetch(url, {
      method: 'POST', body: data, signal: AbortSignal.timeout(15000),
      headers: { authorization: 'Nostr ' + await proof(url, 'POST', data, signWith), 'content-type': 'application/json' },
    })
    return r.ok
  } catch { return false }
}

async function registration(): Promise<ServiceWorkerRegistration | null> {
  if (!pushSupported()) return null
  return Promise.race([navigator.serviceWorker.ready, new Promise<null>(r => setTimeout(() => r(null), 8000))])
}

const fromB64url = (s: string) => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0))

/** Each is a subscription, or "subscription<TAB>account" for only that account's sign-up. */
const pendingOff = () => load<string[]>(PENDING_OFF, [])
/** Removal that survives a lost connection: kept until the server confirms it. With `account`, only
 *  that account's sign-up is removed (when it signs out); without, whatever this browser has. */
async function remove(token: string, account?: string, anonymous = false) {
  const entry = account ? `${token}\t${account}` : token
  save(PENDING_OFF, [...pendingOff().filter(e => e !== entry), entry].slice(-10))
  const ok = await post('/push/unregister', account ? { token, pubkey: account } : { token }, anonymous ? withKey(generateSecretKey()) : undefined)
  if (ok) save(PENDING_OFF, pendingOff().filter(e => e !== entry))
}
const retryRemoval = (entry: string, anonymous = false) => {
  const [token, account] = entry.split('\t')
  return remove(token, account || undefined, anonymous)
}

/** Sign-ups and removals go to the server one at a time, in the order they were made, so a slow one
 *  can never land after the one that replaced it. */
let reconciling = Promise.resolve()
function inOrder<T>(work: () => Promise<T>): Promise<T> {
  const run = reconciling.then(work)
  reconciling = run.then(() => undefined, () => undefined)
  return run
}

/**
 * Runs when an account is chosen or the page opens: finishes removals that didn't get through, removes
 * accounts that signed out, and renews the sign-up of every account in this browser (the server
 * forgets browsers that haven't been opened for 30 days).
 */
function reconcile(pk: string) {
  return inOrder(async () => {
    if (me() !== pk) return
    const reg = pushSupported() ? await registration() : null
    const sub = await reg?.pushManager.getSubscription().catch(() => null)
    const token = sub ? JSON.stringify(sub.toJSON()) : ''
    const wanted = isOn() && typeof Notification !== 'undefined' && Notification.permission === 'granted'
    const here = keptAccounts()
    for (const e of pendingOff()) {
      const [t, account] = e.split('\t')
      // This browser's own sign-ups stay (they're made again just below).
      if (wanted && t === token && (!account || here.includes(account))) save(PENDING_OFF, pendingOff().filter(x => x !== e))
      else await retryRemoval(e)
    }
    if (!wanted) { if (sub && registered().length) await unsubscribe(); return }
    if (token) for (const gone of registered().filter(a => !here.includes(a))) await remove(token, gone)
    setRegistered(registered().filter(a => here.includes(a)))
    if (me() === pk) await subscribe(pk)
  }).catch(() => undefined)
}

/** Returns a reason when it couldn't be turned on. */
export async function turnOnPush(): Promise<string | null> {
  const pk = me()
  if (!pk) return 'Sign in first.'
  if (!pushSupported()) return needsHomeScreen() ? 'On iPhone, add MiniPod to your Home Screen first (Share, then Add to Home Screen).' : "This browser can't show notifications."
  if (await Notification.requestPermission() !== 'granted') return 'Notifications are blocked for this site. Allow them in your browser settings.'
  return inOrder(() => subscribe(pk))
}

async function subscribe(pk: string): Promise<string | null> {
  const reg = await registration()
  if (!reg) return "Notifications aren't ready yet. Reload the page and try again."
  // Signed out or switched while waiting its turn: not signed up.
  if (me() !== pk) return null
  try {
    const sub = await reg.pushManager.getSubscription() ?? await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: fromB64url(VAPID_PUBLIC) })
    const token = JSON.stringify(sub.toJSON())
    save(PENDING_OFF, pendingOff().filter(t => t !== token))
    const signUp = (account: string, signWith: SignWith) => {
      setRegistered([...registered(), account])
      return post('/push/register', { platform: 'web', token, multi: true }, signWith)
    }
    // Every account whose key is in this browser. One in a signer or extension can only sign while it's the one in use.
    for (const k of localKeys()) if (k.pubkey !== pk && keptAccounts().includes(k.pubkey)) await signUp(k.pubkey, withKey(k.secret))
    if (!(await signUp(pk, signAs(pk)))) return "Couldn't reach MiniPod. Try again."
  } catch { return "Couldn't turn on notifications. Try again." }
  if (me() !== pk) return null
  save(ON, true)
  usePush.setState({ on: true })
  return null
}

export async function turnOffPush() {
  save(ON, false)
  usePush.setState({ on: false })
  return inOrder(() => unsubscribe())
}

/** Before an account signs out: its alerts stop. The other accounts here keep theirs. */
export async function leavePush(pk: string) {
  if (keptAccounts().every(a => a === pk)) return turnOffPush()
  return inOrder(async () => {
    const sub = await (await registration())?.pushManager.getSubscription().catch(() => null)
    if (sub) await remove(JSON.stringify(sub.toJSON()), pk)
    setRegistered(registered().filter(a => a !== pk))
  })
}

async function unsubscribe() {
  const sub = await (await registration())?.pushManager.getSubscription().catch(() => null)
  if (!sub) return
  // Kept and tried again if the server can't be reached. Unsubscribing also stops delivery at the
  // browser's push service, so the alerts stop even before the server hears about it.
  await remove(JSON.stringify(sub.toJSON()))
  await sub.unsubscribe().catch(() => false)
  setRegistered([])
}

/**
 * Every note a person sends also goes to their own inbox, and the server can't tell that copy from
 * someone else's note (telling it would say who sent what). So this browser's service worker is
 * told one was just sent, and doesn't announce it while MiniPod is open.
 */
export function noteSent() {
  if (usePush.getState().on) navigator.serviceWorker?.controller?.postMessage({ type: 'minipod-sent' })
}
