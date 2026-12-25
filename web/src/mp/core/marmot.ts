// Marmot (MLS over Nostr, the protocol White Noise uses) for private chats and groups. Runs behind
// the same chat list as NIP-17: a person who publishes a Marmot join key (kind 30443) is reached with
// Marmot, anyone else with NIP-17. Mirrors iOS MarmotService.swift and Android MarmotService.kt.
// Built on marmot-ts (MIT). Group state and keys stay in this browser (IndexedDB), nothing else.
import { MarmotClient, createApplicationMessageIntent, createChatRumor, getNip65Relays } from '@internet-privacy/marmot-ts'
import type { MarmotGroup } from '@internet-privacy/marmot-ts'
import { createBlossomMediaTransport, MAX_MEDIA_BLOB_BYTES, MediaHttpError } from '@internet-privacy/marmot-ts/client'
import type { MediaBlobTransport, NostrNetworkInterface, PublishResponse } from '@internet-privacy/marmot-ts/client'
import { indexedDBDatabase, indexedDBMediaCache } from '@internet-privacy/marmot-ts/databases/indexeddb'
import { SimplePool } from 'nostr-tools/pool'
import { finalizeEvent, generateSecretKey, getEventHash } from 'nostr-tools'
import type { NostrEvent } from './nostr'
import { finishWipe, load, save } from './storage'
import { decrypt44, encrypt44, me, sign } from '../state/auth'
import { inboxRelays, ownInbox, type Message, type Reaction } from './private'

/** Where MiniPod's Marmot chats and join keys go, as on the phones: three public relays plus White
 *  Noise's two, which take big messages (up to 4 MB), so large groups still work. */
export const MARMOT_RELAYS = ['wss://nos.lol', 'wss://relay.primal.net', 'wss://relay.ditto.pub', 'wss://relay.eu.whitenoise.chat', 'wss://relay.us.whitenoise.chat']
/** Where join keys are looked for. */
const JOIN_KEY_RELAYS = [...MARMOT_RELAYS, 'wss://purplepag.es']
const LOOKUP_RELAYS = ['wss://purplepag.es', 'wss://nos.lol', 'wss://relay.primal.net']
/** File servers for voice notes in groups made here (the phones use the same two). */
const MEDIA_SERVERS = ['https://blossom.ditto.pub', 'https://nostr.download']
export const GROUP_PREFIX = 'mls:'
/** The line that stands for an invite you haven't said yes to. */
export const INVITE_PREFIX = 'invite:'
const CHAT_KIND = 9, REACTION_KIND = 7, DELETE_KIND = 5
const JOIN_KEY_KIND = 30443, OLD_JOIN_KEY_KIND = 443

export interface MarmotChat { id: string; direct: boolean; name: string; members: string[]; messages: Message[]; reactions: Reaction[] }

// MARK: Relays

/** NIP-42 login: as the user on their own inbox (it has to know whose wraps to give out), and with a
 *  throwaway key anywhere else, so delivering an invite doesn't tell the relay who sent it. */
let ownRelays = new Set<string>()
const throwaway = generateSecretKey()
const pool = new SimplePool({ enablePing: true, enableReconnect: true })
pool.automaticallyAuth = url => ownRelays.has(url.replace(/\/+$/, ''))
  ? (t => sign({ kind: t.kind, created_at: t.created_at, tags: t.tags, content: t.content }) as never)
  : (t => Promise.resolve(finalizeEvent(t, throwaway)) as never)
const clean = (relays: string[]) => [...new Set(relays.map(r => r.replace(/\/+$/, '')).filter(r => r.startsWith('wss://')))]

/** One relay's answer; rejects when it fails, so Marmot doesn't take "couldn't ask" for "nothing there". */
function ask(relay: string, filter: object): Promise<NostrEvent[]> {
  return new Promise((resolve, reject) => {
    const found: NostrEvent[] = []
    pool.subscribeEose([relay], filter as never, {
      maxWait: 10_000,
      onevent: e => { found.push(e as NostrEvent) },
      onclose: reasons => {
        const why = reasons[0]?.reason ?? ''
        if (why === 'closed automatically on eose' || why === 'closed by caller') resolve(found); else reject(new Error(why))
      },
    })
  })
}

