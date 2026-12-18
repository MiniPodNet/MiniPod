// Browser notifications for new private and group notes. Off until the person turns them on.
// When on, this browser's push subscription is left on MiniPod's bridge with the person's npub
// (proved with a NIP-98 event). The watcher then sends an empty push when a gift-wrapped note
// arrives for them; the service worker (public/push-sw.js) shows "New private note". The server
// never sees who sent it or what it says. Mirrors iOS PushNotifications.swift.
import { create } from 'zustand'
import { bridgeUrl, proof } from './ask'
import { load, save } from './storage'
import { me, useAuth } from '../state/auth'

const VAPID_PUBLIC = 'BBhCAvLtRXY1i5tOwuqWLYzhSlQJVlb0tTPIve7DjcmC_5bv7t0z4JUcTDVJxUt5Cdg4HCDcikZZrPZmZy3GO4U'
const key = (pk: string) => 'mp2.push.' + pk

export const PUSH_TEXT = {
  question: 'Get notified of new notes?',
  footnote: "MiniPod's server will know your npub is on this browser and when a note arrives for you. It never sees who sent it or what it says. Turning this off removes it.",
}

export const pushSupported = () => typeof window !== 'undefined' && 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window

/** On iPhone and iPad, a website can only notify once it's added to the Home Screen. */
export const needsHomeScreen = () => /iPhone|iPad|iPod/.test(navigator.userAgent) && !window.matchMedia('(display-mode: standalone)').matches && !pushSupported()

export const usePush = create<{ on: boolean }>(() => ({ on: false }))
// One browser has one push subscription, so it belongs to one account at a time: this one.
const OWNER = 'mp2.push.owner'
// Subscriptions whose removal didn't reach the server yet; tried again until it does.
const PENDING_OFF = 'mp2.push.pendingOff'
const sync = (pk: string) => {
  usePush.setState({ on: !!pk && load<boolean>(key(pk), false) })
  if (pk) void reconcile(pk)
}
useAuth.subscribe((s, before) => { if (s.pubkey !== before.pubkey) sync(s.pubkey) })
queueMicrotask(() => sync(useAuth.getState().pubkey))

const base = () => { const u = new URL(bridgeUrl()); return `${u.protocol === 'ws:' ? 'http:' : 'https:'}//${u.host}` }

async function post(path: string, body: unknown): Promise<boolean> {
  try {
    const url = base() + path
    const data = new TextEncoder().encode(JSON.stringify(body))
    const r = await fetch(url, {
      method: 'POST', body: data, signal: AbortSignal.timeout(15000),
      headers: { authorization: 'Nostr ' + await proof(url, 'POST', data), 'content-type': 'application/json' },
    })
    return r.ok
  } catch { return false }
}

async function registration(): Promise<ServiceWorkerRegistration | null> {
  if (!pushSupported()) return null
  return Promise.race([navigator.serviceWorker.ready, new Promise<null>(r => setTimeout(() => r(null), 8000))])
}

const fromB64url = (s: string) => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0))

const pendingOff = () => load<string[]>(PENDING_OFF, [])
async function remove(token: string) {
  save(PENDING_OFF, [...pendingOff().filter(t => t !== token), token].slice(-10))
  if (await post('/push/unregister', { token })) save(PENDING_OFF, pendingOff().filter(t => t !== token))
}

/**
 * Runs when an account is chosen or the page opens: finishes removals that didn't get through, hands
 * the subscription over when another account owned it, and renews this account's sign-up (the server
 * forgets browsers that haven't been opened for 30 days).
 */
let reconciling = Promise.resolve()
function reconcile(pk: string) {
  reconciling = reconciling.then(async () => {
    if (me() !== pk) return
    for (const t of pendingOff()) await remove(t)
    const reg = pushSupported() ? await registration() : null
    const sub = await reg?.pushManager.getSubscription().catch(() => null)
    const owner = load<string>(OWNER, '')
    const wanted = load<boolean>(key(pk), false) && typeof Notification !== 'undefined' && Notification.permission === 'granted'
    if (sub && owner && owner !== pk) {
      // Another account's alerts must not keep arriving here while this one is open.
      await remove(JSON.stringify(sub.toJSON()))
      await sub.unsubscribe().catch(() => false)
      save(OWNER, '')
      if (wanted && me() === pk) await turnOnPush()
      return
    }
    if (!wanted) {
      if (sub && owner === pk) { await remove(JSON.stringify(sub.toJSON())); await sub.unsubscribe().catch(() => false); save(OWNER, '') }
      return
    }
    if (sub) { if (await post('/push/register', { platform: 'web', token: JSON.stringify(sub.toJSON()) })) save(OWNER, pk) }
    else if (me() === pk) await turnOnPush()
  }).catch(() => undefined)
  return reconciling
}

/** Returns a reason when it couldn't be turned on. */
export async function turnOnPush(): Promise<string | null> {
  const pk = me()
  if (!pk) return 'Sign in first.'
  if (!pushSupported()) return needsHomeScreen() ? 'On iPhone, add MiniPod to your Home Screen first (Share, then Add to Home Screen).' : "This browser can't show notifications."
  if (await Notification.requestPermission() !== 'granted') return 'Notifications are blocked for this site. Allow them in your browser settings.'
  const reg = await registration()
  if (!reg) return "Notifications aren't ready yet. Reload the page and try again."
  try {
    const sub = await reg.pushManager.getSubscription() ?? await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: fromB64url(VAPID_PUBLIC) })
    const token = JSON.stringify(sub.toJSON())
    save(PENDING_OFF, pendingOff().filter(t => t !== token))
    if (!(await post('/push/register', { platform: 'web', token }))) return "Couldn't reach MiniPod. Try again."
    save(OWNER, pk)
  } catch { return "Couldn't turn on notifications. Try again." }
  if (me() !== pk) return null
  save(key(pk), true)
  usePush.setState({ on: true })
  return null
}

export async function turnOffPush() {
  const pk = me()
  if (pk) save(key(pk), false)
  usePush.setState({ on: false })
  const sub = await (await registration())?.pushManager.getSubscription().catch(() => null)
  if (!sub) return
  // Kept and tried again if the server can't be reached. Unsubscribing also stops delivery at the
  // browser's push service, so the alerts stop even before the server hears about it.
  await remove(JSON.stringify(sub.toJSON()))
  await sub.unsubscribe().catch(() => false)
  save(OWNER, '')
}

/**
 * Every note a person sends also goes to their own inbox, and the server can't tell that copy from
 * someone else's note (telling it would say who sent what). So this browser's service worker is
 * told one was just sent, and doesn't announce it while MiniPod is open.
 */
export function noteSent() {
  if (usePush.getState().on) navigator.serviceWorker?.controller?.postMessage({ type: 'minipod-sent' })
}
