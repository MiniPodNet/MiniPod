// Audio playback. One player for the feed, one for replies and previews; starting one pauses the other.
import { useSyncExternalStore } from 'react'
import { mirrorOf } from './blossom'

export type PlayState = 'idle' | 'loading' | 'playing' | 'paused' | 'failed'
export interface PlayerView { key: string; state: PlayState; time: number; duration: number; rate: number }

const RATES = [1, 1.25, 1.5, 1.75, 2, 0.75]
const all = new Set<Player>()

export class Player {
  private audio: HTMLAudioElement | null = null
  private view: PlayerView = { key: '', state: 'idle', time: 0, duration: 0, rate: 1 }
  private listeners = new Set<() => void>()
  private url = ''
  private triedMirror = false
  private blobUrl = ''
  private lastTick = 0
  /** A private clip being fetched and decrypted; `play` follows taps meanwhile. */
  private opening: { play: boolean } | null = null
  private reopen: (() => void) | null = null
  onEnded?: () => void
  onFailed?: () => void
  onTime?: (v: PlayerView) => void

  constructor() { all.add(this) }

  get current() { return this.view }
  subscribe = (l: () => void) => { this.listeners.add(l); return () => { this.listeners.delete(l) } }
  snapshot = () => this.view

  private set(patch: Partial<PlayerView>) {
    this.view = { ...this.view, ...patch }
    for (const l of this.listeners) l()
  }

  private el(): HTMLAudioElement {
    if (this.audio) return this.audio
    const a = new Audio()
    a.preload = 'auto'
    a.onplaying = () => { if (this.opening) return; for (const p of all) if (p !== this) p.pause(); this.set({ state: 'playing' }) }
    a.onpause = () => { if (!this.opening && this.view.state === 'playing' || this.view.state === 'loading') this.set({ state: 'paused' }) }
    a.onwaiting = () => { if (!this.opening && !a.paused) this.set({ state: 'loading' }) }
    a.ondurationchange = () => { if (!this.opening && Number.isFinite(a.duration)) this.set({ duration: a.duration }) }
    a.ontimeupdate = () => {
      if (this.opening) return
      const t = performance.now()
      if (t - this.lastTick < 120) return
      this.lastTick = t
      this.set({ time: a.currentTime, ...(Number.isFinite(a.duration) ? { duration: a.duration } : {}) })
      this.onTime?.(this.view)
    }
    a.onended = () => { if (this.opening) return; this.set({ state: 'paused', time: this.view.duration }); this.onEnded?.() }
    a.onerror = () => { if (!this.opening && a.getAttribute('src')) void this.recover() }
    this.audio = a
    return a
  }

  /** Its server failed: try a verified copy elsewhere, then give up on the clip. */
  private async recover() {
    const key = this.view.key, at = this.view.time
    if (!this.triedMirror && this.url.startsWith('https:')) {
      this.triedMirror = true
      this.set({ state: 'loading' })
      const copy = await mirrorOf(this.url)
      if (this.view.key !== key) { if (copy) URL.revokeObjectURL(copy); return }
      if (copy) {
        this.blobUrl = copy
        const a = this.el()
        a.src = copy
        a.playbackRate = this.view.rate
        if (at > 1) a.currentTime = at
        return this.start()
      }
    }
    this.set({ state: 'failed' })
    this.onFailed?.()
  }

  load(key: string, url: string, play = true) {
    const a = this.el()
    this.opening = null
    this.reopen = null
    if (this.blobUrl) { URL.revokeObjectURL(this.blobUrl); this.blobUrl = '' }
    this.url = url
    this.triedMirror = false
    this.set({ key, state: play ? 'loading' : 'paused', time: 0, duration: 0 })
    a.src = url
    a.playbackRate = this.view.rate
    if (play) this.start()
  }

  /** Plays a clip whose audio first has to be fetched and decrypted here. iPhones only let sound start
   *  right at the tap, so a moment of silence holds the place until the clip is ready. */
  async open(key: string, audio: () => Promise<string>) {
    const a = this.el()
    const ticket = { play: true }
    this.opening = ticket
    this.reopen = () => void this.open(key, audio)
    this.set({ key, state: 'loading', time: 0, duration: 0 })
    a.src = silence()
    a.play().catch(() => { /* starting by itself isn't allowed yet; the clip waits for a tap */ })
    for (const p of all) if (p !== this) p.pause()
    try {
      const url = await audio()
      if (this.opening === ticket) this.load(key, url, ticket.play)
    } catch {
      if (this.opening !== ticket) return
      this.opening = null
      this.set({ state: 'failed' })
      this.onFailed?.()
    }
  }

