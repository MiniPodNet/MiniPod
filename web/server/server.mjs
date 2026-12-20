// MiniPod web server for Cloud Run.
//
// Replaces `serve -s dist`: same static-SPA behavior, plus per-clip Open Graph
// tags on /clip/<nevent|note|hex>. Crawlers (Twitter/Telegram/Discord/SN) don't
// execute JS, so link previews only work if the meta tags are in the HTML we
// send — this server resolves the clip event from its relay hints and swaps
// the og:defaults block in index.html before responding. What relays send back
// is checked first (server/untrusted.mjs). Invites (/u/<npub>) get the inviter's
// name the same way, and the two /.well-known files that let phones open
// MiniPod from a link come from here too. Requires Node >= 22 (global
// WebSocket); the Dockerfile bundles this into one file with its one library.
//
// Run: node server/server.mjs   (expects ./dist next to the server dir, or
// set DIST_DIR; listens on $PORT, default 8080)

import { createServer } from 'node:http'
import { readFile, stat } from 'node:fs/promises'
import { extname, join, normalize, resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { isSignedEvent, safeRelayHints } from './untrusted.mjs'

const PORT = Number(process.env.PORT) || 8080
const DIST_DIR = resolve(process.env.DIST_DIR || join(dirname(fileURLToPath(import.meta.url)), '..', 'dist'))
const SITE_ORIGIN = process.env.SITE_ORIGIN || 'https://minipod.net'

const RELAY_QUERY_TIMEOUT_MS = 3500
const MAX_RELAYS_PER_LOOKUP = 6
const MAX_EVENTS_PER_RELAY = 20
const MAX_FRAME_CHARS = 512 * 1024
const CLIP_CACHE_TTL_MS = 10 * 60 * 1000
const CLIP_CACHE_MAX = 500

// Mirrors DefaultRelays in the iOS/Android apps and src/mp/core/relays.ts.
const DEFAULT_RELAYS = [
  'wss://relay.nostr.net',
  'wss://relay.ditto.pub',
  'wss://relay.primal.net',
  'wss://relay.damus.io',
  'wss://nos.lol',
  'wss://nostr.mom',
]

// Lets iPhones open these links in MiniPod (Apple team + bundle id).
const APPLE_APP_LINKS = JSON.stringify({
  applinks: {
    details: [{ appIDs: ['9AU6893FRB.net.minipod.ios'], components: [{ '/': '/clip/*' }, { '/': '/u/*' }, { '/': '/i/*' }] }],
  },
})
// Lets Android phones do the same: the certificates MiniPod is signed with. Google Play signs the
// store app with its own key, so its SHA-256 (Play Console → App integrity → App signing) has to be
// here too, or links keep opening the browser for people who installed from Play.
const ANDROID_CERTIFICATES = [
  'BE:A1:D7:23:B7:CC:F0:00:34:49:7E:4A:50:44:93:CE:62:C2:51:6E:54:05:5C:EC:2A:8A:51:07:86:B2:17:7A', // upload key
  'F8:BF:69:82:2C:12:81:C3:67:B5:53:B2:8D:84:40:89:E5:CE:20:3A:ED:22:4E:0D:C2:D2:28:6D:A0:13:1C:04', // Google Play app signing key
  ...(process.env.ANDROID_PLAY_CERTIFICATE ? [process.env.ANDROID_PLAY_CERTIFICATE] : []),
]
const ANDROID_APP_LINKS = JSON.stringify([{
  relation: ['delegate_permission/common.handle_all_urls'],
  target: { namespace: 'android_app', package_name: 'net.minipod.android', sha256_cert_fingerprints: ANDROID_CERTIFICATES },
}])

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.avif': 'image/avif',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.mp3': 'audio/mpeg',
  '.m4a': 'audio/mp4',
  '.wav': 'audio/wav',
  '.ogg': 'audio/ogg',
  '.wasm': 'application/wasm',
  '.map': 'application/json',
  '.txt': 'text/plain; charset=utf-8',
}