const network: NostrNetworkInterface = {
  async publish(relays, event) {
    // Answers are keyed by the address exactly as Marmot asked for it.
    const asked = relays.filter(r => r.startsWith('wss://'))
    const urls = asked.map(r => r.replace(/\/+$/, ''))
    const settled = await Promise.allSettled(pool.publish(urls, event as never, { maxWait: 10_000 }))
    const out: Record<string, PublishResponse> = {}
    settled.forEach((r, i) => {
      const message = r.status === 'fulfilled' ? r.value : String(r.reason)
      out[asked[i]] = { from: asked[i], ok: r.status === 'fulfilled' && !message.startsWith('connection failure:'), message: message || undefined }
    })
    if (!Object.values(out).some(x => x.ok)) console.warn('[Marmot] no relay took kind', event.kind, Object.values(out).map(x => `${x.from}: ${x.message}`).join('; '))
    return out
  },
  async request(relays, filters) {
    const urls = clean(relays), list = Array.isArray(filters) ? filters : [filters]
    const answers = await Promise.allSettled(urls.flatMap(url => list.map(f => ask(url, f))))
    if (answers.length && answers.every(a => a.status === 'rejected')) throw (answers[0] as PromiseRejectedResult).reason
    const byId = new Map<string, NostrEvent>()
    for (const a of answers) if (a.status === 'fulfilled') for (const e of a.value) byId.set(e.id, e)
    return [...byId.values()] as never
  },
  subscription(relays, filters) {
    const urls = clean(relays), list = Array.isArray(filters) ? filters : [filters]
    return {
      subscribe(observer) {
        let open = list.length
        const subs = list.map(f => pool.subscribeMany(urls, f as never, {
          onevent: e => observer.next?.(e as never),
          onclose: () => { if (--open === 0) observer.complete?.() },
        }))
        return { unsubscribe: () => subs.forEach(s => s.close()) }
      },
    }
  },
  async getUserInboxRelays(pubkey) {
    if (pubkey === me()) return ownInbox()
    const inbox = await inboxRelays(pubkey)
    if (inbox.length) return inbox
    // No inbox list: their read relays, where most apps look too.
    const lists = await network.request(LOOKUP_RELAYS, { kinds: [10002], authors: [pubkey], limit: 3 })
    const newest = (lists as NostrEvent[]).filter(e => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at)[0]
    return newest ? getNip65Relays(newest as never, 'read').slice(0, 4) : MARMOT_RELAYS
  },
}

// MARK: Storing voice notes

type Sign = Parameters<typeof createBlossomMediaTransport>[0]['signer']
/** How one send is going: whether a server took the note, which refused, and which may see the user's own key. */
interface Storing { taken: boolean; refused: Set<string>; ownKey: Set<string> }

/** Stores voice notes with a key made for that one upload and then forgotten, so the media server can't
 *  tell whose note it is. As in `uploadPrivateNote`, the user's own key goes only to a server that
 *  answered and refused the one-time key, and only when no other server took the note. */
class NoteStore implements MediaBlobTransport {
  private readonly sends = new Map<number, Storing>()
  private count = 0
  private readonly oneTime = createBlossomMediaTransport({ signer: {
    getPublicKey: () => Promise.reject(new Error('Uploads have no owner')),
    signEvent: d => Promise.resolve(finalizeEvent({ kind: d.kind, created_at: d.created_at, tags: d.tags, content: d.content }, generateSecretKey())),
  } as Sign })
  private readonly own: MediaBlobTransport
  constructor(signer: Sign, private readonly account: string) { this.own = createBlossomMediaTransport({ signer }) }

  fetch: MediaBlobTransport['fetch'] = request => this.oneTime.fetch(request)

