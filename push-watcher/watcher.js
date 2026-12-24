// MiniPod push watcher. Runs on a small always-on machine (no open ports).
//
// People who turn notifications on leave { npub, push token } through the bridge (/push/register).
// This watches the relays for gift-wrapped private notes (NIP-17/59, kind 1059) addressed to them and
// sends Apple / Google / the browser an alert that carries nothing about it: not the (encrypted) note,
// not its id, not who it's for. This never decrypts anything and keeps nothing about messages. It also
// can't tell a person's own copy of a note from someone else's: the phone works that out for itself.
//
// Note: gift wraps carry a made-up timestamp up to two days in the past (NIP-59), so the
// subscriptions ask for new events only (limit 0) and never filter by time.

import { Firestore } from '@google-cloud/firestore';
import WebSocket from 'ws';
import http2 from 'node:http2';
import { createSign, createPrivateKey, createPublicKey, randomUUID, createHash } from 'node:crypto';
import { schnorr } from '@noble/curves/secp256k1';
import dns from 'node:dns';
import net from 'node:net';

const PROJECT = process.env.GOOGLE_CLOUD_PROJECT || 'sharp-1e437';
const APNS_TOPIC = process.env.APNS_TOPIC || 'net.minipod.ios';
const APNS_TEAM = process.env.APNS_TEAM_ID || '9AU6893FRB';
const APNS_KEY_ID = process.env.APNS_KEY_ID || '';
const APNS_SECRET = process.env.APNS_SECRET || 'apns-key';
const VAPID_SECRET = process.env.VAPID_SECRET || 'vapid-key';
const VAPID_SUBJECT = process.env.VAPID_SUBJECT || 'https://minipod.net';
// Where MiniPod delivers private notes when someone has no inbox list (same as the apps).
const DEFAULT_RELAYS = ['wss://relay.damus.io', 'wss://nos.lol', 'wss://relay.primal.net'];
const LOOKUP_RELAYS = ['wss://relay.damus.io', 'wss://nos.lol', 'wss://purplepag.es'];
const MAX_RELAYS = 40;
const QUIET_MS = 8000;           // at most one alert per person per 8 seconds
const DEVICE_DAYS = 30;          // forget phones that haven't checked in for 30 days

const MAX_MESSAGE = 512 * 1024;  // the biggest message taken from a relay; an encrypted note is far smaller
const MAX_SEEN = 200_000;        // note ids remembered, so a relay can't fill the memory

const log = (...a) => console.log(new Date().toISOString(), ...a);
const db = new Firestore({ projectId: PROJECT });

// ---- Google access (metadata server: the machine's own service account) ----
let gToken = { value: '', exp: 0 };
async function googleToken() {
  if (gToken.exp > Date.now() + 60_000) return gToken.value;
  const r = await fetch('http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token',
    { headers: { 'Metadata-Flavor': 'Google' } });
  if (!r.ok) throw new Error('no Google token');
  const t = await r.json();
  gToken = { value: t.access_token, exp: Date.now() + t.expires_in * 1000 };
  return gToken.value;
}

async function secret(name) {
  const r = await fetch(`https://secretmanager.googleapis.com/v1/projects/${PROJECT}/secrets/${name}/versions/latest:access`,
    { headers: { authorization: `Bearer ${await googleToken()}` } });
  if (!r.ok) return '';
  const j = await r.json();
  return Buffer.from(j.payload.data, 'base64').toString('utf8');
}

// ---- Who wants alerts ----
const devices = new Map();   // doc id -> { pubkey, platform, token, env, updated }
let byPubkey = new Map();    // pubkey -> [device]
function rebuild() {
  byPubkey = new Map();
  for (const d of devices.values()) {
    if (!byPubkey.has(d.pubkey)) byPubkey.set(d.pubkey, []);
    byPubkey.get(d.pubkey).push(d);
  }
  scheduleRelayPlan();
}
db.collection('minipod_push_devices').onSnapshot((snap) => {
  for (const ch of snap.docChanges()) {
    if (ch.type === 'removed') devices.delete(ch.doc.id);
    else devices.set(ch.doc.id, { id: ch.doc.id, ...ch.doc.data() });
  }
  rebuild();
}, (e) => { log('device list error', e.message); setTimeout(() => process.exit(1), 5000); });

