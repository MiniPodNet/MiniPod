import type { NostrEvent } from './nostr'

// Every event from a relay is checked before it's used: relays are untrusted.
// Events arriving together are checked as one batch in a worker.

let worker: Worker | null = null
let job = 0
const jobs = new Map<number, (ok: boolean[]) => void>()
let batch: { event: NostrEvent; done: (ok: boolean) => void }[] = []
let scheduled = false

function getWorker(): Worker {
  if (!worker) {
    worker = new Worker(new URL('./verify.worker.ts', import.meta.url), { type: 'module' })
    worker.onmessage = (m: MessageEvent<{ job: number; ok: boolean[] }>) => {
      jobs.get(m.data.job)?.(m.data.ok)
      jobs.delete(m.data.job)
    }
    worker.onerror = () => {
      for (const done of jobs.values()) done([])
      jobs.clear()
      worker = null
    }
  }
  return worker
}

function flush() {
  scheduled = false
  const current = batch
  batch = []
  const id = ++job
  jobs.set(id, ok => current.forEach((item, i) => item.done(ok[i] === true)))
  getWorker().postMessage({ job: id, events: current.map(c => c.event) })
}

export function verify(event: NostrEvent): Promise<boolean> {
  return new Promise(done => {
    batch.push({ event, done })
    if (!scheduled) {
      scheduled = true
      setTimeout(flush, 12)
    }
  })
}