  upload: MediaBlobTransport['upload'] = async request => {
    const send = this.sends.get(request.maxBytes), server = request.baseUrl
    if (me() !== this.account) throw new Error('The account changed')
    const own = send?.ownKey.has(server) ?? false
    if (send?.ownKey.size && !own) throw new Error('This server is not asked again')
    try {
      const url = await (own ? this.own : this.oneTime).upload(request)
      if (send) send.taken = true
      return url
    } catch (e) {
      if (send && e instanceof MediaHttpError && (e.status === 401 || e.status === 403)) send.refused.add(server)
      throw e
    }
  }

  /** `run` sends the note with the size limit it's given. Marmot hands an upload nothing else that says
   *  which send it belongs to, so every send gets a limit of its own, far above any note's size. */
  async storing<T>(run: (maxBytes: number) => Promise<T>): Promise<T> {
    const ticket = MAX_MEDIA_BLOB_BYTES - (this.count++ % 1_000_000)
    const send: Storing = { taken: false, refused: new Set(), ownKey: new Set() }
    this.sends.set(ticket, send)
    try {
      return await run(ticket).catch(e => {
        if (send.taken || !send.refused.size) throw e
        send.ownKey = send.refused
        send.refused = new Set()
        return run(ticket)
      })
    } finally { this.sends.delete(ticket) }
  }
}

// MARK: The service

const toHex = (b: Uint8Array) => Array.from(b, x => x.toString(16).padStart(2, '0')).join('')
const tagValue = (tags: string[][], name: string) => tags.find(t => t[0] === name)?.[1]

class MarmotService {
  private client: MarmotClient | null = null
  private store: NoteStore | null = null
  private owner = ''
  private starting: Promise<void> | null = null
  private joinKeys = new Map<string, { yes: boolean; at: number }>()
  /** Which group each note is in, for hearts and playing. */
  private groupOf = new Map<string, string>()
  private directByPeer = new Map<string, string>()
  private changeTimer: ReturnType<typeof setTimeout> | null = null
  private stopInvites: AbortController | null = null
  /** Invites from people you don't know: shown in Requests, and joined only when you say so. */
  private waiting = new Map<string, { inviteId: string; chat: MarmotChat }>()
  /** Groups you chose to join or write to. */
  private chosen = new Set<string>()
  private reading: Promise<void> = Promise.resolve()
  onChange: (() => void) | null = null

  get ready() { return !!this.client && this.owner === me() }

  /** Signs in to Marmot with the user's account: makes sure a join key is out and invites are read. */
  start(): Promise<void> {
    const pk = me()
    if (!pk) { this.stop(); return Promise.resolve() }
    if (this.owner === pk && (this.client || this.starting)) return this.starting ?? Promise.resolve()
    this.stop()
    this.owner = pk
    this.starting = this.boot(pk).catch(e => { console.warn('[Marmot] start', e); if (this.owner === pk) this.stop() }).finally(() => { this.starting = null })
    return this.starting
  }

  private async boot(pk: string) {
    const idKey = `mp2.marmot.client.${pk}`
    let clientId = load<string>(idKey, '')
    if (!/^[0-9a-f]{64}$/.test(clientId)) { clientId = toHex(crypto.getRandomValues(new Uint8Array(32))); save(idKey, clientId) }
    const prefix = DB_PREFIX + pk
    await finishWipe()
    const signer: Sign = {
      getPublicKey: () => pk,
      signEvent: async d => {
        if (me() !== pk) throw new Error('The account changed')
        return await sign({ kind: d.kind, created_at: d.created_at, tags: d.tags, content: d.content }) as never
      },
      // Only ever with this account's key: after a switch the old client gets nothing.
      nip44: {
        encrypt: (p, t) => me() === pk ? encrypt44(p, t) : Promise.reject(new Error('The account changed')),
        decrypt: (p, t) => me() === pk ? decrypt44(p, t) : Promise.reject(new Error('The account changed')),
      },
    }
    const store = new NoteStore(signer, pk)
    const client = new MarmotClient({
      signer, network, clientId,
      mediaTransport: store,
      database: indexedDBDatabase({ prefix }),
      mediaCache: indexedDBMediaCache({ prefix }),
    })
    const inbox = clean(await ownInbox())
    if (this.owner !== pk) { client.dispose(); return }
    ownRelays = new Set(inbox)
    this.client = client
    this.store = store
    await client.groups.loadAll()
    client.groups.connectAll({ fallbackRelays: MARMOT_RELAYS })
    client.groups.on('ingestResult', () => this.changed())
    client.groups.on('joined', () => this.changed())
    await client.keyPackages.ensurePublished({ relays: MARMOT_RELAYS, client: 'MiniPod' })
      .catch(e => console.warn('[Marmot] join key', e))
    await client.invites.listen(inbox)
    this.stopInvites = new AbortController()
    void this.acceptInvites(client, this.stopInvites.signal)
    console.info('[Marmot] ready')
    this.changed()
  }

