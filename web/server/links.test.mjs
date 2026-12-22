// node --test server/   Attacks on short links, against the real request handler.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash, randomBytes } from 'node:crypto'
import { createServer } from 'node:http'
import { schnorr } from '@noble/curves/secp256k1'
import { clientAddress, codeFor, firestoreStore, limiter, linksApi, memoryStore, readNewLink, signedText } from './links.mjs'

const ORIGIN = 'https://minipod.net'
const sha = (t) => createHash('sha256').update(t).digest('hex')
const hex = (b) => Buffer.from(b).toString('hex')
function sign(secret, fields) {
  const e = { pubkey: hex(schnorr.getPublicKey(secret)), created_at: Math.floor(Date.now() / 1000), kind: 27235, tags: [], content: '', ...fields }
  const id = sha(JSON.stringify([0, e.pubkey, e.created_at, e.kind, e.tags, e.content]))
  return { ...e, id, sig: hex(schnorr.sign(id, secret)) }
}
function link({ kind = 'n', secret = '11'.repeat(32), body = randomBytes(150).toString('base64url'), key = hex(randomBytes(32)), signed, ...fields } = {}) {
  const off = sha(key)
  const auth = sign(secret, { tags: [['u', `${ORIGIN}/api/links`], ['method', 'POST'], ['payload', signed ?? signedText(kind, body, off)]], ...fields })
  return { key, input: { kind, body, off, auth } }
}

async function withServer(run, store = memoryStore()) {
  const api = linksApi({ store, origin: ORIGIN })
  const server = createServer((q, s) => api.handle(q, s, new URL(q.url, 'http://x').pathname))
  await new Promise((r) => server.listen(0, r))
  const base = `http://localhost:${server.address().port}/api/links`
  const call = async (method, path, body, headers = { 'Content-Type': 'application/json' }) => {
    const r = await fetch(base + path, { method, headers, body: body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body) })
    const text = await r.text()
    return { status: r.status, data: text ? JSON.parse(text) : null, headers: r.headers }
  }
  try { await run(call, store) } finally { server.close(); server.closeAllConnections() }
}

test('a private link is kept, read, and closed only by its maker', () => withServer(async (call, store) => {
  const { key, input } = link()
  const made = await call('POST', '', input)
  assert.equal(made.status, 201)
  assert.match(made.data.code, /^[0-9A-Za-z]{11}$/)
  const at = `/${made.data.code}`
  const read = await call('GET', at)
  assert.equal(read.data.body, input.body)
  assert.equal(read.data.auth.sig, input.auth.sig)
  assert.equal(read.headers.get('cache-control'), 'no-store')
  assert.equal((await call('DELETE', at, { key: hex(randomBytes(32)) })).status, 404)
  assert.equal((await call('DELETE', at, { key: input.off })).status, 404)
  assert.equal((await call('DELETE', at, {})).status, 404)
  assert.equal((await call('GET', at)).status, 200)
  assert.equal((await call('DELETE', at, { key })).status, 204)
  assert.equal((await call('GET', at)).status, 410)
  // Nothing private is left behind, and the same signed request can't bring it back.
  assert.deepEqual(Object.keys(await store.get(made.data.code)).sort(), ['expires', 'gone', 'kind'])
  assert.equal((await call('POST', '', input)).status, 409)
}))

test('nobody can make a link in someone else’s name, or change one', () => withServer(async (call) => {
  const bad = []
  const a = link()
  bad.push({ ...a.input, body: randomBytes(150).toString('base64url') }) // other contents
  bad.push({ ...a.input, off: sha('mine') }) // other closing secret
  bad.push({ ...a.input, kind: 'g' }) // other kind
  bad.push({ ...a.input, auth: { ...a.input.auth, pubkey: hex(schnorr.getPublicKey('22'.repeat(32))) } }) // other person
  bad.push(link({ created_at: Math.floor(Date.now() / 1000) - 3600 }).input) // an old signature
  bad.push(link({ created_at: Math.floor(Date.now() / 1000) + 3600 }).input)
  bad.push(link({ kind: 1 }).input)
  const other = link()
  bad.push({ ...other.input, auth: sign('11'.repeat(32), { tags: [['u', 'https://evil.example/api/links'], ['method', 'POST'], ['payload', signedText('n', other.input.body, other.input.off)]] }) })
  bad.push({ ...other.input, auth: undefined })
  bad.push({ ...other.input, extra: 'x' })
  for (const input of bad) assert.equal((await call('POST', '', input)).status, 400)
}))

