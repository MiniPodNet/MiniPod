// The cassette and the dot screens. Mirrors iOS MPCassette.swift and Android MPCassette.kt.
// The playing clip is a cassette: two reels turn like real tape (the left one empties, the right one
// fills, the emptier reel spins faster), the tape runs round two rollers, and the clip's dot waveform
// sits between the reels, lit in the signal colour as it plays with a white column for the playhead.
// Tap or drag across the window to jump.
import { useEffect, useRef, type ReactNode } from 'react'
import { cx } from './kit'

// MARK: Dot waveform helpers

function waveLevel(i: number, seed: number) {
  const wave = Math.abs(Math.sin((i + 3) * ((seed % 97) * 0.13 + 2.4) * 0.61))
  return (i * 7 + seed * 3) % 11 === 0 ? 0.62 + wave * 0.3 : 0.18 + wave * 0.34
}

/** How many dots are lit in a column: the same shape for a clip everywhere (and on the phones). */
export function litRows(column: number, seed: number, rows: number) {
  const texture = Math.min(1, Math.max(0, (waveLevel(column, seed) - 0.16) / 0.76))
  const s = seed % 97
  const phrase = 0.5 + 0.5 * Math.sin(column * 0.21 + s * 0.7)
  const breath = 0.5 + 0.5 * Math.sin(column * 0.083 + s * 0.31)
  const jitter = 0.5 + 0.5 * Math.sin(column * 1.9 + s * 2.3) * Math.cos(column * 0.7 + s)
  const shape = 0.12 + 0.88 * (0.3 * phrase + 0.15 * breath + 0.3 * texture + 0.25 * jitter)
  return Math.min(rows, Math.max(1, Math.round(shape * rows)))
}

/** "02:05". */
export const clock2 = (s: number) => `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(Math.floor(s % 60)).padStart(2, '0')}`

const css = (el: Element, name: string) => getComputedStyle(el).getPropertyValue(name).trim()

// MARK: Cassette screen

const CY = 54, INSET = 40, R_MIN = 22.5, R_MAX = 52, R_HUB = 20, DOTS_INSET = 98, DOTS_TOP = 22, DOTS_HEIGHT = 42, DOT_ROWS = 6

function reelRadii(progress: number): [number, number] {
  const f = Math.min(1, Math.max(0, progress))
  const a = R_MIN * R_MIN, b = R_MAX * R_MAX - a
  return [Math.sqrt(a + b * (1 - f)), Math.sqrt(a + b * f)]
}

interface Motion { angleL: number; angleR: number; speed: number; burst: number; last: number; lastProgress: number }