// ---------------------------------------------------------------------------
// NIP-19 decoding (bech32 + nevent TLV), self-contained.
// ---------------------------------------------------------------------------

const BECH32_CHARSET = 'qpzry9x8gf2tvdw0s3jn54khce6mua7l'

function bech32Polymod(values) {
  const GEN = [0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3]
  let chk = 1
  for (const v of values) {
    const b = chk >>> 25
    chk = ((chk & 0x1ffffff) << 5) ^ v
    for (let i = 0; i < 5; i++) {
      if ((b >>> i) & 1) chk ^= GEN[i]
    }
  }
  return chk >>> 0
}

function bech32HrpExpand(hrp) {
  const out = []
  for (const c of hrp) out.push(c.charCodeAt(0) >>> 5)
  out.push(0)
  for (const c of hrp) out.push(c.charCodeAt(0) & 31)
  return out
}

function bech32Decode(str) {
  const lower = str.toLowerCase()
  const sep = lower.lastIndexOf('1')
  if (sep < 1) throw new Error('no separator')
  const hrp = lower.slice(0, sep)
  const dataPart = lower.slice(sep + 1)
  if (dataPart.length < 6) throw new Error('too short')
  const data = []
  for (const c of dataPart) {
    const v = BECH32_CHARSET.indexOf(c)
    if (v === -1) throw new Error('invalid character')
    data.push(v)
  }
  if (bech32Polymod([...bech32HrpExpand(hrp), ...data]) !== 1) throw new Error('bad checksum')
  return { hrp, words: data.slice(0, -6) }
}

function convertBits(words) {
  // 5 -> 8, no padding
  let acc = 0
  let bits = 0
  const out = []
  for (const w of words) {
    acc = (acc << 5) | w
    bits += 5
    while (bits >= 8) {
      bits -= 8
      out.push((acc >>> bits) & 0xff)
    }
  }
  if (bits >= 5 || ((acc << (8 - bits)) & 0xff) !== 0) throw new Error('bad padding')
  return Uint8Array.from(out)
}

const bytesToHex = (bytes) => [...bytes].map((b) => b.toString(16).padStart(2, '0')).join('')

// -> { id, relays: [], author?, kind? } or null
function decodeClipIdentifier(identifier) {
  const trimmed = identifier.trim().replace(/^nostr:/, '')
  if (/^[0-9a-f]{64}$/i.test(trimmed)) {
    return { id: trimmed.toLowerCase(), relays: [] }
  }
  try {
    const { hrp, words } = bech32Decode(trimmed)
    const bytes = convertBits(words)
    if (hrp === 'note' && bytes.length === 32) {
      return { id: bytesToHex(bytes), relays: [] }
    }
    if (hrp !== 'nevent') return null
    const pointer = { id: null, relays: [] }
    for (let i = 0; i + 2 <= bytes.length; ) {
      const type = bytes[i]
      const len = bytes[i + 1]
      const value = bytes.slice(i + 2, i + 2 + len)
      if (value.length !== len) break
      if (type === 0 && len === 32) pointer.id = bytesToHex(value)
      else if (type === 1) pointer.relays.push(new TextDecoder().decode(value))
      else if (type === 2 && len === 32) pointer.author = bytesToHex(value)
      else if (type === 3 && len === 4) pointer.kind = (value[0] << 24) | (value[1] << 16) | (value[2] << 8) | value[3]
      i += 2 + len
    }
    return pointer.id ? pointer : null
  } catch {
    return null
  }
}

// ---------------------------------------------------------------------------
// Relay queries
// ---------------------------------------------------------------------------

