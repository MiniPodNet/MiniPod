// The relay list, and the shared pool. Keeps the key and shape the web app has always used.
import { isAllowedRelay, normalizeRelay } from './nostr'
import { RelayPool } from './pool'
import { load, save } from './storage'

const KEY = 'nostr_relays'
const MIGRATION_KEY = 'mp2.relays.2026-11'

/** Six relays run by six different operators, as in the iPhone and Android apps. */
export const DEFAULT_RELAYS = [
  'wss://relay.nostr.net', 'wss://relay.primal.net', 'wss://relay.damus.io',
  'wss://nos.lol', 'wss://relay.ditto.pub', 'wss://nostr.mom',
]
/** Hold the MiniPicks clips; always used, so the default feed can't go empty. */
export const MINIPICKS_RELAYS = ['wss://relay.nostr.net', 'wss://relay.ditto.pub', 'wss://relay.primal.net', 'wss://nos.lol']
const DEAD = ['wss://relay.nostr.band', 'wss://relay.snort.social', 'wss://noornode.nostr1.com', 'wss://relay.twominutes.app']
export const SEARCH_RELAYS = ['wss://relay.ditto.pub', 'wss://nostr.wine', 'wss://search.nos.today']
/** Relays that collect everyone's profile and follow list, asked when the ones in use have none. */
export const INDEX_RELAYS = ['wss://purplepag.es', 'wss://indexer.coracle.social']
export const SIGNER_RELAYS = ['wss://relay.primal.net', 'wss://nos.lol', 'wss://relay.ditto.pub']

export function getRelays(): string[] {
  const stored = load<Record<string, boolean> | null>(KEY, null)
  let urls = stored && typeof stored === 'object' ? Object.entries(stored).filter(([, on]) => on).map(([u]) => normalizeRelay(u)) : []
  if (!load(MIGRATION_KEY, false)) {
    // Relays that no longer answer are dropped; someone's own choices stay.
    const kept = urls.filter(u => !DEAD.includes(u))
    const changed = kept.length !== urls.length || !urls.length
    urls = changed ? [...new Set([...kept, ...DEFAULT_RELAYS])] : kept
    setStored(urls)
    save(MIGRATION_KEY, true)
  }
  return urls.filter(isAllowedRelay).length ? urls.filter(isAllowedRelay) : DEFAULT_RELAYS
}

const setStored = (urls: string[]) => save(KEY, Object.fromEntries(urls.map(u => [u, true])))

export const pool = new RelayPool([...getRelays(), ...MINIPICKS_RELAYS])

export function setRelays(urls: string[]) {
  setStored(urls)
  pool.setRelays([...urls, ...MINIPICKS_RELAYS])
}

let search: RelayPool | null = null
/** Relays that answer text search (NIP-50). Opened the first time someone searches. */
export const searchPool = () => (search ??= new RelayPool(SEARCH_RELAYS))