export function CassetteScreen({ seed, progress, playing, elapsed, length, rate = 1, loading = false, silent = false, counter, onSeek }: {
  seed: number; progress: number; playing: boolean; elapsed: number; length: number; rate?: number; loading?: boolean; silent?: boolean
  counter?: string; onSeek?: (f: number) => void
}) {
  const canvas = useRef<HTMLCanvasElement>(null)
  const box = useRef<HTMLDivElement>(null)
  const motion = useRef<Motion>({ angleL: 0, angleR: 40, speed: 0, burst: 0, last: 0, lastProgress: -1 })
  const live = useRef({ progress, playing, rate, length, seed })
  live.current = { progress, playing, rate, length, seed }

  // Draws a frame; while the reels move it keeps drawing, about 30 times a second.
  const frame = useRef(0)
  const paint = useRef<(t: number) => void>(() => {})
  paint.current = (t: number) => {
    // The reels turn smoothly at 30 drawings a second; more only costs battery.
    if (live.current.playing && t - motion.current.last < 30) { frame.current = requestAnimationFrame(t2 => paint.current(t2)); return }
    // Hidden (another tab is open): drawing starts again when it's back on screen.
    frame.current = 0
    const c = canvas.current
    if (!c) return
    const w = c.clientWidth, h = c.clientHeight
    if (!w || !h) return
    const scale = Math.min(window.devicePixelRatio || 1, 3)
    if (c.width !== Math.round(w * scale)) { c.width = Math.round(w * scale); c.height = Math.round(h * scale) }
    const g = c.getContext('2d')
    if (!g) return
    g.setTransform(scale, 0, 0, scale, 0, 0)
    const m = motion.current, v = live.current
    advance(m, t, v.progress, v.playing, v.rate, v.length)
    drawDeck(g, w, h, m, v.progress)
    drawDots(g, w, v.seed, v.progress, css(c, '--signal') || '#ff6a1a')
    drawGlass(g, w, h)
    const moving = v.playing || m.speed > 0.01 || m.burst !== 0
    frame.current = moving ? requestAnimationFrame(t2 => paint.current(t2)) : 0
  }
  useEffect(() => {
    if (!frame.current) frame.current = requestAnimationFrame(t => paint.current(t))
  }, [progress, playing, rate, seed])
  useEffect(() => {
    const c = canvas.current
    if (!c) return
    const watch = new ResizeObserver(() => { if (!frame.current) frame.current = requestAnimationFrame(t => paint.current(t)) })
    watch.observe(c)
    return () => { watch.disconnect(); cancelAnimationFrame(frame.current); frame.current = 0 }
  }, [])

  const fraction = (x: number) => {
    const r = box.current!.getBoundingClientRect()
    return Math.min(0.99, Math.max(0, (x - r.left - DOTS_INSET) / Math.max(1, r.width - 2 * DOTS_INSET)))
  }
  const status = silent ? 'NO AUDIO' : playing ? 'PLAYING' : loading ? 'LOADING' : progress >= 0.995 ? 'NEXT' : 'PAUSED'
  const text = silent ? status : `${status} • ${clock2(elapsed)}${length > 0 ? ` / ${clock2(length)}` : ''}`
  const down = useRef<number | null>(null)
  return (
    <div
      ref={box} className="cassette" role="slider" tabIndex={0} aria-label={playing ? 'Playing' : 'Paused'}
      aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(progress * 100)} aria-valuetext={`${Math.round(progress * 100)} percent played`}
      onKeyDown={e => {
        const d = e.key === 'ArrowRight' ? 0.05 : e.key === 'ArrowLeft' ? -0.05 : 0
        if (d && onSeek) { e.preventDefault(); e.stopPropagation(); onSeek(Math.min(0.99, Math.max(0, progress + d))) }
      }}
      onPointerDown={e => { down.current = e.clientY }}
      onPointerUp={e => {
        const y = down.current
        down.current = null
        // An up or down swipe is left to the page.
        if (y !== null && Math.abs(e.clientY - y) < 24) onSeek?.(fraction(e.clientX))
      }}
    >
      <canvas ref={canvas} aria-hidden="true" />
      {counter && <span className="counter" aria-hidden="true">{counter}</span>}
      <span className="status num" aria-hidden="true"><i className={cx(playing && 'on')} />{text}</span>
    </div>
  )
}

/** One cassette frame, for the share video: reels at the given angles, the clip's dots, the glass. */
export function drawCassette(g: CanvasRenderingContext2D, w: number, h: number, angles: [number, number], progress: number, seed: number, signal: string) {
  const m: Motion = { angleL: angles[0], angleR: angles[1], speed: 0, burst: 0, last: 0, lastProgress: progress }
  drawDeck(g, w, h, m, progress)
  drawDots(g, w, seed, progress, signal)
  drawGlass(g, w, h)
}
export { reelRadii }

function advance(m: Motion, t: number, progress: number, playing: boolean, rate: number, length: number) {
  const dt = m.last ? Math.min(0.05, Math.max(0, (t - m.last) / 1000)) : 0
  m.last = t
  if (m.lastProgress >= 0) {
    const jump = progress - m.lastProgress
    // A jump makes the reels whirr for a moment, even while paused.
    if (Math.abs(jump) > 0.02) m.burst += jump * 3.4 * Math.max(length, 30)
  }
  m.lastProgress = progress
  const target = playing ? Math.max(rate, 0.5) : 0
  m.speed += (target - m.speed) * Math.min(1, dt * (playing ? 5 : 2.4))
  if (!playing && m.speed < 0.01) m.speed = 0
  const v = m.speed * 60 + m.burst
  m.burst *= Math.pow(0.02, dt)
  if (Math.abs(m.burst) < 0.5) m.burst = 0
  const [rL, rR] = reelRadii(progress)
  m.angleL += v / rL * dt
  m.angleR += v / rR * dt
}