// ---- Relays ----
// Anyone can choose the relays this connects to (they're in their inbox list), so nothing a relay
// sends is trusted: a message of the wrong shape is ignored, and can never stop the watcher.
const isHex64 = (v) => typeof v === 'string' && /^[0-9a-f]{64}$/.test(v);
/** A relay's message as a list, or null. */
function relayMessage(data) {
  try { const msg = JSON.parse(data.toString()); return Array.isArray(msg) ? msg : null; } catch { return null; }
}
/** An event that is really signed by its author, with the fields used here in the right shape, or
 *  null. A relay can't make up a gift wrap or an inbox list for someone: the id must be the event's
 *  hash and the signature must check out (NIP-01). */
function relayEvent(e, kinds) {
  if (!e || typeof e !== 'object' || !isHex64(e.id) || !isHex64(e.pubkey) || !Number.isSafeInteger(e.created_at) || !Array.isArray(e.tags)) return null;
  if (!kinds.includes(e.kind) || typeof e.content !== 'string' || typeof e.sig !== 'string' || !/^[0-9a-f]{128}$/.test(e.sig)) return null;
  if (!e.tags.every((t) => Array.isArray(t) && t.every((v) => typeof v === 'string'))) return null;
  try {
    const id = createHash('sha256').update(JSON.stringify([0, e.pubkey, e.created_at, e.kind, e.tags, e.content])).digest('hex');
    if (id !== e.id || !schnorr.verify(e.sig, id, e.pubkey)) return null;
  } catch { return null; }
  return { id: e.id, pubkey: e.pubkey, kind: e.kind, created_at: e.created_at,
    tags: e.tags.filter((t) => Array.isArray(t) && typeof t[0] === 'string' && typeof t[1] === 'string') };
}
// Relays come from people's own lists, so the watcher only ever connects to the public internet:
// never to this server's own network, the cloud's metadata service or other private addresses.
// The check runs on the address actually connected to, so a name can't change after it.
const PRIVATE = new net.BlockList();
for (const [a, n] of [['0.0.0.0', 8], ['10.0.0.0', 8], ['100.64.0.0', 10], ['127.0.0.0', 8], ['169.254.0.0', 16],
  ['172.16.0.0', 12], ['192.0.0.0', 24], ['192.0.2.0', 24], ['192.168.0.0', 16], ['198.18.0.0', 15],
  ['198.51.100.0', 24], ['203.0.113.0', 24], ['224.0.0.0', 3]]) PRIVATE.addSubnet(a, n, 'ipv4');
for (const [a, n] of [['::', 128], ['::1', 128], ['64:ff9b::', 96], ['100::', 64], ['2001::', 32],
  ['2001:db8::', 32], ['fc00::', 7], ['fe80::', 10], ['ff00::', 8]]) PRIVATE.addSubnet(a, n, 'ipv6');
export const isPublicAddress = (ip) => {
  const mapped = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/i.exec(ip);   // an IPv4 address written as IPv6
  if (mapped) return isPublicAddress(mapped[1]);
  if (/^::ffff:/i.test(ip)) return false;
  const f = net.isIP(ip);
  return f !== 0 && !PRIVATE.check(ip, f === 6 ? 'ipv6' : 'ipv4');
};
function publicLookup(host, options, cb) {
  dns.lookup(host, { ...options, all: true }, (err, list) => {
    if (err) return cb(err);
    const ok = (list || []).filter((a) => isPublicAddress(a.address));
    if (!ok.length) return cb(Object.assign(new Error('not a public address'), { code: 'ENOTPUBLIC' }));
    return options.all ? cb(null, ok) : cb(null, ok[0].address, ok[0].family);
  });
}
export function relayAllowed(url) {
  try {
    const u = new URL(url);
    if (u.protocol !== 'wss:' || u.username || u.password) return false;
    const host = u.hostname.replace(/^\[|\]$/g, '');
    return net.isIP(host) ? isPublicAddress(host) : /\./.test(host) && !/\.(local|internal|localhost|lan|home|corp)$/i.test(host) && host !== 'localhost';
  } catch { return false; }
}
const openSocket = (url) => {
  if (!relayAllowed(url)) throw new Error('relay not allowed');
  return new WebSocket(url, { maxPayload: MAX_MESSAGE, handshakeTimeout: 15_000, lookup: publicLookup, followRedirects: false });
};
const inboxes = new Map(); // pubkey -> { relays, at }
function oneQuery(url, filter, ms = 6000) {
  const kinds = filter.kinds || [];
  return new Promise((resolve) => {
    const out = [];
    let ws;
    const done = () => { try { ws.close(); } catch {} resolve(out); };
    const timer = setTimeout(done, ms);
    try { ws = openSocket(url); } catch { clearTimeout(timer); return resolve(out); }
    ws.on('open', () => ws.send(JSON.stringify(['REQ', 'q', filter])));
    ws.on('message', (m) => {
      const msg = relayMessage(m);
      const event = msg?.[0] === 'EVENT' && msg[1] === 'q' ? relayEvent(msg[2], kinds) : null;
      // Only what was asked for: the right kind from the right author.
      if (event && (!filter.authors || filter.authors.includes(event.pubkey)) && out.length < 20) out.push(event);
      if (msg?.[0] === 'EOSE') { clearTimeout(timer); done(); }
    });
    ws.on('error', () => { clearTimeout(timer); done(); });
  });
}
async function inboxRelays(pubkey) {
  const known = inboxes.get(pubkey);
  if (known && Date.now() - known.at < 6 * 3600_000) return known.relays;
  const found = (await Promise.all(LOOKUP_RELAYS.map((u) => oneQuery(u, { kinds: [10050], authors: [pubkey], limit: 1 })))).flat();
  const newest = found.filter((e) => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at)[0];
  const relays = (newest?.tags || []).filter((t) => t[0] === 'relay' && relayAllowed(t[1])).map((t) => t[1].replace(/\/+$/, '')).slice(0, 6);
  inboxes.set(pubkey, { relays, at: Date.now() });
  return relays;
}

