// node --test server/   (needs a build in dist/ first)
// Runs the real server against pretend relays that answer with forged and hostile clips.
import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { schnorr } from '@noble/curves/secp256k1'
import { npubEncode } from 'nostr-tools/nip19'
import { isPublicAddress, isPublicRelayUrl, isSignedEvent, safeRelayHints } from './untrusted.mjs'

const hex = (b) => Buffer.from(b).toString('hex')
const key = '11'.repeat(32)
const pubkey = hex(schnorr.getPublicKey(key))
function signed(fields) {
  const e = { pubkey, created_at: 1_700_000_000, kind: 1222, tags: [], content: '', ...fields }
  const id = createHash('sha256').update(JSON.stringify([0, e.pubkey, e.created_at, e.kind, e.tags, e.content])).digest('hex')
  return { ...e, id, sig: hex(schnorr.sign(id, key)) }
}

const hostile = signed({ tags: [['title', "x $` $' $& <script>alert(1)</script>"]], content: 'hello' })
const real = signed({ tags: [['title', 'Real title']], content: 'hi' })
const forged = { ...real, tags: [['title', 'Forged title']] }
const odd = { ...signed({ content: 'x' }), tags: [['title', { a: 1 }], ['summary', 7]] }
let answers = () => []

class PretendRelay extends EventTarget {
  constructor(url) { super(); this.url = url; setTimeout(() => this.dispatchEvent(new Event('open'))) }
  send(text) {
    const [, sub, filter] = JSON.parse(text)
    const say = (m) => this.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(m) }))
    setTimeout(() => { for (const e of answers(this.url, filter)) say(['EVENT', sub, e]); say(['EOSE', sub]) })
  }
  close() { setTimeout(() => this.dispatchEvent(new Event('close'))) }
}

const PORT = 18_765
before(async () => {
  globalThis.WebSocket = PretendRelay
  process.env.PORT = String(PORT)
  await import('./server.mjs')
  await new Promise((r) => setTimeout(r, 200))
})
after(() => setTimeout(() => process.exit(), 100))
const get = async (path) => { const r = await fetch(`http://localhost:${PORT}${path}`); return { r, html: await r.text() } }
const count = (html, text) => html.split(text).length - 1