function vgrad(g: CanvasRenderingContext2D, y0: number, y1: number, stops: [number, string][]) {
  const gr = g.createLinearGradient(0, y0, 0, y1)
  for (const [o, c] of stops) gr.addColorStop(o, c)
  return gr
}

function circle(g: CanvasRenderingContext2D, x: number, y: number, r: number) { g.beginPath(); g.arc(x, y, Math.max(0, r), 0, Math.PI * 2) }

function drawDeck(g: CanvasRenderingContext2D, w: number, h: number, m: Motion, progress: number) {
  g.fillStyle = vgrad(g, 0, h, [[0, '#1e1e22'], [0.5, '#07070a'], [1, '#030303']])
  g.fillRect(0, 0, w, h)
  const [rL, rR] = reelRadii(progress)
  drawReel(g, INSET, CY, rL, m.angleL)
  drawReel(g, w - INSET, CY, rR, m.angleR)

  // Tape: off the bottom of each pack, round the rollers, along the bottom.
  const rollY = h - 12, roll = 4.2
  const lRoll = { x: w * 0.29, y: rollY - roll }, rRoll = { x: w * 0.71, y: rollY - roll }
  const tl = tangent(INSET, CY, rL, lRoll, 1), tr = tangent(w - INSET, CY, rR, rRoll, -1)
  g.beginPath(); g.moveTo(tl.x, tl.y); g.lineTo(lRoll.x, lRoll.y); g.lineTo(rRoll.x, rRoll.y); g.lineTo(tr.x, tr.y)
  g.lineCap = 'round'; g.lineJoin = 'round'
  g.strokeStyle = vgrad(g, rollY - 8, rollY, [[0, '#8b5733'], [1, '#3d2314']]); g.lineWidth = 2.6; g.stroke()
  g.strokeStyle = 'rgba(255,204,161,.28)'; g.lineWidth = 0.7; g.stroke()
  for (const x of [w * 0.29, w * 0.71]) {
    circle(g, x, rollY, roll + 1.6); g.fillStyle = '#0d0d0e'; g.fill()
    const rg = g.createRadialGradient(x - 1.3, rollY - 1.4, 0, x - 1.3, rollY - 1.4, roll * 1.4)
    rg.addColorStop(0, '#f4f4f6'); rg.addColorStop(1, '#77777d')
    circle(g, x, rollY, roll); g.fillStyle = rg; g.fill()
    circle(g, x, rollY, 1.3); g.fillStyle = '#2a2a2c'; g.fill()
  }
  // Smoked glass over the reels and tape, and shade at the side walls.
  g.fillStyle = vgrad(g, 0, h, [[0, 'rgba(38,38,43,.22)'], [1, 'rgba(0,0,0,.3)']]); g.fillRect(0, 0, w, h)
  let side = g.createLinearGradient(0, 0, 26, 0); side.addColorStop(0, 'rgba(0,0,0,.75)'); side.addColorStop(1, 'transparent')
  g.fillStyle = side; g.fillRect(0, 0, 26, h)
  side = g.createLinearGradient(w - 26, 0, w, 0); side.addColorStop(0, 'transparent'); side.addColorStop(1, 'rgba(0,0,0,.75)')
  g.fillStyle = side; g.fillRect(w - 26, 0, 26, h)
}