  stop() {
    this.stopInvites?.abort(); this.stopInvites = null
    this.client?.dispose(); this.client = null; this.store = null
    this.owner = ''
    this.groupOf.clear(); this.directByPeer.clear(); this.waiting.clear(); this.chosen.clear()
  }

  private changed() {
    if (this.changeTimer) return
    this.changeTimer = setTimeout(() => { this.changeTimer = null; this.onChange?.() }, 500)
  }

  blocked: (pk: string) => boolean = () => false
  /** Whether an invite is joined straight away: from someone you know, or to a group you said yes to.
   *  Joining connects to servers the inviter picked, so a stranger's invite waits in Requests. */
  wanted: (inviter: string, groupId: string) => boolean = () => false
  private async acceptInvites(client: MarmotClient, signal: AbortSignal) {
    try {
      for await (const _ of client.watchInvites({ signal })) { void _; await this.readInvites() }
    } catch (e) { if (!signal.aborted) console.warn('[Marmot] invites stopped', e) }
  }

  /** Goes through the waiting invites, one reading at a time: joins the wanted ones, lists the rest. */
  readInvites(): Promise<void> {
    const next = this.reading.then(() => this.readInvitesNow()).catch(e => console.warn('[Marmot] invites', e))
    this.reading = next
    return next
  }

  private async readInvitesNow() {
    const client = this.client
    if (!client) return
    const waiting: typeof this.waiting = new Map()
    let joined = false
    for (const invite of await client.invites.getUnread()) {
      if (this.client !== client) return
      // Read with the key on this device only: nothing is sent and no server is contacted.
      const about = await client.previewWelcome(invite)
      if (!about.groupId || this.blocked(invite.pubkey)) { await client.invites.markAsRead(invite.id); continue }
      const id = about.groupId
      if (!this.chosen.has(id) && !this.wanted(invite.pubkey, id)) {
        const name = about.group?.name.trim() ?? '', direct = !name, people = [invite.pubkey, this.owner]
        waiting.set(id, { inviteId: invite.id, chat: { id, direct, name, members: people, reactions: [], messages: [{
          id: INVITE_PREFIX + id, sender: invite.pubkey, participants: people,
          createdAt: Math.min(invite.created_at, Math.floor(Date.now() / 1000)), text: 'Invited you to a private chat',
          subject: name || undefined, groupId: direct ? undefined : GROUP_PREFIX + id, via: 'marmot',
        }] } })
        continue
      }
      try {
        const { group, replacementKeyPackage } = await client.joinGroupFromWelcome({ welcomeRumor: invite })
        console.info('[Marmot] joined', group.idStr.slice(0, 8))
        joined = true
        await group.selfUpdate().catch(() => undefined)
        if (!replacementKeyPackage) await client.keyPackages.ensurePublished({ relays: MARMOT_RELAYS, client: 'MiniPod' }).catch(() => undefined)
      } catch (e) { console.warn('[Marmot] join', e) }
      await client.invites.markAsRead(invite.id)
    }
    if (this.client !== client) return
    const news = joined || waiting.size !== this.waiting.size || [...waiting.keys()].some(k => !this.waiting.has(k))
    this.waiting = waiting
    if (news) this.changed()
  }

