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

/** A batch the worker hasn't answered in this time counts as not verified (fails closed). */
const JOB_TIMEOUT_MS = 10_000

function flush() {
  scheduled = false
  const current = batch
  batch = []
  const id = ++job
  const timer = setTimeout(() => { jobs.get(id)?.([]); jobs.delete(id) }, JOB_TIMEOUT_MS)
  jobs.set(id, ok => { clearTimeout(timer); current.forEach((item, i) => item.done(ok[i] === true)) })
  // A browser that blocks workers (or a module that fails to load) throws here: nothing is verified,
  // and nothing waits forever.
  try { getWorker().postMessage({ job: id, events: current.map(c => c.event) }) } catch {
    worker = null
    jobs.get(id)?.([])
    jobs.delete(id)
  }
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
