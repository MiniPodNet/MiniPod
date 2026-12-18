// The relay pool. One connection per relay, shared by every query and live subscription.
// Mirrors iOS RelayPool: a query is released once most relays have answered, plus a short grace
// period, because relays that hold nothing answer first.
import { hostOf, matches, normalizeRelay, type Filter, type NostrEvent } from './nostr'
import { verify } from './verify'

const QUORUM_GRACE_MS = 600

interface Sub {
  id: string
  filters: Filter[]
  hosts?: Set<string>
  onEvent: (event: NostrEvent, relay: Relay) => void
  onEnd?: (relay: Relay, answered: boolean) => void
}

class Relay {
  ws: WebSocket | null = null
  open = false
  private retry = 0
  private timer: ReturnType<typeof setTimeout> | undefined
  private closed = false
  /** Reconnecting forever to a dead relay wastes battery, so waits grow to a minute. */
  constructor(readonly url: string, private pool: RelayPool) { this.connect() }

  connect() {
    if (this.closed || this.ws) return
    clearTimeout(this.timer)
    let ws: WebSocket
    try { ws = new WebSocket(this.url) } catch { return this.lost() }
    this.ws = ws
    const slow = setTimeout(() => { if (!this.open) ws.close() }, 9000)
    ws.onopen = () => {
      clearTimeout(slow)
      this.open = true
      this.retry = 0
      this.pool.relayOpened(this)
    }
    ws.onmessage = m => { if (typeof m.data === 'string') this.pool.relayMessage(this, m.data) }
    ws.onclose = () => { clearTimeout(slow); if (this.ws === ws) this.lost() }
    ws.onerror = () => { try { ws.close() } catch { /* already closed */ } }
  }

  private lost() {
    this.ws = null
    this.open = false
    this.pool.relayLost(this)
    if (this.closed) return
    const wait = Math.min(60_000, 1000 * 2 ** this.retry++) * (0.8 + Math.random() * 0.4)
    this.timer = setTimeout(() => this.connect(), wait)
  }

  send(message: unknown[]) { if (this.open) try { this.ws?.send(JSON.stringify(message)) } catch { /* closing */ } }

  /** After the phone wakes up, a socket can look open and be dead. */
  nudge() { if (!this.open && !this.ws) { this.retry = 0; this.connect() } }

  close() {
    this.closed = true
    clearTimeout(this.timer)
    this.ws?.close()
    this.ws = null
    this.open = false
  }
}

export interface QueryOptions {
  timeout?: number
  /** Share of relays that must answer before the result is released. */
  quorum?: number
  /** Only these relays (by host). */
  hosts?: Iterable<string>
  /** Drops events before their signature is checked (a scan keeps a handful out of hundreds). */
  keep?: (event: NostrEvent) => boolean
}

export interface QueryResult {
  events: NostrEvent[]
  /** True when enough relays finished answering, so "nothing" really means nothing. */
  complete: boolean
  /** Enough to replace a whole list with: most relays that are reachable answered, and at least half
   *  of all. (A relay that's down doesn't count against it.) */
  sure: boolean
}

export class RelayPool {
  private relays = new Map<string, Relay>()
  private subs = new Map<string, Sub>()
  private counter = 0
  private acks = new Map<string, (relay: Relay, ok: boolean) => void>()
  private recent: { event: NostrEvent; at: number }[] = []
  private listeners = new Set<() => void>()
  private prefix = Math.random().toString(36).slice(2, 7)