  /** Writing to a group that's still an invite joins it first. */
  private async join(groupId: string) {
    if (!this.waiting.has(groupId)) return
    this.chosen.add(groupId)
    await this.readInvites()
  }

  private running(): MarmotClient {
    if (!this.client || this.owner !== me()) throw new Error("Private groups aren't ready yet. Try again in a moment.")
    return this.client
  }

  // MARK: Reading

  /** Every chat the user is in, with its notes and hearts. */
  async chats(): Promise<MarmotChat[]> {
    const client = this.client
    if (!client || this.owner !== me()) return []
    const mine = this.owner
    const out: MarmotChat[] = []
    for (const group of await client.groups.loadAll()) {
      if (group.status !== 'active') continue
      const members = [...new Set([...group.info.members.pubkeys, mine])]
      const name = group.groupData?.name ?? ''
      const direct = members.length === 2 && !name.trim()
      if (direct) this.directByPeer.set(members.find(p => p !== mine)!, group.idStr)
      const rumors = await group.store.getTimeline({ kinds: [CHAT_KIND, REACTION_KIND, DELETE_KIND], limit: 400 }) as unknown as { id: string; pubkey: string; kind: number; created_at: number; tags: string[][]; content: string }[]
      const deleted = new Set(rumors.filter(r => r.kind === DELETE_KIND).flatMap(r => r.tags.filter(t => t[0] === 'e').map(t => r.pubkey + t[1])))
      const messages: Message[] = []
      const reactions: Reaction[] = []
      for (const r of rumors) {
        if (r.kind === REACTION_KIND) {
          const target = [...r.tags].reverse().find(t => t[0] === 'e')?.[1]
          if (target && !deleted.has(r.pubkey + r.id)) reactions.push({ id: r.id, sender: r.pubkey, target, content: r.content, createdAt: r.created_at })
          continue
        }
        if (r.kind !== CHAT_KIND || deleted.has(r.pubkey + r.id)) continue
        const m = this.toMessage(r, members, direct, name, group.idStr)
        if (m) messages.push(m)
      }
      messages.sort((a, b) => b.createdAt - a.createdAt)
      out.push({ id: group.idStr, direct, name, members, messages, reactions })
    }
    for (const { chat } of this.waiting.values()) if (!out.some(c => c.id === chat.id)) out.push(chat)
    return out
  }

  private toMessage(r: { id: string; pubkey: string; created_at: number; tags: string[][]; content: string }, members: string[], direct: boolean, name: string, gid: string): Message | null {
    if (!/^[0-9a-f]{64}$/.test(r.pubkey)) return null
    const imeta = r.tags.filter(t => t[0] === 'imeta')
    const field = (t: string[], key: string) => t.slice(1).find(v => v.startsWith(key + ' '))?.slice(key.length + 1)
    const audioAt = imeta.findIndex(t => (field(t, 'm') ?? '').startsWith('audio/'))
    const at = audioAt >= 0 ? audioAt : imeta.length ? 0 : -1
    const seconds = Number(tagValue(r.tags, 'duration'))
    const text = r.content.trim()
    if (at < 0 && !text) return null
    this.groupOf.set(r.id, gid)
    return {
      id: r.id, sender: r.pubkey, participants: [...new Set([...members, r.pubkey])], createdAt: r.created_at,
      text: at < 0 ? text : undefined,
      file: at < 0 ? undefined : { url: field(imeta[at], 'url') ?? field(imeta[at], 'locator')?.split(' ')[1] ?? '', mime: field(imeta[at], 'm'), key: '', nonce: '', duration: Number.isFinite(seconds) && seconds > 0 ? seconds : undefined, attachment: at },
      subject: direct ? undefined : name || undefined,
      groupId: direct ? undefined : GROUP_PREFIX + gid,
      via: 'marmot',
    }
  }

  // MARK: Choosing the way