const conns = new Map(); // url -> { ws, pubkeys:Set, retry }
let planTimer = null;
function scheduleRelayPlan() { clearTimeout(planTimer); planTimer = setTimeout(() => planRelays().catch((e) => log('relay plan error', e.message)), 2000); }
async function planRelays() {
  const want = new Map(); // url -> Set(pubkey)
  const add = (url, pk) => { if (!want.has(url)) want.set(url, new Set()); want.get(url).add(pk); };
  for (const pk of byPubkey.keys()) {
    for (const url of DEFAULT_RELAYS) add(url, pk);
    for (const url of await inboxRelays(pk)) add(url, pk);
  }
  const urls = [...want.keys()].sort((a, b) => want.get(b).size - want.get(a).size).slice(0, MAX_RELAYS);
  for (const [url, c] of conns) if (!urls.includes(url)) { c.closing = true; try { c.ws?.close(); } catch {} conns.delete(url); }
  for (const url of urls) {
    const pubkeys = want.get(url);
    const c = conns.get(url);
    if (!c) { conns.set(url, { pubkeys, retry: 0 }); connect(url); }
    else if ([...pubkeys].sort().join() !== [...c.pubkeys].sort().join()) { c.pubkeys = pubkeys; subscribe(url); }
  }
  log(`watching ${byPubkey.size} people on ${urls.length} relays`);
}
function subscribe(url) {
  const c = conns.get(url);
  if (!c?.ws || c.ws.readyState !== WebSocket.OPEN) return;
  const pks = [...c.pubkeys];
  // Relays limit filter sizes, so big lists go in chunks.
  for (let i = 0; i < Math.max(1, Math.ceil(pks.length / 200)); i++) {
    c.ws.send(JSON.stringify(['REQ', `mp${i}`, { kinds: [1059], '#p': pks.slice(i * 200, i * 200 + 200), limit: 0 }]));
  }
}
function connect(url) {
  const c = conns.get(url);
  if (!c) return;
  let ws;
  try { ws = openSocket(url); } catch { return retry(url); }
  c.ws = ws;
  ws.on('open', () => { c.retry = 0; subscribe(url); });
  ws.on('message', (m) => {
    const msg = relayMessage(m);
    const event = msg?.[0] === 'EVENT' ? relayEvent(msg[2], [1059]) : null;
    if (event) onWrap(event);
  });
  ws.on('close', () => { if (!c.closing) retry(url); });
  ws.on('error', () => {});
}
function retry(url) {
  const c = conns.get(url);
  if (!c || c.closing) return;
  c.retry = Math.min((c.retry || 0) + 1, 8);
  setTimeout(() => connect(url), Math.min(300_000, 1000 * 2 ** c.retry));
}

// ---- Alerts ----
const seen = new Map();      // wrap id -> time
const lastAlert = new Map(); // pubkey -> time
const waiting = new Set();   // pubkeys with an alert due when their quiet time ends
function onWrap(ev) {
  if (seen.has(ev.id)) return;
  const to = new Set(ev.tags.filter((t) => t[0] === 'p').map((t) => t[1]).filter((pk) => byPubkey.has(pk)));
  if (!to.size) return;
  if (seen.size >= MAX_SEEN) seen.delete(seen.keys().next().value);
  seen.set(ev.id, Date.now());
  for (const pk of to) alertSoon(pk);
}
/** Alerts now, or once more when the quiet time ends, so a note arriving right after another isn't missed. */
function alertSoon(pk) {
  if (waiting.has(pk)) return;
  const wait = (lastAlert.get(pk) || 0) + QUIET_MS - Date.now();
  const go = () => { waiting.delete(pk); lastAlert.set(pk, Date.now()); deliver(pk).catch((e) => log('deliver error', e.message)); };
  if (wait <= 0) return go();
  waiting.add(pk);
  setTimeout(go, wait);
}
async function deliver(pk) {
  for (const d of byPubkey.get(pk) || []) {
    const ok = d.platform === 'ios' ? await apns(d) : d.platform === 'web' ? await webPush(d) : await fcm(d);
    if (ok === 'gone') await db.collection('minipod_push_devices').doc(d.id).delete().catch(() => {});
  }
}