// Opens each relay, sends REQ, resolves with the first event that is what was asked for and is
// really signed by its author. Anything else a relay sends is ignored, so one bad relay can't
// put words in someone's link preview, or stop a good relay from answering.
function fetchFirstEvent(relays, filter, timeoutMs) {
  const isWanted = (event) => (!filter.ids || filter.ids.includes(event?.id))
    && (!filter.authors || filter.authors.includes(event?.pubkey))
    && (!filter.kinds || filter.kinds.includes(event?.kind))
    && isSignedEvent(event)
  return new Promise((resolveEvent) => {
    const sockets = []
    let settled = false

    const finish = (event) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      for (const ws of sockets) {
        try { ws.close() } catch { /* ignore */ }
      }
      resolveEvent(event)
    }

    const timer = setTimeout(() => finish(null), timeoutMs)

    let pending = 0
    for (const url of relays) {
      let ws
      try {
        ws = new WebSocket(url)
      } catch {
        continue
      }
      pending += 1
      sockets.push(ws)
      const subId = `clip-${Math.random().toString(36).slice(2, 10)}`
      let received = 0
      let closed = false
      const closeOne = () => {
        if (closed) return // a failed socket reports both 'error' and 'close'
        closed = true
        pending -= 1
        if (pending <= 0) finish(null)
      }
      ws.addEventListener('open', () => {
        try {
          ws.send(JSON.stringify(['REQ', subId, filter]))
        } catch {
          closeOne()
        }
      })
      ws.addEventListener('message', (msg) => {
        try {
          if (typeof msg.data !== 'string' || msg.data.length > MAX_FRAME_CHARS) return
          const data = JSON.parse(msg.data)
          if (data[0] === 'EVENT' && data[1] === subId) {
            if (isWanted(data[2])) finish(data[2])
            else if (++received >= MAX_EVENTS_PER_RELAY) ws.close()
          } else if (data[0] === 'EOSE' && data[1] === subId) {
            try { ws.close() } catch { /* ignore */ }
          }
        } catch {
          // ignore malformed frames
        }
      })
      ws.addEventListener('error', closeOne)
      ws.addEventListener('close', closeOne)
    }

    if (pending === 0) finish(null)
  })
}

async function relaysForPointer(pointer) {
  const hinted = await safeRelayHints(pointer.relays)
  return [...new Set([...hinted, ...DEFAULT_RELAYS])].slice(0, MAX_RELAYS_PER_LOOKUP)
}

// ---------------------------------------------------------------------------
// Clip metadata -> OG tags
// ---------------------------------------------------------------------------

const AUDIO_EXTENSIONS = ['.mp3', '.m4a', '.aac', '.wav', '.ogg', '.oga', '.opus', '.flac', '.webm', '.mp4']
const NON_AUDIO_EXTENSIONS = ['.jpg', '.jpeg', '.png', '.gif', '.webp', '.avif', '.svg', '.pdf', '.html', '.mov']