test('a title with $ patterns or tags stays plain text', async () => {
  answers = (_, f) => (f.ids ? [hostile] : [])
  const { html } = await get(`/clip/${hostile.id}`)
  assert.equal(count(html, '<head>'), 1)
  assert.equal(count(html, 'id="root"'), 1)
  assert.equal(count(html, '<script>alert'), 0)
  assert.match(html, /<title>x \$` \$&#39; \$&amp; &lt;script&gt;/)
})

test('a forged clip is ignored and the real one still found', async () => {
  answers = (url, f) => (f.ids ? [url.includes('damus') ? real : forged] : [])
  const { html } = await get(`/clip/${real.id}`)
  assert.match(html, /<title>Real title/)
  assert.doesNotMatch(html, /Forged/)
})

test('a clip with odd tags gives the plain page', async () => {
  answers = (_, f) => (f.ids ? [odd] : [])
  const { r, html } = await get(`/clip/${odd.id}`)
  assert.equal(r.status, 200)
  assert.match(html, /<title>MiniPod/)
})

test('the security policy is a header, and comes first in the page', async () => {
  for (const path of ['/', '/app', `/clip/${real.id}`]) {
    const { r, html } = await get(path)
    assert.match(r.headers.get('content-security-policy'), /script-src 'self'.*frame-ancestors 'self'/)
    const policy = html.indexOf('http-equiv="Content-Security-Policy"')
    assert.ok(policy > 0 && policy < html.indexOf('og:'), path)
    assert.ok(policy < html.indexOf('<script'), path)
  }
})

const NPUB = npubEncode(pubkey)
const profile = (content) => signed({ kind: 0, content: JSON.stringify(content) })

test('an invite shows who it is from, as plain text', async () => {
  answers = (_, f) => (f.kinds?.[0] === 0 ? [profile({ name: 'Sam <b>$&', picture: 'https://example.com/a.jpg' })] : [])
  const { html } = await get(`/u/${NPUB}`)
  assert.match(html, /og:title" content="Sam &lt;b&gt;\$&amp; invited you to MiniPod"/)
  assert.match(html, /og:image" content="https:\/\/example\.com\/a\.jpg"/)
  assert.equal(count(html, '<b>'), 0)
  // Shared by someone else: nobody is said to have invited you.
  const shared = (await get(`/u/${NPUB}?profile`)).html
  assert.match(shared, /og:title" content="Sam &lt;b&gt;\$&amp; is on MiniPod"/)
  assert.equal(count(shared, 'invited you'), 0)
})

test('an invite without a profile, and a broken one, still open', async () => {
  answers = () => []
  const other = npubEncode('22'.repeat(32))
  assert.match((await get(`/u/${other}`)).html, /You’re invited to MiniPod/)
  const { r, html } = await get('/u/npub1nonsense')
  assert.equal(r.status, 200)
  assert.match(html, /<title>MiniPod</)
})

test('short links: previews name the maker, never the note, and stop once closed', async () => {
  answers = (_, f) => (f.kinds?.[0] === 0 ? [profile({ name: 'Sam\u202e <b>' })] : f.ids ? [real] : [])
  const post = (body, method = 'POST', path = '') => fetch(`http://localhost:${PORT}/api/links${path}`, { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
  const { signedText } = await import('./links.mjs')
  const secret = '5'.repeat(64), body = 'A'.repeat(200), off = createHash('sha256').update(secret).digest('hex')
  const auth = signed({ kind: 27235, created_at: Math.floor(Date.now() / 1000), tags: [['u', 'https://minipod.net/api/links'], ['method', 'POST'], ['payload', signedText('n', body, off)]] })
  const { code } = await (await post({ kind: 'n', body, off, auth })).json()
  const { r, html } = await get(`/n/${code}`)
  assert.match(html, /og:title" content="Sam &lt;b&gt; sent you a voice note"/)
  assert.equal(r.headers.get('referrer-policy'), 'no-referrer')
  assert.equal(r.headers.get('x-robots-tag'), 'noindex')
  assert.equal(count(html, body), 0)
  assert.match((await get(`/g/${code}`)).html, /<title>MiniPod</)
  assert.equal((await post({ key: secret }, 'DELETE', `/${code}`)).status, 204)
  assert.match((await get(`/n/${code}`)).html, /<title>MiniPod</)
  const clip = await (await post({ kind: 'c', id: real.id, author: pubkey, eventKind: 1222, relays: [] })).json()
  const page = (await get(`/c/${clip.code}`)).html
  assert.match(page, /<title>Real title/)
  assert.equal(count(page, 'og:audio'), 0)
  assert.equal((await get('/c/%')).r.status, 400)
})

test('phones are told which app opens the links', async () => {
  for (const [path, expected] of [['apple-app-site-association', '9AU6893FRB.net.minipod.ios'], ['assetlinks.json', 'net.minipod.android']]) {
    const { r, html } = await get(`/.well-known/${path}`)
    assert.equal(r.status, 200)
    assert.equal(r.headers.get('content-type'), 'application/json')
    assert.ok(JSON.stringify(JSON.parse(html)).includes(expected))
  }
})

test('signatures', () => {
  assert.ok(isSignedEvent(real))
  for (const bad of [forged, odd, null, {}, { ...real, sig: '0'.repeat(128) }, { ...real, pubkey: real.pubkey.toUpperCase() }]) assert.equal(isSignedEvent(bad), false)
})

test('relay addresses in links', async () => {
  for (const ok of ['wss://relay.damus.io', 'wss://relay.example.com/path', 'wss://nos.lol/']) assert.ok(isPublicRelayUrl(ok), ok)
  for (const bad of ['ws://relay.damus.io', 'wss://127.0.0.1', 'wss://2130706433', 'wss://0x7f.1', 'wss://[::1]', 'wss://localhost',
    'wss://metadata.google.internal', 'wss://nas.local', 'wss://a.com:8080', 'wss://u:p@a.com', 'nonsense']) assert.equal(isPublicRelayUrl(bad), false, bad)
  for (const ok of ['1.1.1.1', '8.8.8.8', '2606:4700::1111', '2001:4860:4860::8888', '2a00:1450::1']) assert.ok(isPublicAddress(ok), ok)
  for (const bad of ['10.0.0.1', '127.0.0.1', '169.254.169.254', '172.20.0.1', '192.168.1.1', '100.64.0.1', '0.0.0.0', '::1', 'fe80::1', 'fd00::1',
    '::ffff:10.0.0.1', '64:ff9b::a00:1', '2002:a00:1::', '2001::1', '2001:0:1::1', '2001:db8::1', 'x']) assert.equal(isPublicAddress(bad), false, bad)
  const dns = async (host) => [{ address: host.startsWith('evil') ? '10.0.0.5' : '1.1.1.1' }]
  assert.deepEqual(await safeRelayHints(['wss://evil.example.com', 'wss://good.example.com', 'wss://127.0.0.1'], 3, dns), ['wss://good.example.com'])
})
