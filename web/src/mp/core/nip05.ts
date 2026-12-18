// Checks a "name@domain" address: it counts only when that domain says the name is this person.
// Anyone can type any address into their profile, so the tick waits for the answer.
import { useEffect, useState } from 'react'

const known = new Map<string, Promise<boolean>>()
const MOST = 1_000_000

async function ask(address: string, pubkey: string): Promise<boolean> {
  const [name, domain, more] = address.trim().toLowerCase().split('@')
  if (more !== undefined || !/^[a-z0-9._-]+$/.test(name) || !/^([a-z0-9-]+\.)+[a-z][a-z0-9-]*[a-z0-9]$/.test(domain ?? '') || /\.(local|localhost|internal)$/.test(domain)) return false
  const r = await fetch(`https://${domain}/.well-known/nostr.json?name=${encodeURIComponent(name)}`,
    { redirect: 'error', credentials: 'omit', referrerPolicy: 'no-referrer', signal: AbortSignal.timeout(8000) })
  if (!r.ok || !r.body) return false
  const reader = r.body.getReader(), text = new TextDecoder()
  let json = '', size = 0
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    if ((size += value.length) > MOST) { void reader.cancel(); return false }
    json += text.decode(value, { stream: true })
  }
  const names = (JSON.parse(json) as { names?: Record<string, unknown> }).names
  return !!names && Object.entries(names).some(([n, pk]) => n.toLowerCase() === name && String(pk).toLowerCase() === pubkey)
}

export function checkAddress(address: string, pubkey: string): Promise<boolean> {
  const key = address + ' ' + pubkey
  let answer = known.get(key)
  if (!answer) { answer = ask(address, pubkey).catch(() => false); known.set(key, answer) }
  return answer
}

/** True once the address is proven to belong to this person. */
export function useVerified(address: string | undefined, pubkey: string): boolean {
  const key = address ? address + ' ' + pubkey : ''
  const [proven, setProven] = useState('')
  useEffect(() => {
    if (!address) return
    let here = true
    void checkAddress(address, pubkey).then(yes => { if (here && yes) setProven(key) })
    return () => { here = false }
  }, [address, pubkey, key])
  return !!key && proven === key
}