function drawReel(g: CanvasRenderingContext2D, cx0: number, cy0: number, radius: number, angle: number) {
  const rad = angle * Math.PI / 180
  g.save()
  g.translate(cx0, cy0)
  // Clear flange with three spokes (seen as the tape runs out).
  g.save(); g.rotate(rad)
  circle(g, 0, 0, R_MAX + 2); g.fillStyle = 'rgba(255,255,255,.018)'; g.fill()
  g.strokeStyle = 'rgba(255,255,255,.09)'; g.lineWidth = 0.8; g.stroke()
  for (let k = 0; k < 3; k++) {
    g.save(); g.rotate(k * 2 * Math.PI / 3)
    g.beginPath(); g.roundRect ? g.roundRect(-3, -R_MAX, 6, R_MAX - R_HUB, 2) : g.rect(-3, -R_MAX, 6, R_MAX - R_HUB)
    g.fillStyle = 'rgba(255,255,255,.035)'; g.fill(); g.strokeStyle = 'rgba(255,255,255,.07)'; g.lineWidth = 0.6; g.stroke()
    g.restore()
  }
  g.restore()
  // Wound tape: brown pack with winding grooves and a fixed soft sheen.
  const pack = g.createRadialGradient(0, 0, 0, 0, 0, R_MAX)
  pack.addColorStop(0, '#3a2216'); pack.addColorStop(0.55, '#5b3622'); pack.addColorStop(0.9, '#4a2b1a'); pack.addColorStop(1, '#2a170d')
  circle(g, 0, 0, radius); g.fillStyle = pack; g.fill()
  g.lineWidth = 0.55
  for (let q = R_MIN + 1, i = 0; q < radius; q += 1.7, i++) {
    circle(g, 0, 0, q); g.strokeStyle = i % 3 === 0 ? 'rgba(0,0,0,.32)' : 'rgba(0,0,0,.14)'; g.stroke()
  }
  const sheen = g.createLinearGradient(-radius, -radius, radius, radius)
  sheen.addColorStop(0, 'rgba(255,214,179,.26)'); sheen.addColorStop(0.35, 'rgba(255,214,179,.05)'); sheen.addColorStop(0.6, 'transparent'); sheen.addColorStop(1, 'rgba(0,0,0,.35)')
  circle(g, 0, 0, radius); g.fillStyle = sheen; g.fill()
  g.strokeStyle = 'rgba(0,0,0,.55)'; g.lineWidth = 1.2; g.stroke()
  // Hub: white with six drive teeth and a clamp notch, so it's clear it turns.
  g.save(); g.rotate(rad)
  const hub = g.createLinearGradient(-R_HUB, -R_HUB, R_HUB, R_HUB)
  hub.addColorStop(0, '#f0f0f3'); hub.addColorStop(0.5, '#7d7d84'); hub.addColorStop(1, '#f0f0f3')
  circle(g, 0, 0, R_HUB); g.fillStyle = hub; g.fill()
  g.strokeStyle = 'rgba(0,0,0,.5)'; g.lineWidth = 0.8; g.stroke()
  circle(g, 0, 0, R_HUB - 3.2); g.strokeStyle = 'rgba(0,0,0,.18)'; g.lineWidth = 1; g.stroke()
  g.fillStyle = '#1a1a1c'; g.fillRect(-2, -R_HUB - 0.2, 4, 5)
  circle(g, 0, 0, 11.6); g.fillStyle = '#0b0b0c'; g.fill()
  g.fillStyle = '#c9c9ce'
  for (let k = 0; k < 6; k++) {
    g.save(); g.rotate(k * Math.PI / 3)
    g.beginPath(); g.moveTo(-2.4, -11.6); g.lineTo(0, -7.6); g.lineTo(2.4, -11.6); g.closePath(); g.fill()
    g.restore()
  }
  g.restore()
  // A small fixed shine on the hub.
  g.save(); g.rotate(-35 * Math.PI / 180)
  g.beginPath(); g.ellipse(-7, -11, 7, 2.6, 0, 0, Math.PI * 2); g.fillStyle = 'rgba(255,255,255,.22)'; g.fill()
  g.restore()
  g.restore()
}