// The app's own random word for the account a note is for, so a tap opens that one. It says nothing to Apple or Google.
const accountTag = (d) => (/^[0-9a-f]{16}$/.test(d.tag || '') ? { a: d.tag } : {});

// Apple: a visible alert with fixed words, the same for every note.
let apnsKey = null;
let apnsJwt = { value: '', at: 0 };
const b64url = (b) => Buffer.from(b).toString('base64url');
function apnsToken() {
  if (Date.now() - apnsJwt.at < 40 * 60_000) return apnsJwt.value;
  const head = b64url(JSON.stringify({ alg: 'ES256', kid: APNS_KEY_ID }));
  const claims = b64url(JSON.stringify({ iss: APNS_TEAM, iat: Math.floor(Date.now() / 1000) }));
  const signer = createSign('SHA256'); signer.update(`${head}.${claims}`);
  const sig = signer.sign({ key: apnsKey, dsaEncoding: 'ieee-p1363' });
  apnsJwt = { value: `${head}.${claims}.${b64url(sig)}`, at: Date.now() };
  return apnsJwt.value;
}
const apnsSessions = {};
function apnsSession(envName) {
  const host = envName === 'sandbox' ? 'https://api.sandbox.push.apple.com' : 'https://api.push.apple.com';
  let s = apnsSessions[envName];
  if (!s || s.closed || s.destroyed) {
    s = http2.connect(host);
    s.on('error', () => {});
    s.on('goaway', () => s.close());
    apnsSessions[envName] = s;
  }
  return s;
}
// A connection left idle for hours can be dead without either side being told, and an alert sent
// on it goes nowhere. So when Apple doesn't answer, that connection is thrown away and the alert
// is sent once more on a new one. Both carry one collapse id, so if the first did get through, the
// phone shows one alert, not two.
async function apns(d) {
  if (!apnsKey) return false;
  const id = randomUUID();
  const first = await apnsOnce(d, id);
  if (first !== 'lost') return first;
  const second = await apnsOnce(d, id);
  log('apns retry', second === true ? 'sent' : 'failed');
  return second === 'lost' ? false : second;
}
function apnsOnce(d, id) {
  const payload = { aps: { alert: { title: 'MiniPod', body: 'New private note' }, sound: 'default', 'thread-id': 'private' }, ...accountTag(d) };
  return new Promise((resolve) => {
    const session = apnsSession(d.env);
    let done = false;
    const lost = (why) => { if (done) return; done = true; log('apns no answer:', why); session.destroy(); resolve('lost'); };
    let req;
    try { req = session.request({
      ':method': 'POST', ':path': `/3/device/${d.token}`,
      authorization: `bearer ${apnsToken()}`, 'apns-topic': APNS_TOPIC,
      'apns-push-type': 'alert', 'apns-priority': '10',
      'apns-expiration': String(Math.floor(Date.now() / 1000) + 86400), 'apns-collapse-id': id,
    }); } catch (e) { return lost(e.code || e.message); }
    let status = 0; let body = '';
    req.on('response', (h) => { status = h[':status']; });
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      if (!status) return lost('connection closed');
      done = true;
      if (status === 200) return resolve(true);
      const reason = (() => { try { return JSON.parse(body).reason; } catch { return ''; } })();
      log('apns', status, reason);
      resolve(status === 410 || reason === 'BadDeviceToken' || reason === 'Unregistered' ? 'gone' : false);
    });
    req.on('error', (e) => lost(e.code || e.message));
    req.setTimeout(10_000, () => lost('timeout'));
    req.end(JSON.stringify(payload));
  });
}

