// Remote signers (NIP-46): bunker:// links and nostrconnect:// invitations. The account's key stays
// in the signer; this only holds a channel key. Mirrors iOS NIP46Client.
import { finalizeEvent, generateSecretKey, getPublicKey, nip04, nip44 } from 'nostr-tools'
import { bytesToHex, hexToBytes } from '@noble/hashes/utils'
import { isAllowedRelay, isHex64, now, type NostrEvent } from './nostr'
import { RelayPool } from './pool'

// 443, 30443 and 10051: Marmot private groups (join keys and where they're kept).
export const SIGNER_PERMISSIONS = [...[0, 3, 5, 6, 7, 13, 16, 443, 1222, 1984, 9734, 10003, 10050, 10051, 22242, 24242, 27235, 30000, 30078, 30443, 31338].map(k => `sign_event:${k}`), 'nip44_encrypt', 'nip44_decrypt'].join(',')

export interface RemoteSession { bunkerPubkey: string; clientKey: string; relays: string[] }

export class SignerError extends Error {}
/** The signer didn't answer at all (as opposed to answering no): asking again later can work. */
export class SignerAway extends SignerError {}

const randomId = () => bytesToHex(crypto.getRandomValues(new Uint8Array(8)))

export class RemoteSigner {
  remote: string
  relays: string[]
  onAuthUrl?: (url: string) => void
  private key: Uint8Array
  private pool: RelayPool
  private stop: (() => void) | null = null
  private pending = new Map<string, { resolve: (v: string) => void; reject: (e: Error) => void }>()
  private legacy = false
  private invitation: { secret: string; resolve: () => void; reject: (e: Error) => void } | null = null

  constructor(session: { remote: string; relays: string[]; key?: Uint8Array }) {
    this.remote = session.remote
    this.relays = session.relays.filter(isAllowedRelay)
    this.key = session.key ?? generateSecretKey()
    this.pool = new RelayPool(this.relays)
  }

  static restore(s: RemoteSession): RemoteSigner {
    const signer = new RemoteSigner({ remote: s.bunkerPubkey, relays: s.relays, key: hexToBytes(s.clientKey) })
    signer.listen()
    return signer
  }

  static parse(uri: string): { remote: string; relays: string[]; secret: string } | null {
    const m = /^bunker:\/\/([0-9a-f]{64})\/?\?(.+)$/i.exec(uri.trim())
    if (!m) return null
    const params = new URLSearchParams(m[2])
    const relays = params.getAll('relay').filter(isAllowedRelay)
    return relays.length ? { remote: m[1].toLowerCase(), relays, secret: params.get('secret') ?? '' } : null
  }

  get session(): RemoteSession { return { bunkerPubkey: this.remote, clientKey: bytesToHex(this.key), relays: this.relays } }
  private get clientPubkey() { return getPublicKey(this.key) }

  close() {
    this.stop?.()
    this.pool.close()
    for (const p of this.pending.values()) p.reject(new SignerAway("Couldn't reach your signer. Check the connection and try again."))
    this.pending.clear()
    this.invitation?.reject(new SignerError('Cancelled'))
    this.invitation = null
  }

  /** Tells the signer this session is over. */
  async end() {
    try { await Promise.race([this.request('logout', [], 1500), new Promise(r => setTimeout(r, 1500))]) } catch { /* older signers */ }
    this.close()
  }

  private listen() {
    this.stop?.()
    const filter = this.remote
      ? { kinds: [24133], '#p': [this.clientPubkey], authors: [this.remote], since: now() - 10 }
      : { kinds: [24133], '#p': [this.clientPubkey], since: now() - 10 }
    this.stop = this.pool.subscribe([filter], e => { void this.receive(e) })
  }

  private async open(event: NostrEvent): Promise<string> {
    if (event.content.includes('?iv=')) { this.legacy = true; return nip04.decrypt(this.key, event.pubkey, event.content) }
    this.legacy = false
    return nip44.decrypt(event.content, nip44.getConversationKey(this.key, event.pubkey))
  }