  private start() {
    const a = this.el()
    const key = this.view.key
    a.play().catch((e: DOMException) => {
      // Browsers only start sound after a tap. The clip just waits, ready to play.
      if (this.view.key === key && e.name !== 'AbortError') {
        if (e.name === 'NotAllowedError') this.set({ state: 'paused' })
      }
    })
  }

  toggle() { if (this.view.state === 'playing' || this.view.state === 'loading') this.pause(); else this.resume() }
  resume() {
    if (!this.view.key) return
    if (this.opening) { this.opening.play = true; return this.set({ state: 'loading' }) }
    if (this.view.state === 'failed' && this.reopen) return this.reopen()
    if (this.view.state === 'failed') return this.load(this.view.key, this.url)
    const a = this.el()
    if (a.ended) a.currentTime = 0
    this.set({ state: 'loading' })
    this.start()
  }
  pause() {
    if (this.opening) { this.opening.play = false; this.set({ state: 'paused' }) }
    this.audio?.pause()
  }
  stop() {
    this.opening = null
    this.reopen = null
    if (this.audio) { this.audio.pause(); this.audio.removeAttribute('src'); this.audio.load() }
    this.set({ key: '', state: 'idle', time: 0, duration: 0 })
  }
  seek(fraction: number) {
    const a = this.el()
    if (!Number.isFinite(a.duration) || !a.duration) return
    a.currentTime = Math.min(Math.max(fraction, 0), 0.99) * a.duration
    this.set({ time: a.currentTime })
  }
  skip(seconds: number) { const a = this.el(); if (Number.isFinite(a.duration)) a.currentTime = Math.min(Math.max(a.currentTime + seconds, 0), a.duration - 0.2) }
  cycleRate() {
    const rate = RATES[(RATES.indexOf(this.view.rate) + 1) % RATES.length]
    this.el().playbackRate = rate
    this.set({ rate })
  }
}

let silent = ''
/** A tenth of a second of silence (8 kHz, 8 bit, mono). */
function silence(): string {
  if (silent) return silent
  const size = 800, v = new DataView(new ArrayBuffer(44 + size))
  const text = (at: number, s: string) => [...s].forEach((c, i) => v.setUint8(at + i, c.charCodeAt(0)))
  text(0, 'RIFF'); v.setUint32(4, 36 + size, true); text(8, 'WAVEfmt '); v.setUint32(16, 16, true)
  v.setUint16(20, 1, true); v.setUint16(22, 1, true); v.setUint32(24, 8000, true); v.setUint32(28, 8000, true)
  v.setUint16(32, 1, true); v.setUint16(34, 8, true); text(36, 'data'); v.setUint32(40, size, true)
  for (let i = 44; i < 44 + size; i++) v.setUint8(i, 128)
  return silent = URL.createObjectURL(new Blob([v], { type: 'audio/wav' }))
}

export const feedPlayer = new Player()
/** Replies, someone's profile, search results, recordings: everything that isn't the feed. */
export const sidePlayer = new Player()

export const usePlayer = (p: Player) => useSyncExternalStore(p.subscribe, p.snapshot)

/** Only re-renders when this key starts or stops being the current one, or plays or pauses. */
export function usePlaying(p: Player, key: string): { current: boolean; playing: boolean } {
  const s = useSyncExternalStore(p.subscribe, () => {
    const v = p.snapshot()
    return v.key !== key ? 0 : v.state === 'playing' || v.state === 'loading' ? 2 : 1
  })
  return { current: s > 0, playing: s === 2 }
}

// Warms up the next clip, so auto-advance starts without a gap.
let warm: HTMLAudioElement | null = null
export function preload(url: string) {
  const connection = (navigator as { connection?: { saveData?: boolean } }).connection
  if (connection?.saveData || warm?.src === url) return
  warm ??= new Audio()
  warm.preload = 'auto'
  warm.muted = true
  warm.src = url
}

/** Lock screen and headphone controls. */
export function setMediaSession(meta: { title: string; artist: string; artwork?: string }, on: { next: () => void; previous: () => void }) {
  const session = navigator.mediaSession
  if (!session || typeof MediaMetadata === 'undefined') return
  session.metadata = new MediaMetadata({
    title: meta.title, artist: meta.artist, album: 'MiniPod',
    artwork: meta.artwork ? [{ src: meta.artwork }] : [{ src: '/pwa-512x512.png', sizes: '512x512', type: 'image/png' }],
  })
  const handle = (a: MediaSessionAction, fn: MediaSessionActionHandler) => { try { session.setActionHandler(a, fn) } catch { /* not supported */ } }
  handle('play', () => feedPlayer.resume())
  handle('pause', () => feedPlayer.pause())
  handle('nexttrack', on.next)
  handle('previoustrack', on.previous)
  handle('seekbackward', () => feedPlayer.skip(-10))
  handle('seekforward', () => feedPlayer.skip(10))
}
