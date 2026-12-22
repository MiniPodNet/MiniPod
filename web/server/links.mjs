// Short links (docs/invites.md): minipod.net/n/<code>#<key> and friends.
//
// Private links (n = voice note, g = group) are stored locked: the key is after the #, which browsers
// never send, so nothing here can open them. Each one is signed by whoever made it, so nobody can make
// a link in someone else's name; the apps check that signature again themselves.
// Public links (c = clip, p = person) only point at things that are public already. Their code comes
// from what they point at, so the same clip always has the same link and nobody can change it.

import { createHash, timingSafeEqual } from 'node:crypto'
import { isPublicRelayUrl, isSignedEvent } from './untrusted.mjs'

export const NOTE_DAYS = 7
const DAY = 86_400_000
// Strings only: a pattern alone would also accept a list holding one matching string.
const isHex64 = (v) => typeof v === 'string' && /^[0-9a-f]{64}$/.test(v)
const BODY = /^[A-Za-z0-9_-]{40,1024}$/
export const CODE = /^[0-9A-Za-z]{11}$/
const MAX_REQUEST_BYTES = 8 * 1024
const AUTH_WINDOW_S = 300
const ALPHABET = '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz'

const sha256 = (text) => createHash('sha256').update(text).digest('hex')
const only = (object, keys) => object && typeof object === 'object' && !Array.isArray(object) && Object.keys(object).every((k) => keys.includes(k))

/** 11 characters (65 bits) made from a fingerprint: far too many to try them all. */
export function codeFor(text) {
  let n = BigInt(`0x${sha256(`minipod-link:${text}`).slice(0, 24)}`)
  let out = ''
  for (let i = 0; i < 11; i++) { out += ALPHABET[Number(n % 62n)]; n /= 62n }
  return out
}

/** What the maker signs: everything the server keeps, so none of it can be swapped. */
export const signedText = (kind, body, off) => sha256(`${kind}.${body}.${off}`)

/** -> { code, record } or null when anything about the request is wrong. */
export function readNewLink(input, { origin, now = Date.now() }) {
  if (input?.kind === 'c') {
    if (!only(input, ['kind', 'id', 'author', 'eventKind', 'relays'])) return null
    const { id, author, eventKind, relays = [] } = input
    if (!isHex64(id) || !isHex64(author) || !Number.isInteger(eventKind) || eventKind < 0 || eventKind > 65535) return null
    if (!Array.isArray(relays) || relays.length > 8 || !relays.every((r) => typeof r === 'string')) return null
    const hints = [...new Set(relays.filter(isPublicRelayUrl))].slice(0, 4).sort()
    const record = { kind: 'c', id, author, eventKind, relays: hints }
    return { code: codeFor(JSON.stringify(['c', id, author, eventKind, hints])), record }
  }
  if (input?.kind === 'p') {
    if (!only(input, ['kind', 'pubkey']) || !isHex64(input.pubkey)) return null
    return { code: codeFor(JSON.stringify(['p', input.pubkey])), record: { kind: 'p', pubkey: input.pubkey } }
  }
  if (input?.kind !== 'n' && input?.kind !== 'g') return null
  if (!only(input, ['kind', 'body', 'off', 'auth'])) return null
  const { kind, body, off, auth } = input
  if (typeof body !== 'string' || !BODY.test(body) || !isHex64(off)) return null
  if (!isSignedEvent(auth) || auth.kind !== 27235 || auth.content !== '' || auth.tags.length > 6) return null
  if (Math.abs(auth.created_at - now / 1000) > AUTH_WINDOW_S) return null
  const tag = (name) => { const all = auth.tags.filter((t) => t[0] === name); return all.length === 1 ? all[0][1] : null }
  if (tag('u') !== `${origin}/api/links` || tag('method') !== 'POST' || tag('payload') !== signedText(kind, body, off)) return null
  const clean = Object.fromEntries(['id', 'pubkey', 'created_at', 'kind', 'tags', 'content', 'sig'].map((k) => [k, auth[k]]))
  return {
    // From the signed request, so sending the same one twice makes one link, and a closed one stays closed.
    code: codeFor(auth.id), maker: auth.pubkey,
    record: { kind, body, off, auth: JSON.stringify(clean), pubkey: auth.pubkey, ...(kind === 'n' ? { expires: now + NOTE_DAYS * DAY } : {}) },
  }
}