  private async receive(event: NostrEvent) {
    let message: { id?: string; result?: string; error?: string }
    try { message = JSON.parse(await this.open(event)) } catch { return }
    if (this.invitation && !this.remote) {
      // The secret proves the answer is to this invitation.
      if (message.result !== this.invitation.secret) return
      this.remote = event.pubkey
      const { resolve } = this.invitation
      this.invitation = null
      this.listen()
      return resolve()
    }
    if (event.pubkey !== this.remote || !message.id) return
    const waiting = this.pending.get(message.id)
    if (!waiting) return
    if (message.result === 'auth_url') {
      // The request keeps waiting while the person approves in the browser.
      if (message.error?.startsWith('https://')) this.onAuthUrl?.(message.error)
      return
    }
    this.pending.delete(message.id)
    if (message.error) waiting.reject(new SignerError(`Your signer said: ${message.error.slice(0, 160)}`))
    else waiting.resolve(message.result ?? '')
  }

  private async request(method: string, params: string[], timeout = 60_000): Promise<string> {
    const id = randomId()
    const text = JSON.stringify({ id, method, params })
    const content = this.legacy
      ? await nip04.encrypt(this.key, this.remote, text)
      : nip44.encrypt(text, nip44.getConversationKey(this.key, this.remote))
    const event = finalizeEvent({ kind: 24133, created_at: now(), tags: [['p', this.remote]], content }, this.key) as NostrEvent
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        reject(new SignerAway("Your signer didn't answer. Open it, approve MiniPod, then try again."))
      }, timeout)
      this.pending.set(id, {
        resolve: v => { clearTimeout(timer); resolve(v) },
        reject: e => { clearTimeout(timer); reject(e) },
      })
      void this.pool.publish(event)
    })
  }

  private async whoAmI(): Promise<string> {
    const pubkey = (await this.request('get_public_key', [], 30_000)).toLowerCase()
    if (!isHex64(pubkey)) throw new SignerError("Your signer sent an answer MiniPod doesn't understand.")
    return pubkey
  }

  /** Signs in with a bunker:// link. Waits generously: the person may have to approve first. */
  async connect(secret: string): Promise<string> {
    this.listen()
    await this.request('connect', [this.remote, secret, SIGNER_PERMISSIONS], 120_000)
    return this.whoAmI()
  }

  /** The link a signer app opens or scans. The short form makes a smaller code to scan. */
  invitationUri(secret: string, permissions = true): string {
    const params = [...this.relays.map(r => `relay=${encodeURIComponent(r)}`), `secret=${encodeURIComponent(secret)}`,
      ...(permissions ? [`perms=${encodeURIComponent(SIGNER_PERMISSIONS)}`] : []),
      'name=MiniPod', `url=${encodeURIComponent('https://minipod.net')}`]
    return `nostrconnect://${this.clientPubkey}?${params.join('&')}`
  }

  async waitForSigner(secret: string, timeout = 300_000): Promise<string> {
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => { this.invitation = null; reject(new SignerError("Your signer didn't answer. Try again.")) }, timeout)
      this.invitation = {
        secret,
        resolve: () => { clearTimeout(timer); resolve() },
        reject: e => { clearTimeout(timer); reject(e) },
      }
      this.listen()
    })
    return this.whoAmI()
  }

  /** NIP-44, for private chats and Ask's memory. The key stays in the signer. */
  // 30 seconds, as on the phones: reading the inbox asks for many, and a signer that's away
  // shouldn't hold each one for a minute.
  nip44Encrypt(peer: string, text: string) { return this.request('nip44_encrypt', [peer, text], 30_000) }
  nip44Decrypt(peer: string, text: string) { return this.request('nip44_decrypt', [peer, text], 30_000) }

  async sign(template: { pubkey: string; kind: number; created_at: number; tags: string[][]; content: string }): Promise<NostrEvent> {
    const signed = JSON.parse(await this.request('sign_event', [JSON.stringify(template)])) as NostrEvent
    const asked = JSON.stringify([template.kind, template.tags, template.content])
    if (signed.pubkey !== template.pubkey || JSON.stringify([signed.kind, signed.tags, signed.content]) !== asked) {
      throw new SignerError("Your signer couldn't sign that.")
    }
    return signed
  }
}