  /** Whether this person can be reached with Marmot: they publish a join key. */
  async hasJoinKey(pubkey: string): Promise<boolean> {
    const known = this.joinKeys.get(pubkey)
    if (known && Date.now() - known.at < 30 * 60_000) return known.yes
    const found = await network.request(JOIN_KEY_RELAYS, { kinds: [JOIN_KEY_KIND, OLD_JOIN_KEY_KIND], authors: [pubkey], limit: 2 }).catch(() => null)
    if (!found) return false // couldn't check: NIP-17 this time, ask again next time
    const yes = (found as NostrEvent[]).some(e => e.pubkey === pubkey)
    this.joinKeys.set(pubkey, { yes, at: Date.now() })
    return yes
  }

  async everyoneHasJoinKey(people: string[]): Promise<boolean> {
    return people.length > 0 && (await Promise.all(people.map(p => this.hasJoinKey(p)))).every(Boolean)
  }

  directChat(peer: string): string | undefined { return this.directByPeer.get(peer) }

  /** Their newest join key this group can take. */
  private async joinKeyFor(group: MarmotGroup, pubkey: string): Promise<NostrEvent | null> {
    const lists = await network.request(LOOKUP_RELAYS, { kinds: [10002], authors: [pubkey], limit: 3 }).catch(() => [])
    const newest = (lists as NostrEvent[]).filter(e => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at)[0]
    const write = newest ? getNip65Relays(newest as never, 'write').slice(0, 6) : []
    const found = await network.request([...JOIN_KEY_RELAYS, ...write], { kinds: [JOIN_KEY_KIND], authors: [pubkey] }).catch(() => [])
    return (found as NostrEvent[]).filter(e => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at)
      .find(e => group.evaluateKeyPackage(e as never).eligible) ?? null
  }

  // MARK: Sending

  /** Makes a group (an unnamed one with one person is a direct chat) and invites everyone in it.
   *  Fails, leaving nothing behind, when nobody could be invited. */
  async createGroup(name: string, people: string[]): Promise<string> {
    const client = this.running()
    const group = await client.groups.create(name, { relays: MARMOT_RELAYS, mediaEndpoints: MEDIA_SERVERS })
    let added = 0
    for (const p of people) {
      const key = await this.joinKeyFor(group, p)
      if (!key) { console.warn('[Marmot] no join key for', p.slice(0, 8)); continue }
      try { await client.groups.invite(group.id, key as never); added++ } catch (e) { console.warn('[Marmot] invite', e) }
    }
    if (!added) { await client.groups.destroy(group.id).catch(() => undefined); throw new Error("Nobody could be added. Try again.") }
    this.changed()
    return group.idStr
  }

  /** The direct chat with this person, opened (and their invite sent) if there isn't one yet. */
  async startDirect(peer: string): Promise<string> {
    const known = this.directByPeer.get(peer)
    if (known) return known
    // Their own invite may be waiting: writing to them says yes to it.
    for (const [id, w] of this.waiting) if (w.chat.direct && w.chat.members[0] === peer) await this.join(id)
    await this.chats()
    const found = this.directByPeer.get(peer)
    if (found) return found
    const id = await this.createGroup('', [peer])
    this.directByPeer.set(peer, id)
    return id
  }

  /** Sends a voice note into a Marmot chat; returns the note's id. */
  async sendVoiceNote(groupId: string, audio: Blob, duration: number): Promise<string> {
    const client = this.running(), store = this.store!
    await this.join(groupId)
    const type = audio.type || 'audio/mp4'
    const ext = /mp4|m4a|aac/.test(type) ? 'm4a' : type.split('/')[1]?.split(';')[0] || 'webm'
    const sent = await store.storing(maxBytes => client.media.send(groupId, [{ data: audio, filename: `voice-note.${ext}`, type: type.split(';')[0] }],
      { maxBytes, tags: [['duration', String(Math.max(1, Math.round(duration)))]] }))
    if (!sent.results.some(r => Object.values(r.response).some(x => x.ok))) throw new Error("The note didn't reach the group. Try again.")
    this.groupOf.set(sent.messageId, groupId)
    this.changed()
    return sent.messageId
  }