export const isOpen = (record, now = Date.now()) => !record.gone && !(record.expires && record.expires <= now)

/** What the apps get. */
const shown = (r) => r.kind === 'c' ? { kind: 'c', id: r.id, author: r.author, eventKind: r.eventKind, relays: r.relays }
  : r.kind === 'p' ? { kind: 'p', pubkey: r.pubkey }
    : { kind: r.kind, body: r.body, off: r.off, auth: JSON.parse(r.auth), ...(r.expires ? { expires: Math.floor(r.expires / 1000) } : {}) }

// ---------------------------------------------------------------------------
// Where links are kept
// ---------------------------------------------------------------------------

/** For tests and trying things out: forgotten when the server stops. */
export function memoryStore() {
  const all = new Map()
  return {
    async get(code) { return all.get(code) ?? null },
    async create(code, record) { if (all.has(code)) return false; all.set(code, record); return true },
    async replace(code, record) { all.set(code, record) },
  }
}

/** Firestore over its web address, with the server's own Google identity. No keys are kept. */
export function firestoreStore({ project, collection = 'links', fetcher = fetch }) {
  const base = `https://firestore.googleapis.com/v1/projects/${project}/databases/(default)/documents/${collection}`
  let token = null
  const authorization = async () => {
    if (!token || token.until < Date.now()) {
      const r = await fetcher('http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token',
        { headers: { 'Metadata-Flavor': 'Google' }, signal: AbortSignal.timeout(3000) })
      if (!r.ok) throw new Error(`no server identity (${r.status})`)
      const d = await r.json()
      token = { value: d.access_token, until: Date.now() + (d.expires_in - 60) * 1000 }
    }
    return { Authorization: `Bearer ${token.value}`, 'Content-Type': 'application/json' }
  }
  // One text field holds the link; `expireAt` is for Firestore's own clean-up of old ones.
  const fields = (record) => JSON.stringify({ fields: {
    link: { stringValue: JSON.stringify(record) },
    ...(record.expires ? { expireAt: { timestampValue: new Date(record.expires).toISOString() } } : {}),
  } })
  const call = async (url, options = {}) => fetcher(url, { ...options, headers: await authorization(), signal: AbortSignal.timeout(6000) })
  return {
    async get(code) {
      const r = await call(`${base}/${code}`)
      if (r.status === 404) return null
      if (!r.ok) throw new Error(`links storage: ${r.status}`)
      return JSON.parse((await r.json()).fields.link.stringValue)
    },
    async create(code, record) {
      const r = await call(`${base}?documentId=${code}`, { method: 'POST', body: fields(record) })
      if (r.status === 409) return false
      if (!r.ok) throw new Error(`links storage: ${r.status}`)
      return true
    },
    async replace(code, record) {
      const r = await call(`${base}/${code}`, { method: 'PATCH', body: fields(record) })
      if (!r.ok) throw new Error(`links storage: ${r.status}`)
    },
  }
}

// ---------------------------------------------------------------------------
// Limits
// ---------------------------------------------------------------------------

/** Counts per key in fixed windows, in memory only: addresses are never written anywhere. */
export function limiter(max, windowMs, maxKeys = 20_000) {
  let counts = new Map()
  let started = Date.now()
  return (key, now = Date.now()) => {
    if (now - started >= windowMs || counts.size > maxKeys) { counts = new Map(); started = now }
    const n = (counts.get(key) ?? 0) + 1
    counts.set(key, n)
    return n <= max
  }
}

