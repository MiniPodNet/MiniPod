// Small wrappers around localStorage that never throw (private mode, full storage).

export function load<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key)
    return raw === null ? fallback : (JSON.parse(raw) as T)
  } catch { return fallback }
}

export function save(key: string, value: unknown) {
  try { localStorage.setItem(key, JSON.stringify(value)) } catch { /* full or private */ }
}

export function loadText(key: string): string {
  try { return localStorage.getItem(key) ?? '' } catch { return '' }
}

export function saveText(key: string, value: string) {
  try { if (value) localStorage.setItem(key, value); else localStorage.removeItem(key) } catch { /* private */ }
}

/** A list of ids kept on this device and mirrored in memory, since lists check it for every row.
 *  Each account has its own: `useAccount` switches every list to the account in use. */
export class IdStore {
  private ids: Set<string>
  private listeners = new Set<() => void>()
  private key: string
  version = 0
  private static all: IdStore[] = []

  constructor(private base: string, private max = 1000) {
    this.key = base
    this.ids = new Set()
    IdStore.all.push(this)
  }

  /** Switches every list to this account's (none when signed out). A list kept from before lists were
   *  each account's own goes to the only account on this browser; with several it's left unused. */
  static useAccount(pubkey: string, onlyAccount: boolean) {
    for (const s of IdStore.all) {
      s.key = pubkey ? `${s.base}.${pubkey}` : ''
      if (pubkey && onlyAccount) {
        const old = load<string[] | null>(s.base, null)
        if (old) { save(s.key, [...new Set([...load<string[]>(s.key, []), ...old])].slice(-s.max)); try { localStorage.removeItem(s.base) } catch { /* private */ } }
      }
      s.ids = new Set(s.key ? load<string[]>(s.key, []) : [])
      s.notify()
    }
  }

  /** Every account's copy of every list, when everything is deleted. */
  static wipeAll() {
    try { for (const k of Object.keys(localStorage)) if (IdStore.all.some(s => k === s.base || k.startsWith(s.base + '.'))) localStorage.removeItem(k) } catch { /* private */ }
    for (const s of IdStore.all) { s.ids = new Set(); s.notify() }
  }

  has(id: string) { return this.ids.has(id) }
  get all(): string[] { return [...this.ids] }
  get size() { return this.ids.size }

  add(id: string) { if (!this.ids.has(id)) { this.ids.add(id); this.write() } }
  remove(id: string) { if (this.ids.delete(id)) this.write() }
  clear() { this.ids.clear(); try { if (this.key) localStorage.removeItem(this.key) } catch { /* private */ } this.notify() }

  private write() {
    if (this.ids.size > this.max) this.ids = new Set([...this.ids].slice(-this.max))
    if (this.key) save(this.key, [...this.ids])
    this.notify()
  }

  private notify() { this.version++; for (const l of this.listeners) l() }
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener) } }
  snapshot = () => this.version
}