  private async sendRumor(groupId: string, kind: number, tags: string[][], content: string): Promise<string | null> {
    const client = this.running()
    const base = { kind, pubkey: this.owner, created_at: Math.floor(Date.now() / 1000), tags, content }
    const rumor = { ...base, id: getEventHash(base) }
    const results = await client.groups.send(groupId, createApplicationMessageIntent(rumor as never))
    return results.some(r => Object.values(r.response).some(x => x.ok)) ? rumor.id : null
  }

  async sendText(groupId: string, text: string): Promise<boolean> {
    const client = this.running()
    await this.join(groupId)
    const results = await client.groups.send(groupId, createApplicationMessageIntent(createChatRumor({ pubkey: this.owner, content: text })))
    return results.some(r => Object.values(r.response).some(x => x.ok))
  }

  /** A heart on a note. Returns the heart's id, to take it back later. */
  async react(m: Message, emoji: string): Promise<string | null> {
    const gid = this.groupOf.get(m.id)
    if (!gid) return null
    const id = await this.sendRumor(gid, REACTION_KIND, [['e', m.id], ['p', m.sender], ['k', String(CHAT_KIND)]], emoji).catch(() => null)
    if (id) this.changed()
    return id
  }

  /** Takes a heart back: deletes it for everyone in the chat. */
  async unreact(reactionId: string, m: Message): Promise<boolean> {
    const gid = this.groupOf.get(m.id)
    if (!gid) return false
    const ok = !!await this.sendRumor(gid, DELETE_KIND, [['e', reactionId], ['k', String(REACTION_KIND)]], '').catch(() => null)
    if (ok) this.changed()
    return ok
  }

  /** Adds people to a Marmot group (their invites are sent here). True when everyone was added. */
  async invite(groupId: string, people: string[]): Promise<boolean> {
    const client = this.running()
    const group = await client.groups.get(groupId)
    let all = true
    for (const p of people) {
      const key = await this.joinKeyFor(group, p)
      if (!key) { all = false; continue }
      try { await client.groups.invite(group.id, key as never) } catch (e) { all = false; console.warn('[Marmot] invite', e) }
    }
    this.changed()
    return all
  }

  /** Leaves a Marmot group, so its other people see you went. */
  async leave(groupId: string) {
    const waiting = this.waiting.get(groupId)
    if (waiting) {
      // Never joined, so there's nobody to tell.
      this.waiting.delete(groupId)
      await this.running().invites.markAsRead(waiting.inviteId)
      this.changed()
      return
    }
    await this.running().groups.leave(groupId).catch(e => console.warn('[Marmot] leave', e))
    this.changed()
  }

  /** Downloads and decrypts a note's audio. Only when it's played, as with NIP-17 notes. */
  async download(m: Message): Promise<Blob> {
    const gid = this.groupOf.get(m.id)
    if (!gid) throw new Error("The voice note couldn't be found")
    const file = await this.running().media.download(gid, m.id, m.file?.attachment ?? 0)
    return new Blob([file.data as BlobPart], { type: m.file?.mime ?? file.attachment.mediaType ?? 'audio/mp4' })
  }

  groupOfNote(id: string) { return this.groupOf.get(id) }
}

export const marmot = new MarmotService()

// MARK: Deleting

const DB_PREFIX = 'mp2-marmot-'
/** Deletes the Marmot chats, their keys and their files from this browser: one account's, or
 *  everyone's. True when every one is gone. The list is deleted from directly, and also kept so a
 *  later start finishes the job if the page closes first or a database can't go yet. */
export async function wipeMarmot(pubkey = ''): Promise<boolean> {
  marmot.stop()
  const names = new Set<string>()
  for (const pk of pubkey ? [pubkey] : accounts()) for (const part of [':account', ':media']) names.add(DB_PREFIX + pk + part)
  try { for (const d of await indexedDB.databases()) if (d.name?.startsWith(DB_PREFIX + pubkey)) names.add(d.name) } catch { /* older browsers can't list them */ }
  return finishWipe([...names])
}

const accounts = () => { try { return Object.keys(localStorage).filter(k => k.startsWith('mp2.marmot.client.')).map(k => k.slice(18)) } catch { return [] } }