function extractAudioUrl(event) {
  const tags = Array.isArray(event.tags) ? event.tags : []
  const candidates = []
  for (const tag of tags) {
    const key = String(tag[0] || '').toLowerCase()
    if ((key === 'url' || key === 'audio' || key === 'r' || key === 'u') && tag[1]) {
      candidates.push({ value: String(tag[1]), explicit: true })
    } else if (key === 'imeta') {
      for (const part of tag.slice(1)) {
        const match = String(part).match(/https?:\/\/[^\s"'<>]+/)
        if (match) candidates.push({ value: match[0], explicit: true })
      }
    }
  }
  for (const match of String(event.content || '').matchAll(/https?:\/\/[^\s"'<>]+/g)) {
    candidates.push({ value: match[0], explicit: false })
  }
  for (const { value, explicit } of candidates) {
    let url
    try {
      url = new URL(value.replace(/[.,;:!?)\]}"']+$/, ''))
    } catch {
      continue
    }
    if (url.protocol !== 'https:' && url.protocol !== 'http:') continue
    const path = url.pathname.toLowerCase()
    if (NON_AUDIO_EXTENSIONS.some((ext) => path.endsWith(ext))) continue
    if (AUDIO_EXTENSIONS.some((ext) => path.endsWith(ext))) return url.href
    if (event.kind === 1222 && explicit) return url.href
  }
  return undefined
}

function audioMimeFor(url) {
  const path = (() => {
    try { return new URL(url).pathname.toLowerCase() } catch { return '' }
  })()
  if (path.endsWith('.m4a') || path.endsWith('.mp4')) return 'audio/mp4'
  if (path.endsWith('.wav')) return 'audio/wav'
  if (path.endsWith('.ogg') || path.endsWith('.oga') || path.endsWith('.opus')) return 'audio/ogg'
  if (path.endsWith('.webm')) return 'audio/webm'
  return 'audio/mpeg'
}

const escapeHtml = (value) => String(value)
  .replaceAll('&', '&amp;')
  .replaceAll('<', '&lt;')
  .replaceAll('>', '&gt;')
  .replaceAll('"', '&quot;')
  .replaceAll("'", '&#39;')

function describeClip(event, authorName) {
  const summary = (event.tags || []).find((tag) => tag[0] === 'summary')?.[1]
  if (summary) return summary.slice(0, 200)
  const text = String(event.content || '').replace(/https?:\/\/[^\s"'<>]+/g, '').trim()
  if (text) return text.slice(0, 200)
  return authorName
    ? `Listen to this voice post by ${authorName} on MiniPod.`
    : 'Listen to this voice post on MiniPod.'
}

async function resolveClipMeta(identifier) {
  const pointer = decodeClipIdentifier(identifier)
  if (!pointer) return null

  const relays = await relaysForPointer(pointer)
  const [event, profileEvent] = await Promise.all([
    fetchFirstEvent(relays, { ids: [pointer.id] }, RELAY_QUERY_TIMEOUT_MS),
    pointer.author
      ? fetchFirstEvent(relays, { kinds: [0], authors: [pointer.author], limit: 1 }, RELAY_QUERY_TIMEOUT_MS)
      : Promise.resolve(null),
  ])
  if (!event || event.id !== pointer.id) return null

  let profile = {}
  try {
    if (profileEvent && profileEvent.pubkey === (pointer.author || event.pubkey)) {
      profile = JSON.parse(profileEvent.content)
    }
  } catch { /* profile is optional */ }

  const authorName = typeof profile.display_name === 'string' && profile.display_name
    ? profile.display_name
    : (typeof profile.name === 'string' ? profile.name : '')
  const title = (event.tags || []).find((tag) => tag[0] === 'title')?.[1] || 'Voice message'
  const picture = typeof profile.picture === 'string' && profile.picture.startsWith('https://')
    ? profile.picture
    : `${SITE_ORIGIN}/pwa-512x512.png`
  const audioUrl = extractAudioUrl(event)

  const fullTitle = authorName ? `${title} — ${authorName} on MiniPod` : `${title} — MiniPod`
  const canonical = `${SITE_ORIGIN}/clip/${identifier}`

  const lines = [
    `<meta property="og:site_name" content="MiniPod" />`,
    `<meta property="og:type" content="music.song" />`,
    `<meta property="og:url" content="${escapeHtml(canonical)}" />`,
    `<meta property="og:title" content="${escapeHtml(fullTitle)}" />`,
    `<meta property="og:description" content="${escapeHtml(describeClip(event, authorName))}" />`,
    `<meta property="og:image" content="${escapeHtml(picture)}" />`,
    `<meta name="twitter:card" content="summary" />`,
    `<meta name="twitter:title" content="${escapeHtml(fullTitle)}" />`,
    `<meta name="twitter:description" content="${escapeHtml(describeClip(event, authorName))}" />`,
    `<meta name="twitter:image" content="${escapeHtml(picture)}" />`,
  ]
  if (audioUrl && audioUrl.startsWith('https://')) {
    lines.push(`<meta property="og:audio" content="${escapeHtml(audioUrl)}" />`)
    lines.push(`<meta property="og:audio:type" content="${audioMimeFor(audioUrl)}" />`)
  }

  return { metaBlock: lines.join('\n    '), pageTitle: fullTitle }
}

// ---------------------------------------------------------------------------
// Invite (/u/<npub>) -> OG tags with the inviter's name and picture
// ---------------------------------------------------------------------------

// -> public key as hex, or null
function decodeNpub(text) {
  try {
    const { hrp, words } = bech32Decode(text)
    const bytes = convertBits(words)
    return hrp === 'npub' && bytes.length === 32 ? bytesToHex(bytes) : null
  } catch {
    return null
  }
}

// path: 'u' (profile invite) or 'i' (an invite with a voice note or a group; the rest is after #, never sent here)
async function resolveInviteMeta(npub, path = 'u') {
  const pubkey = decodeNpub(npub)
  if (!pubkey) return null
  const event = await fetchFirstEvent(DEFAULT_RELAYS, { kinds: [0], authors: [pubkey], limit: 1 }, RELAY_QUERY_TIMEOUT_MS)
  let profile = {}
  try { profile = JSON.parse(event.content) ?? {} } catch { /* no profile: the invite still works */ }
  const name = [profile.display_name, profile.name].find((n) => typeof n === 'string' && n.trim())?.trim().slice(0, 40)
  const title = name ? `${name} invited you to MiniPod` : 'You’re invited to MiniPod'
  const description = path === 'i' ? 'Tap to open their invite. Free, no email, no phone number.' : 'Talk with your voice. Free, no email, no phone number.'
  const picture = typeof profile.picture === 'string' && profile.picture.startsWith('https://')
    ? profile.picture
    : `${SITE_ORIGIN}/pwa-512x512.png`
  const metaBlock = [
    `<meta property="og:site_name" content="MiniPod" />`,
    `<meta property="og:type" content="website" />`,
    `<meta property="og:url" content="${SITE_ORIGIN}/${path}/${escapeHtml(npub)}" />`,
    `<meta property="og:title" content="${escapeHtml(title)}" />`,
    `<meta property="og:description" content="${escapeHtml(description)}" />`,
    `<meta property="og:image" content="${escapeHtml(picture)}" />`,
    `<meta name="twitter:card" content="summary" />`,
    `<meta name="twitter:title" content="${escapeHtml(title)}" />`,
    `<meta name="twitter:description" content="${escapeHtml(description)}" />`,
    `<meta name="twitter:image" content="${escapeHtml(picture)}" />`,
  ].join('\n    ')
  return { metaBlock, pageTitle: title }
}

// ---------------------------------------------------------------------------
// HTTP server
// ---------------------------------------------------------------------------

let indexHtmlCache = null
let contentSecurityPolicy = ''
async function loadIndexHtml() {
  if (!indexHtmlCache) {
    const html = await readFile(join(DIST_DIR, 'index.html'), 'utf8')
    // The page's own policy, sent as a header as well: a header covers the page from its first
    // byte, and only a header can stop other sites from framing it.
    const policy = html.match(/http-equiv="Content-Security-Policy" content="([^"]+)"/)?.[1]
    if (!policy) throw new Error('index.html has no Content-Security-Policy')
    contentSecurityPolicy = `${policy.replace(/;\s*$/, '')}; frame-ancestors 'self'`
    indexHtmlCache = html
  }
  return indexHtmlCache
}

const OG_BLOCK_RE = /<!-- og:defaults:start -->[\s\S]*?<!-- og:defaults:end -->/
const TITLE_RE = /<title>[\s\S]*?<\/title>/

// The new text goes in through functions: in a plain replacement string, "$`" or "$'" in someone's
// clip title would paste other parts of the page into it.
const withMeta = (html, meta) => html
  .replace(OG_BLOCK_RE, () => meta.metaBlock)
  .replace(TITLE_RE, () => `<title>${escapeHtml(meta.pageTitle)}</title>`)

const metaCache = new Map() // page -> { meta: {..}|null, expires: number }

async function cachedMeta(page, resolveMeta) {
  const hit = metaCache.get(page)
  if (hit && hit.expires > Date.now()) return hit.meta
  const meta = await resolveMeta().catch(() => null)
  // Not-found is cached too (short window) so crawler storms stay cheap.
  metaCache.set(page, { meta, expires: Date.now() + CLIP_CACHE_TTL_MS })
  if (metaCache.size > CLIP_CACHE_MAX) {
    const oldest = metaCache.keys().next().value
    metaCache.delete(oldest)
  }
  return meta
}

function sendHtml(res, html) {
  res.writeHead(200, {
    'Content-Type': 'text/html; charset=utf-8',
    'Cache-Control': 'no-cache',
    'Content-Security-Policy': contentSecurityPolicy,
  })
  res.end(html)
}

// kind: 'clip', 'u' or 'i' (invites)
async function servePreviewPage(res, kind, identifier) {
  const baseHtml = await loadIndexHtml()
  if (!identifier || identifier.length > 512) {
    sendHtml(res, baseHtml)
    return
  }
  const meta = await cachedMeta(`${kind}/${identifier}`, () => (kind === 'u' || kind === 'i' ? resolveInviteMeta(identifier, kind) : resolveClipMeta(identifier)))
  if (!meta) {
    // Unresolvable (bad id, relay timeout): plain SPA still handles it client-side.
    sendHtml(res, baseHtml)
    return
  }
  sendHtml(res, withMeta(baseHtml, meta))
}

async function serveStatic(res, pathname) {
  const safePath = normalize(pathname).replace(/^(\.\.[/\\])+/, '')
  const filePath = join(DIST_DIR, safePath)
  if (!filePath.startsWith(DIST_DIR)) {
    res.writeHead(403).end()
    return
  }
  try {
    const info = await stat(filePath)
    if (!info.isFile()) throw new Error('not a file')
    const ext = extname(filePath).toLowerCase()
    res.writeHead(200, {
      'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
      'Content-Length': info.size,
      // Vite hashes /assets/* filenames, so they can be cached forever.
      'Cache-Control': safePath.startsWith('assets/') || safePath.startsWith('/assets/')
        ? 'public, max-age=31536000, immutable'
        : 'public, max-age=300',
    })
    const { createReadStream } = await import('node:fs')
    createReadStream(filePath).pipe(res)
  } catch {
    // A missing script or style is an old page asking for an old build: an error there lets the
    // page reload itself, where HTML would leave it blank.
    if (/^\/?assets\//.test(safePath)) {
      res.writeHead(404, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' }).end('Not found')
      return
    }
    // SPA fallback
    sendHtml(res, await loadIndexHtml())
  }
}

const server = createServer(async (req, res) => {
  try {
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.writeHead(405).end()
      return
    }
    const url = new URL(req.url || '/', 'http://localhost')
    const pathname = decodeURIComponent(url.pathname)

    if (pathname === '/healthz') {
      res.writeHead(200, { 'Content-Type': 'text/plain' }).end('ok')
      return
    }
    if (pathname === '/.well-known/apple-app-site-association' || pathname === '/.well-known/assetlinks.json') {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'public, max-age=300' })
        .end(pathname.endsWith('.json') ? ANDROID_APP_LINKS : APPLE_APP_LINKS)
      return
    }
    const preview = pathname.match(/^\/(clip|u|i)\/(.*?)\/*$/)
    if (preview) {
      await servePreviewPage(res, preview[1], preview[2])
      return
    }
    if (pathname === '/' || pathname === '/index.html') {
      sendHtml(res, await loadIndexHtml())
      return
    }
    await serveStatic(res, pathname)
  } catch (error) {
    console.error('[server] request failed:', error)
    if (!res.headersSent) res.writeHead(500)
    res.end()
  }
})

server.listen(PORT, () => {
  console.log(`[server] MiniPod web server listening on :${PORT} (dist: ${DIST_DIR})`)
})