function drawDots(g: CanvasRenderingContext2D, w: number, seed: number, progress: number, signal: string) {
  const width = w - 2 * DOTS_INSET
  if (width <= 40) return
  const columns = Math.max(10, Math.floor(width / 4.7))
  const cw = width / columns, ch = DOTS_HEIGHT / DOT_ROWS
  const r = Math.min(cw, ch) * 0.36
  const head = Math.min(columns - 1, Math.floor(progress * columns))
  for (let col = 0; col < columns; col++) {
    const lit = litRows(col, seed, DOT_ROWS)
    for (let row = 0; row < DOT_ROWS; row++) {
      const x = DOTS_INSET + (col + 0.5) * cw, y = DOTS_TOP + DOTS_HEIGHT - (row + 0.5) * ch
      const on = row < lit
      // Glow is a soft larger dot behind, not a shadow filter per dot.
      if (on && progress > 0 && col === head) {
        circle(g, x, y, r * 1.8); g.fillStyle = 'rgba(255,255,255,.22)'; g.fill()
        circle(g, x, y, r); g.fillStyle = '#fff'; g.fill()
      } else if (on && col / columns < progress) {
        g.globalAlpha = 0.22; circle(g, x, y, r * 1.6); g.fillStyle = signal; g.fill(); g.globalAlpha = 1
        circle(g, x, y, r); g.fill()
      } else {
        circle(g, x, y, r); g.fillStyle = on ? '#5c5c58' : '#1b1b1b'; g.fill()
      }
    }
  }
}

function drawGlass(g: CanvasRenderingContext2D, w: number, h: number) {
  const a = g.createLinearGradient(0, 0, w, h * 0.45)
  a.addColorStop(0.04, 'transparent'); a.addColorStop(0.1, 'rgba(255,255,255,.08)'); a.addColorStop(0.22, 'rgba(255,255,255,.025)')
  a.addColorStop(0.3, 'transparent'); a.addColorStop(0.62, 'transparent'); a.addColorStop(0.68, 'rgba(255,255,255,.04)'); a.addColorStop(0.74, 'transparent')
  g.fillStyle = a; g.fillRect(0, 0, w, h)
  g.fillStyle = vgrad(g, 0, h * 0.22, [[0, 'rgba(255,255,255,.07)'], [1, 'transparent']]); g.fillRect(0, 0, w, h * 0.22)
  g.strokeStyle = 'rgba(255,255,255,.22)'; g.lineWidth = 1
  g.beginPath(); g.moveTo(10, 0.5); g.lineTo(w - 10, 0.5); g.stroke()
}

/** Where the tape leaves a pack on its way to a roller. */
function tangent(cx0: number, cy0: number, radius: number, p: { x: number; y: number }, side: number) {
  const dx = p.x - cx0, dy = p.y - cy0
  const d = Math.max(radius + 0.1, Math.hypot(dx, dy))
  const ang = Math.atan2(dy, dx) + side * Math.acos(Math.min(1, radius / d))
  return { x: cx0 + radius * Math.cos(ang), y: cy0 + radius * Math.sin(ang) }
}

// MARK: Keys and buttons

/** A raised key that presses down. `glow` rings it in the signal colour (play/pause). */
export function Key({ label, glow, onClick, children, style, className }: { label: string; glow?: boolean; onClick: () => void; children: ReactNode; style?: React.CSSProperties; className?: string }) {
  return (
    <button type="button" className={cx('key', glow && 'glow', className)} aria-label={label} onClick={onClick} style={style}>
      <span>{children}</span>
    </button>
  )
}

// MARK: Dot screens and small dots

/** A small grey dot waveform for cards waiting to play, matching the dot screen. */
export function MiniDots({ seed, columns = 9, rows = 4 }: { seed: number; columns?: number; rows?: number }) {
  const dot = 3.5, gap = 2
  const w = columns * dot + (columns - 1) * gap, h = rows * dot + (rows - 1) * gap
  const dots: ReactNode[] = []
  for (let c = 0; c < columns; c++) {
    const lit = litRows(c, seed, rows)
    for (let r = 0; r < rows; r++) {
      dots.push(<circle key={`${c}.${r}`} cx={c * (dot + gap) + dot / 2} cy={h - r * (dot + gap) - dot / 2} r={dot / 2} className={r < lit ? 'lit' : undefined} />)
    }
  }
  return <svg className="minidots" width={w} height={h} aria-hidden="true">{dots}</svg>
}