// Google: a data message with nothing about the note. It only wakes the Android app, which checks its own relays for
// the note and shows the alert itself.
async function fcm(d) {
  const data = { check: '1', ...accountTag(d) };
  const r = await fetch(`https://fcm.googleapis.com/v1/projects/${PROJECT}/messages:send`, {
    method: 'POST',
    headers: { authorization: `Bearer ${await googleToken()}`, 'content-type': 'application/json' },
    body: JSON.stringify({ message: { token: d.token, data, android: { priority: 'HIGH', ttl: '86400s' } } }),
  }).catch(() => null);
  if (!r) return false;
  if (r.ok) return true;
  const text = await r.text();
  // Only the status and Google's error code: the rest of the answer can repeat the device token.
  log('fcm', r.status, (text.match(/"status"\s*:\s*"([A-Z_]+)"/) || [])[1] || '');
  return r.status === 404 || /UNREGISTERED/.test(text) || (r.status === 400 && /registration token/i.test(text)) ? 'gone' : false;
}

// Browsers: a push with no message at all. The browser wakes MiniPod's service worker, which
// shows "New private note". So nothing, not even the encrypted note, goes through the browser's
// push service. Signed with MiniPod's VAPID key (RFC 8292).
const WEB_PUSH_HOSTS = [/^fcm\.googleapis\.com$/, /^updates\.push\.services\.mozilla\.com$/, /^web\.push\.apple\.com$/, /\.notify\.windows\.com$/];
let vapidKey = null;
let vapidPublic = '';
const vapidJwts = new Map(); // audience -> { value, at }
function vapidAuth(audience) {
  const known = vapidJwts.get(audience);
  if (known && Date.now() - known.at < 6 * 3600_000) return known.value;
  const head = b64url(JSON.stringify({ typ: 'JWT', alg: 'ES256' }));
  const claims = b64url(JSON.stringify({ aud: audience, exp: Math.floor(Date.now() / 1000) + 12 * 3600, sub: VAPID_SUBJECT }));
  const signer = createSign('SHA256'); signer.update(`${head}.${claims}`);
  const sig = signer.sign({ key: vapidKey, dsaEncoding: 'ieee-p1363' });
  const value = `vapid t=${head}.${claims}.${b64url(sig)}, k=${vapidPublic}`;
  vapidJwts.set(audience, { value, at: Date.now() });
  return value;
}
async function webPush(d) {
  if (!vapidKey) return false;
  let url;
  try { url = new URL(JSON.parse(d.token).endpoint); } catch { return 'gone'; }
  if (url.protocol !== 'https:' || !WEB_PUSH_HOSTS.some((h) => h.test(url.hostname))) return 'gone';
  const r = await fetch(url, {
    method: 'POST',
    headers: { authorization: vapidAuth(url.origin), ttl: '86400', urgency: 'high', 'content-length': '0' },
  }).catch(() => null);
  if (!r) return false;
  if (r.ok) return true;
  log('webpush', r.status, url.hostname);
  return r.status === 404 || r.status === 410 ? 'gone' : false;
}

// ---- Housekeeping ----
setInterval(async () => {
  const now = Date.now();
  for (const [id, t] of seen) if (now - t > 3 * 3600_000) seen.delete(id);
  for (const [pk, t] of lastAlert) if (now - t > 3600_000) lastAlert.delete(pk);
  const old = now - DEVICE_DAYS * 86400_000;
  for (const d of devices.values()) if ((Number(d.updated) || 0) < old) await db.collection('minipod_push_devices').doc(d.id).delete().catch(() => {});
}, 10 * 60_000);
// Earlier versions kept the ids of people's own copies here for an hour. Nothing writes it any more.
async function forgetOldIgnores() {
  for (;;) {
    const left = await db.collection('minipod_push_ignore').limit(400).get().catch(() => null);
    if (!left?.docs.length) return;
    for (const doc of left.docs) await doc.ref.delete();
  }
}
forgetOldIgnores().catch((e) => log('clean-up error', e.message));
setInterval(() => { inboxes.clear(); scheduleRelayPlan(); }, 6 * 3600_000);

const p8 = await secret(APNS_SECRET).catch(() => '');
if (p8 && APNS_KEY_ID) { apnsKey = createPrivateKey(p8); log('Apple push ready'); }
else log('No Apple push key yet: iPhone alerts are off until it is added');
const vapidPem = await secret(VAPID_SECRET).catch(() => '');
if (vapidPem) {
  vapidKey = createPrivateKey(vapidPem);
  const jwk = createPublicKey(vapidKey).export({ format: 'jwk' });
  vapidPublic = b64url(Buffer.concat([Buffer.from([4]), Buffer.from(jwk.x, 'base64url'), Buffer.from(jwk.y, 'base64url')]));
  log('Browser push ready');
} else log('No browser push key yet: web alerts are off until it is added');
log('MiniPod push watcher started');
