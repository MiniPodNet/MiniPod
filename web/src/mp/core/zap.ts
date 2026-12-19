// Zaps (NIP-57) paid by a connected wallet (NIP-47), a browser wallet, or a Lightning wallet app.
import { finalizeEvent, nip04, nip44 } from 'nostr-tools'
import { hexToBytes } from '@noble/hashes/utils'
import { bolt11AmountMsats } from '@/utils/bolt11'
import { isAllowedRelay, isHex64, Kind, now, publicHttps, type NostrEvent } from './nostr'
import { RelayPool } from './pool'
import { getRelays } from './relays'
import { loadText, saveText } from './storage'
import { me } from '../state/auth'

// Each account's wallet and Lightning address are kept under its own public key, and read for the
// account this window shows, so one window can never pay from another account's wallet.
const walletKey = (pk: string) => `sharp.nwcURI.${pk}`
const addressKey = (pk: string) => `sharp.lightningAddress.${pk}`
export const getWallet = (pk = me()) => pk ? loadText(walletKey(pk)).trim() : ''
export const setWallet = (uri: string, pk = me()) => { if (pk) saveText(walletKey(pk), uri.trim()) }
export const getLightningAddress = (pk = me()) => pk ? loadText(addressKey(pk)).trim() : ''
export const setLightningAddress = (address: string, pk = me()) => { if (pk) saveText(addressKey(pk), address.trim()) }

export function parseWallet(uri: string): { wallet: string; secret: string; relays: string[] } | null {
  try {
    const url = new URL(uri.trim().replace(/^nostr\+?walletconnect:(\/\/)?/i, 'https://'))
    const wallet = url.hostname.toLowerCase()
    const secret = (url.searchParams.get('secret') ?? '').toLowerCase()
    const relays = url.searchParams.getAll('relay').filter(isAllowedRelay)
    return /^nostr\+?walletconnect:/i.test(uri.trim()) && isHex64(wallet) && isHex64(secret) && relays.length ? { wallet, secret, relays } : null
  } catch { return null }
}

type Sign = (t: { kind: number; tags: string[][]; content: string }) => Promise<NostrEvent>

/** Asks the creator's Lightning server for an invoice, and checks it charges what was chosen. */
export async function zapInvoice(target: { pubkey: string; eventId: string; lightning: string }, sats: number, sign: Sign): Promise<string> {
  const [user, domain] = target.lightning.trim().toLowerCase().split('@')
  const endpoint = publicHttps(`https://${domain}/.well-known/lnurlp/${encodeURIComponent(user ?? '')}`)
  if (!endpoint || !user) throw new Error("This creator's Lightning address doesn't work")
  const info = await fetch(endpoint, { signal: AbortSignal.timeout(10_000) }).then(r => r.json()) as
    { callback?: string; allowsNostr?: boolean; minSendable?: number; maxSendable?: number }
  const callback = publicHttps(info.callback)
  if (!callback || !info.allowsNostr) throw new Error("This creator's wallet doesn't accept zaps")
  const msats = sats * 1000
  if ((info.minSendable ?? 0) > msats || (info.maxSendable ?? Infinity) < msats) throw new Error("This creator's wallet doesn't accept that amount")
  const request = await sign({
    kind: Kind.zapRequest, content: '',
    tags: [['p', target.pubkey], ['e', target.eventId], ['amount', String(msats)], ['relays', ...getRelays().slice(0, 5)]],
  })
  const url = new URL(callback)
  url.searchParams.set('amount', String(msats))
  url.searchParams.set('nostr', JSON.stringify(request))
  const body = await fetch(url, { signal: AbortSignal.timeout(15_000) }).then(r => r.json()) as { pr?: string; reason?: string }
  if (!body.pr) throw new Error(body.reason?.slice(0, 120) || "Couldn't get an invoice")
  if (bolt11AmountMsats(body.pr) !== msats) throw new Error("The invoice didn't match the amount you chose, so it wasn't paid")
  return body.pr
}