  constructor(urls: string[] = []) {
    this.setRelays(urls)
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', () => { if (!document.hidden) this.nudge() })
      window.addEventListener('online', () => this.nudge())
    }
  }

  private nudge() { for (const r of this.relays.values()) r.nudge() }

  setRelays(urls: string[]) {
    const wanted = new Set(urls.map(normalizeRelay))
    for (const [url, relay] of this.relays) if (!wanted.has(url)) { relay.close(); this.relays.delete(url) }
    for (const url of wanted) if (!this.relays.has(url)) this.relays.set(url, new Relay(url, this))
    this.changed()
  }

  close() { for (const r of this.relays.values()) r.close(); this.relays.clear(); this.subs.clear() }

  get hosts(): Set<string> { return new Set([...this.relays.keys()].map(hostOf)) }
  get urls(): string[] { return [...this.relays.keys()] }
  get connectedCount(): number { return [...this.relays.values()].filter(r => r.open).length }
  isConnected(url: string): boolean { return this.relays.get(normalizeRelay(url))?.open ?? false }
  onChange(listener: () => void) { this.listeners.add(listener); return () => { this.listeners.delete(listener) } }
  private changed() { for (const l of this.listeners) l() }

  // MARK: Relay callbacks

  relayOpened(relay: Relay) {
    for (const sub of this.subs.values()) this.sendReq(sub, relay)
    // Anything sent while this relay was away, so deletions and posts reach it too.
    const cutoff = Date.now() - 120_000
    this.recent = this.recent.filter(r => r.at > cutoff)
    for (const { event } of this.recent) relay.send(['EVENT', event])
    this.changed()
  }

  relayLost(relay: Relay) {
    for (const sub of this.subs.values()) if (this.applies(sub, relay)) sub.onEnd?.(relay, false)
    this.changed()
  }

  relayMessage(relay: Relay, data: string) {
    let m: unknown
    try { m = JSON.parse(data) } catch { return }
    if (!Array.isArray(m)) return
    const id = String(m[1] ?? '')
    switch (m[0]) {
      case 'EVENT': {
        // Only events that fit the request count: a relay can send anything.
        const sub = this.subs.get(id), event = m[2] as NostrEvent | undefined
        if (sub && event && Array.isArray(event.tags) && sub.filters.some(f => matches(f, event))) sub.onEvent(event, relay)
        break
      }
      case 'EOSE': this.subs.get(id)?.onEnd?.(relay, true); break
      case 'CLOSED': this.subs.get(id)?.onEnd?.(relay, false); break
      case 'OK': this.acks.get(id)?.(relay, m[2] === true || String(m[3] ?? '').startsWith('duplicate')); break
    }
  }

  private applies(sub: Sub, relay: Relay) { return !sub.hosts || sub.hosts.has(hostOf(relay.url)) }
  private sendReq(sub: Sub, relay: Relay) { if (this.applies(sub, relay)) relay.send(['REQ', sub.id, ...sub.filters]) }

  private addSub(sub: Omit<Sub, 'id'>): string {
    const id = `${this.prefix}${++this.counter}`
    const full = { ...sub, id }
    this.subs.set(id, full)
    for (const relay of this.relays.values()) if (relay.open) this.sendReq(full, relay)
    return id
  }

  private dropSub(id: string) {
    const sub = this.subs.get(id)
    if (!sub) return
    this.subs.delete(id)
    for (const relay of this.relays.values()) if (this.applies(sub, relay)) relay.send(['CLOSE', id])
  }

  // MARK: Queries

  async query(filters: Filter[], options: QueryOptions = {}): Promise<NostrEvent[]> {
    return (await this.queryStatus(filters, options)).events
  }

  queryStatus(filters: Filter[], { timeout = 5000, quorum = 0.8, hosts, keep }: QueryOptions = {}): Promise<QueryResult> {
    return new Promise(resolve => {
      const hostSet = hosts ? new Set(hosts) : undefined
      const targets = [...this.relays.values()].filter(r => !hostSet || hostSet.has(hostOf(r.url)))
      if (!targets.length) return resolve({ events: [], complete: false, sure: false })
      const need = Math.max(1, Math.ceil(targets.length * quorum))
      const found = new Map<string, NostrEvent>()
      const seen = new Set<string>()
      const checks: Promise<unknown>[] = []
      const answered = new Set<Relay>()
      const failed = new Set<Relay>()
      let finished = false
      let grace: ReturnType<typeof setTimeout> | undefined

      const finish = async () => {
        if (finished) return
        finished = true
        clearTimeout(cap)
        clearTimeout(grace)
        this.dropSub(id)
        await Promise.all(checks)
        const reachable = targets.filter(r => answered.has(r) || (r.open && !failed.has(r))).length
        const sure = answered.size > 0 && answered.size >= Math.ceil(reachable * 0.8) && answered.size * 2 >= targets.length
        resolve({ events: [...found.values()], complete: answered.size >= need, sure })
      }

      const id = this.addSub({
        filters,
        hosts: hostSet,
        onEvent: event => {
          if (finished || !event || typeof event.id !== 'string' || seen.has(event.id)) return
          if (!Array.isArray(event.tags) || typeof event.content !== 'string') return
          if (keep && !keep(event)) return
          seen.add(event.id)
          // Another copy may be genuine if this one isn't, so a forged one is forgotten.
          checks.push(verify(event).then(ok => { if (ok) found.set(event.id, event); else seen.delete(event.id) }))
        },
        onEnd: (relay, ok) => {
          if (ok) { answered.add(relay); failed.delete(relay) } else failed.add(relay)
          if (answered.size + failed.size >= targets.length) return void finish()
          if (answered.size >= need && !grace) grace = setTimeout(finish, QUORUM_GRACE_MS)
        },
      })
      const cap = setTimeout(finish, timeout)
    })
  }

  // MARK: Live

  subscribe(filters: Filter[], onEvent: (event: NostrEvent) => void, options: { hosts?: Iterable<string>; keep?: (e: NostrEvent) => boolean } = {}): () => void {
    const seen = new Set<string>()
    const id = this.addSub({
      filters,
      hosts: options.hosts ? new Set(options.hosts) : undefined,
      onEvent: event => {
        if (!event || typeof event.id !== 'string' || seen.has(event.id) || !Array.isArray(event.tags)) return
        if (options.keep && !options.keep(event)) return
        seen.add(event.id)
        if (seen.size > 3000) seen.clear()
        verify(event).then(ok => { if (ok && this.subs.has(id)) onEvent(event) })
      },
    })
    return () => this.dropSub(id)
  }

  // MARK: Publishing

  /** Sends to every relay. True once one of them says it kept the event. */
  publish(event: NostrEvent, timeout = 10_000): Promise<boolean> {
    this.recent.push({ event, at: Date.now() })
    return new Promise(resolve => {
      const targets = new Set(this.relays.values())
      const refused = new Set<Relay>()
      const done = (ok: boolean) => { clearTimeout(cap); this.acks.delete(event.id); resolve(ok) }
      const cap = setTimeout(() => done(false), timeout)
      this.acks.set(event.id, (relay, ok) => {
        if (ok) return done(true)
        refused.add(relay)
        if (refused.size >= targets.size) done(false)
      })
      for (const relay of targets) relay.send(['EVENT', event])
    })
  }
}