test('odd requests are turned away', () => withServer(async (call) => {
  for (const input of [null, 7, [], 'x', {}, { kind: 'x' }, { kind: 'c' }, { kind: 'c', id: 'a'.repeat(64), author: 'b'.repeat(64), eventKind: 1222, relays: 'wss://a.com' },
    { kind: 'p', pubkey: 'A'.repeat(64) }, { kind: 'p', pubkey: ['a'.repeat(64)] }]) assert.equal((await call('POST', '', JSON.stringify(input))).status, 400, JSON.stringify(input))
  assert.equal((await call('POST', '', '{nope')).status, 400)
  assert.equal((await call('POST', '', 'x'.repeat(9000))).status, 413)
  assert.equal((await call('POST', '', link().input, { 'Content-Type': 'text/plain' })).status, 415)
  assert.equal((await call('PUT', '/aaaaaaaaaaa', {})).status, 405)
  for (const code of ['x', '..%2F..%2Fsecret', 'aaaaaaaaaaaa', '__proto__', 'aaaaaaaaaa%00']) assert.equal((await call('GET', `/${code}`)).status, 404, code)
}))

test('note links end after 7 days, group links last until switched off', async () => {
  const now = Date.now()
  const store = memoryStore()
  for (const kind of ['n', 'g']) {
    const made = readNewLink(link({ kind }).input, { origin: ORIGIN, now })
    await store.create(made.code, made.record)
    const api = linksApi({ store, origin: ORIGIN })
    assert.equal((await api.find(made.code)).kind, kind)
    const real = Date.now
    Date.now = () => now + 7 * 86_400_000 + 1000
    try { assert.equal(!!(await api.find(made.code)).gone, kind === 'n') } finally { Date.now = real }
  }
})

test('a public link has one code, and what it points at can’t be changed', () => withServer(async (call) => {
  const clip = { kind: 'c', id: 'a'.repeat(64), author: 'b'.repeat(64), eventKind: 1222, relays: ['wss://nos.lol', 'wss://127.0.0.1', 'ws://nos.lol'] }
  const one = await call('POST', '', clip)
  assert.equal((await call('POST', '', clip)).data.code, one.data.code)
  assert.deepEqual((await call('GET', `/${one.data.code}`)).data, { ...clip, relays: ['wss://nos.lol'] })
  assert.notEqual((await call('POST', '', { ...clip, author: 'c'.repeat(64) })).data.code, one.data.code)
  // A public link has no maker, so nobody can close it.
  assert.equal((await call('DELETE', `/${one.data.code}`, { key: '0'.repeat(64) })).status, 404)
}))

test('too many requests are slowed down, and a made-up address doesn’t help', () => withServer(async (call) => {
  let last
  for (let i = 0; i < 61; i++) last = await call('POST', '', { kind: 'p', pubkey: sha(String(i)) }, { 'Content-Type': 'application/json', 'X-Forwarded-For': `10.0.0.${i}, 9.9.9.9` })
  assert.equal(last.status, 429)
  for (let i = 0; i < 241; i++) last = await call('GET', '/aaaaaaaaaaa')
  assert.equal(last.status, 429)
}))

test('addresses and limits', () => {
  const from = (xff) => clientAddress({ headers: { 'x-forwarded-for': xff }, socket: {} }, 1)
  assert.equal(from('6.6.6.6, 1.2.3.4'), '1.2.3.4')
  assert.equal(from('2001:db8:1:2:3:4:5:6'), from('2001:db8:1:2:aaaa::1'))
  const allow = limiter(2, 1000)
  const t = Date.now()
  assert.deepEqual([allow('a', t), allow('a', t), allow('a', t), allow('b', t), allow('a', t + 5000)], [true, true, false, true, true])
  assert.equal(new Set(Array.from({ length: 5000 }, (_, i) => codeFor(String(i)))).size, 5000)
})

test('storage trouble says try again, and tells nothing else', () => withServer(async (call) => {
  const quiet = console.error; console.error = () => {}
  try {
    const r = await call('GET', '/aaaaaaaaaaa')
    assert.equal(r.status, 503)
    assert.deepEqual(r.data, { error: 'try again' })
  } finally { console.error = quiet }
}, { get: async () => { throw new Error('secret detail') } }))

test('Firestore: keeps, reads, refuses a second copy, replaces', async () => {
  const docs = new Map()
  const fetcher = async (url, options = {}) => {
    if (url.startsWith('http://metadata')) return Response.json({ access_token: 't', expires_in: 3600 })
    assert.equal(options.headers.Authorization, 'Bearer t')
    const id = new URL(url).searchParams.get('documentId') ?? url.split('/').pop()
    if (options.method === 'POST') { if (docs.has(id)) return new Response('', { status: 409 }); docs.set(id, options.body); return Response.json({}) }
    if (options.method === 'PATCH') { docs.set(id, options.body); return Response.json({}) }
    return docs.has(id) ? new Response(docs.get(id)) : new Response('', { status: 404 })
  }
  const store = firestoreStore({ project: 'p', fetcher })
  assert.equal(await store.get('aaaaaaaaaaa'), null)
  assert.equal(await store.create('aaaaaaaaaaa', { kind: 'n', expires: 1e12 }), true)
  assert.equal(await store.create('aaaaaaaaaaa', { kind: 'g' }), false)
  assert.deepEqual(await store.get('aaaaaaaaaaa'), { kind: 'n', expires: 1e12 })
  await store.replace('aaaaaaaaaaa', { kind: 'n', gone: true })
  assert.deepEqual(await store.get('aaaaaaaaaaa'), { kind: 'n', gone: true })
})