/** An invoice from a Lightning address with no zap request: nothing is published (chat zaps). */
export async function plainInvoice(lightning: string, sats: number): Promise<string> {
  const [user, domain] = lightning.trim().toLowerCase().split('@')
  const endpoint = publicHttps(`https://${domain}/.well-known/lnurlp/${encodeURIComponent(user ?? '')}`)
  if (!endpoint || !user) throw new Error("Their Lightning address doesn't work")
  const info = await fetch(endpoint, { signal: AbortSignal.timeout(10_000) }).then(r => r.json()) as
    { callback?: string; minSendable?: number; maxSendable?: number }
  const callback = publicHttps(info.callback)
  if (!callback) throw new Error("Their Lightning address doesn't work")
  const msats = sats * 1000
  if ((info.minSendable ?? 0) > msats || (info.maxSendable ?? Infinity) < msats) throw new Error("Their wallet doesn't accept that amount")
  const url = new URL(callback)
  url.searchParams.set('amount', String(msats))
  const body = await fetch(url, { signal: AbortSignal.timeout(15_000) }).then(r => r.json()) as { pr?: string; reason?: string }
  if (!body.pr) throw new Error(body.reason?.slice(0, 120) || "Couldn't get an invoice")
  if (bolt11AmountMsats(body.pr) !== msats) throw new Error("The invoice didn't match the amount you chose, so it wasn't paid")
  return body.pr
}

export class WalletPending extends Error {}

/** Pays from `payer`'s connected wallet. Checked again just before sending, after the invoice came
 *  back: if the window has since switched account or wallet, nothing is paid. */
export async function payWithWallet(payer: string, uri: string, invoice: string): Promise<void> {
  if (!payer || me() !== payer || getWallet(payer) !== uri) throw new Error('Your account or wallet changed while this was getting ready, so nothing was paid')
  const w = parseWallet(uri)
  if (!w) throw new Error('Wallet connection failed. Connect it again in Settings')
  const key = hexToBytes(w.secret)
  const pool = new RelayPool(w.relays)
  try {
    const text = JSON.stringify({ method: 'pay_invoice', params: { invoice } })
    // Wallets say which encryption they read (kind 13194); older ones only NIP-04.
    const info = (await pool.query([{ kinds: [13194], authors: [w.wallet], limit: 1 }], { timeout: 3000, quorum: 0.5 }))[0]
    const modern = (info?.tags.find(t => t[0] === 'encryption')?.[1] ?? '').split(' ').includes('nip44_v2')
    if (me() !== payer || getWallet(payer) !== uri) throw new Error('Your account or wallet changed while this was getting ready, so nothing was paid')
    const content = modern ? nip44.encrypt(text, nip44.getConversationKey(key, w.wallet)) : await nip04.encrypt(key, w.wallet, text)
    const request = finalizeEvent({
      kind: 23194, created_at: now(), content,
      tags: [['p', w.wallet], ...(modern ? [['encryption', 'nip44_v2']] : [])],
    }, key) as NostrEvent
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => reject(new WalletPending()), 45_000)
      pool.subscribe([{ kinds: [23195], authors: [w.wallet], '#e': [request.id], since: now() - 30 }], async event => {
        // Matched by its e tag, so an answer to another payment is never taken for this one.
        if (!event.tags.some(t => t[0] === 'e' && t[1] === request.id)) return
        try {
          const plain = event.content.includes('?iv=') ? await nip04.decrypt(key, w.wallet, event.content)
            : nip44.decrypt(event.content, nip44.getConversationKey(key, w.wallet))
          const answer = JSON.parse(plain) as { error?: { message?: string; code?: string } }
          clearTimeout(timer)
          if (answer.error) reject(new Error(answer.error.message || answer.error.code || 'The wallet refused the payment'))
          else resolve()
        } catch { /* not for us */ }
      })
      void pool.publish(request).then(ok => { if (!ok) { clearTimeout(timer); reject(new Error("Couldn't reach your wallet")) } })
    })
  } finally { pool.close() }
}

/** The clip, amount and sender in a zap receipt. A receipt whose request names a different amount
 *  or clip isn't counted. */
export function zapFrom(receipt: NostrEvent): { eventId: string; sats: number; sender: string } | null {
  const tag = (tags: string[][], n: string) => tags.find(t => t[0] === n)?.[1]
  const invoice = tag(receipt.tags, 'bolt11')
  const msats = invoice ? bolt11AmountMsats(invoice) : null
  if (!msats || msats < 1000) return null
  try {
    const request = JSON.parse(tag(receipt.tags, 'description') ?? '') as NostrEvent
    const id = tag(request.tags, 'e')
    if (request.kind !== Kind.zapRequest || !id) return null
    const asked = tag(request.tags, 'amount')
    if (asked && Number(asked) !== msats) return null
    const receiptId = tag(receipt.tags, 'e')
    if (receiptId && receiptId !== id) return null
    return { eventId: id, sats: Math.floor(msats / 1000), sender: request.pubkey }
  } catch { return null }
}