/** Google's front adds the real address last; anything before it was written by the caller. */
export function clientAddress(req, hops = Number(process.env.TRUSTED_HOPS) || 1) {
  const chain = String(req.headers['x-forwarded-for'] ?? '').split(',').map((s) => s.trim()).filter(Boolean)
  const address = chain.at(-hops) || req.socket.remoteAddress || ''
  // One home or phone has a whole /64 of IPv6 addresses.
  return address.includes(':') && !address.startsWith('::ffff:') ? address.split(':').slice(0, 4).join(':') : address
}

// ---------------------------------------------------------------------------
// /api/links
// ---------------------------------------------------------------------------

async function readJson(req) {
  let size = 0
  const parts = []
  for await (const part of req) {
    size += part.length
    if (size > MAX_REQUEST_BYTES) return undefined
    parts.push(part)
  }
  try { return JSON.parse(Buffer.concat(parts).toString('utf8')) } catch { return null }
}

export function linksApi({ store, origin }) {
  const reads = limiter(240, 60_000)
  const making = limiter(60, 3_600_000)
  const makers = limiter(60, 86_400_000)
  const closing = limiter(120, 3_600_000)
  const everyone = limiter(5000, 3_600_000)

  const answer = (res, status, value) => {
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff',
      ...(status === 429 ? { 'Retry-After': '60' } : {}),
    })
    res.end(value === undefined ? '' : JSON.stringify(value))
  }

  /** The link, or null when there's none, or { gone: true } when it's closed or over. */
  async function find(code) {
    if (!CODE.test(code)) return null
    const record = await store.get(code)
    if (!record) return null
    return isOpen(record) ? record : { kind: record.kind, gone: true }
  }

  async function handle(req, res, pathname) {
    const who = clientAddress(req)
    const code = pathname.slice('/api/links'.length).replace(/^\//, '')
    try {
      if (req.method === 'GET' && code) {
        if (!reads(who)) return answer(res, 429, { error: 'slow down' })
        const record = await find(code)
        if (!record) return answer(res, 404, { error: 'not found' })
        return record.gone ? answer(res, 410, { error: 'closed' }) : answer(res, 200, shown(record))
      }
      if (req.method === 'POST' && !code) {
        // Never sent by a plain web form on another site.
        if (!/^application\/json\b/.test(req.headers['content-type'] ?? '')) return answer(res, 415, { error: 'json only' })
        if (!making(who) || !everyone('all')) return answer(res, 429, { error: 'slow down' })
        const input = await readJson(req)
        if (input === undefined) return answer(res, 413, { error: 'too big' })
        const made = readNewLink(input, { origin })
        if (!made) return answer(res, 400, { error: 'not a link' })
        if (made.maker && !makers(made.maker)) return answer(res, 429, { error: 'slow down' })
        if (!(await store.create(made.code, made.record))) {
          // The same link again is fine. One that was closed can't be brought back.
          const there = await find(made.code)
          if (!there || there.gone) return answer(res, 409, { error: 'closed' })
        }
        return answer(res, 201, { code: made.code })
      }
      if (req.method === 'DELETE' && CODE.test(code)) {
        if (!closing(who)) return answer(res, 429, { error: 'slow down' })
        const input = await readJson(req)
        const record = await store.get(code)
        // Closing one needs the secret only its maker has. The same answer for "no such link" and "wrong secret".
        const key = isHex64(input?.key) ? input.key : ''
        if (!record?.off || !key || !timingSafeEqual(Buffer.from(sha256(key)), Buffer.from(record.off))) {
          return record?.gone ? answer(res, 204) : answer(res, 404, { error: 'not found' })
        }
        // The locked part goes now. A small "closed" marker stays a month, so the page can say so.
        await store.replace(code, { kind: record.kind, gone: true, expires: Date.now() + 30 * DAY })
        return answer(res, 204)
      }
      return answer(res, 405, { error: 'not allowed' })
    } catch (error) {
      console.error('[links]', error.message)
      return answer(res, 503, { error: 'try again' })
    }
  }

  return { handle, find, allowRead: (req) => reads(clientAddress(req)) }
}
