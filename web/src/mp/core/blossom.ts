// Uploading audio to Blossom servers (BUD-01/02). Mirrors iOS BlossomUploader.
import { bytesToHex } from '@noble/hashes/utils'
import { finalizeEvent, generateSecretKey } from 'nostr-tools'
import { Kind, now, publicHttps, type NostrEvent } from './nostr'
import { pool } from './relays'

const FALLBACKS = ['https://blossom.band', 'https://cdn.satellite.earth', 'https://nostr.download']

/** Servers that take encrypted private notes (most refuse files they can't recognise as audio). Run by
 *  different people: some internet providers block single servers. Tested 9 Dec 2026. */
export const PRIVATE_SERVERS = ['https://blossom.ditto.pub', 'https://nostr.download', 'https://blossom.data.haus', 'https://blossom.yakihonne.com']

export async function sha256(data: ArrayBuffer): Promise<string> {
  return bytesToHex(new Uint8Array(await crypto.subtle.digest('SHA-256', data)))
}

/** The person's own media servers (kind 10063), or the fallbacks. */
export async function serversFor(pubkey: string): Promise<string[]> {
  const events = await pool.query([{ authors: [pubkey], kinds: [Kind.blossomServers], limit: 10 }], { timeout: 4000, quorum: 0.6 })
  const latest = events.sort((a, b) => b.created_at - a.created_at)[0]
  const own = (latest?.tags ?? []).filter(t => t[0] === 'server').map(t => publicHttps(t[1])?.replace(/\/+$/, '')).filter((u): u is string => !!u)
  return own.length ? [...new Set(own)] : FALLBACKS
}

type Sign = (t: { kind: number; created_at?: number; tags: string[][]; content: string }) => Promise<NostrEvent>

async function permission(hash: string, sign: Sign): Promise<string> {
  const auth = await sign({
    kind: Kind.blossomAuth, content: 'Upload voice clip',
    tags: [['t', 'upload'], ['expiration', String(now() + 3600)], ['x', hash]],
  })
  return 'Nostr ' + btoa(unescape(encodeURIComponent(JSON.stringify(auth))))
}

/** Stores an encrypted private note on two servers, so one being down or blocked doesn't make it
 *  unplayable. The user signs once; the signature covers this file on any server. */
export async function uploadPrivateNote(blob: Blob, sign: Sign, oneTimeKey = generateSecretKey()): Promise<string[]> {
  const hash = await sha256(await blob.arrayBuffer())
  // Signed with a key made for this one file and then forgotten, so the media server can't tell whose
  // note it is. The person's own key is used only with a server that answered and refused that key
  // (some accept known accounts only); a server that timed out or couldn't be reached never gets it.
  const oneTime: Sign = async t => finalizeEvent({ ...t, created_at: t.created_at ?? now() }, oneTimeKey) as NostrEvent
  const urls: string[] = []
  const refused: string[] = []
  const header = await permission(hash, oneTime)
  for (const server of PRIVATE_SERVERS) {
    if (urls.length === 2) break
    try { urls.push(await put(server, blob, hash, header, () => {}, 25_000)) } catch (e) { if (e instanceof Refused) refused.push(server) }
  }
  if (urls.length || !refused.length) return urls
  let own: string
  try { own = await permission(hash, sign) } catch { return [] }
  for (const server of refused) {
    if (urls.length === 2) break
    try { urls.push(await put(server, blob, hash, own, () => {}, 25_000)) } catch { /* try the next one */ }
  }
  return urls
}

/** Deletes a private note's file with the one-time key it was stored with. Best effort: a server that
 *  can't be reached keeps a scrambled file nobody has the key to. `stored`: where the file is, asked
 *  as well as the usual servers. Returns how many servers said it's deleted. */
export async function deletePrivateNote(hash: string, oneTimeKey: Uint8Array, stored: string[] = []): Promise<number> {
  const auth = finalizeEvent({ kind: Kind.blossomAuth, created_at: now(), content: 'Delete voice note', tags: [['t', 'delete'], ['expiration', String(now() + 600)], ['x', hash]] }, oneTimeKey)
  const header = 'Nostr ' + btoa(JSON.stringify(auth))
  const servers = [...new Set([...PRIVATE_SERVERS, ...stored.map(u => new URL(u).origin)])]
  const answers = await Promise.all(servers.map(s => fetch(`${s}/${hash}`, { method: 'DELETE', headers: { Authorization: header }, credentials: 'omit', signal: AbortSignal.timeout(10_000) }).then(r => r.ok, () => false)))
  return answers.filter(Boolean).length
}

/** The server answered and said no to this permission (as opposed to not answering at all). */
class Refused extends Error {}

export async function upload(blob: Blob, pubkey: string, sign: Sign, onProgress: (fraction: number) => void): Promise<string> {
  const hash = await sha256(await blob.arrayBuffer())
  const header = await permission(hash, sign)
  let last: Error = new Error("Couldn't upload the clip. Check your connection and try again.")
  for (const server of await serversFor(pubkey)) {
    try { return await put(server, blob, hash, header, onProgress) } catch (e) { last = e as Error; onProgress(0) }
  }
  throw last
}

function put(server: string, blob: Blob, hash: string, auth: string, onProgress: (f: number) => void, timeout = 120_000): Promise<string> {
  return new Promise((resolve, reject) => {
    const request = new XMLHttpRequest()
    request.open('PUT', server + '/upload')
    request.setRequestHeader('Content-Type', blob.type || 'application/octet-stream')
    request.setRequestHeader('Accept', 'application/json')
    request.setRequestHeader('Authorization', auth)
    request.timeout = timeout
    request.upload.onprogress = e => { if (e.lengthComputable) onProgress(e.loaded / e.total) }
    request.onerror = request.ontimeout = () => reject(new Error("Couldn't upload the clip. Check your connection and try again."))
    request.onload = () => {
      if (request.status === 401 || request.status === 403) return reject(new Refused(`Upload failed (${request.status}).`))
      if (request.status < 200 || request.status >= 300) return reject(new Error(`Upload failed (${request.status}).`))
      try {
        const d = JSON.parse(request.responseText) as { url?: string; sha256?: string }
        // The server must confirm it stored these exact bytes at a public address, because that
        // address is published permanently under the person's name.
        const url = publicHttps(d.url)
        if (!url || d.sha256?.toLowerCase() !== hash) throw new Error()
        resolve(url)
      } catch { reject(new Error("The media server's answer couldn't be read.")) }
    }
    request.send(blob)
  })
}

/** A verified copy of a clip from another server, when its own server fails. */
export async function mirrorOf(url: string): Promise<string | null> {
  const hash = /([0-9a-f]{64})(?:\.[a-z0-9]+)?$/i.exec(url.split('?')[0])?.[1].toLowerCase()
  if (!hash) return null
  const own = new URL(url).hostname
  for (const server of ['https://blossom.primal.net', ...FALLBACKS]) {
    if (new URL(server).hostname === own) continue
    try {
      const response = await fetch(`${server}/${hash}`, { signal: AbortSignal.timeout(8000), credentials: 'omit' })
      if (!response.ok || Number(response.headers.get('content-length') ?? 0) > 30_000_000) continue
      const blob = await response.blob()
      if (await sha256(await blob.arrayBuffer()) === hash) return URL.createObjectURL(blob)
    } catch { /* try the next one */ }
  }
  return null
}
