// The building blocks of the screens. Mirrors iOS MPComponents.
import { memo, useEffect, useLayoutEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react'
import {
  Bookmark, Check, ChevronDown, CircleCheck, CirclePlus, Heart, MessageCircle, Pause, Play, Repeat2, Share, Zap, type LucideIcon,
} from 'lucide-react'
import type { Clip } from '../core/posts'
import { shortCount } from '../core/nostr'

export const cx = (...c: (string | false | undefined | null)[]) => c.filter(Boolean).join(' ')

export function Mark({ size = 36 }: { size?: number }) {
  return <span className="mark" role="img" aria-label="MiniPod" style={{ width: size, height: size, borderRadius: size * 0.26 }}>
    <svg viewBox="-16.9 -17.9 133.8 133.8" width={size} height={size} aria-hidden="true"><path fill="#fff" fillRule="evenodd" d={CUT_M} /></svg>
  </span>
}

/** The MiniPod "m", with the slash cut through its stem (logo artwork, in a 100 by 100 box). */
export const CUT_M = 'M4 20 H21 L4 43Z M4 51 L21 28 Q28 18 40 18 Q53 18 58 29 Q66 18 78 18 Q96 18 96 40 V80 H78 V44 Q78 34 70 34 Q60 34 60 47 V80 H42 V44 Q42 34 33 34 Q22 34 22 47 V80 H4Z'

/** The MiniPod wordmark, in the colour of the text around it. */
export function Wordmark({ className }: { className?: string }) {
  return <svg className={className} viewBox="-4 -5 480 100" role="img" aria-label="MiniPod">
    <g fill="currentColor" fillRule="evenodd"><path transform="translate(0 0)" d="M0 0H20L0 27Z M0 36L25 0H27L50 55L73 0H100V90H80V33L57 90H43L20 33V90H0Z" /><path transform="translate(114 0)" d="M0 25H19V90H0Z M-1 9a10.5 10.5 0 1 0 21 0a10.5 10.5 0 1 0 -21 0Z" /><path transform="translate(146 0)" d="M0 25H18V34Q25 23 39 23C55 23 63 33 63 50V90H44V54Q44 40 33 40C24 40 19 46 19 56V90H0Z" /><path transform="translate(222 0)" d="M0 25H19V90H0Z M-1 9a10.5 10.5 0 1 0 21 0a10.5 10.5 0 1 0 -21 0Z" /><path transform="translate(255 0)" d="M0 0H36C58 0 71 11 71 31S57 63 36 63H21V90H0Z M21 18V45H35Q50 45 50 31Q50 18 35 18Z" /><path transform="translate(327 0)" d="M0 57.5a34.5 34.5 0 1 0 69 0a34.5 34.5 0 1 0 -69 0M19 57.5a15.5 17.5 0 1 0 31 0a15.5 17.5 0 1 0 -31 0" /><path transform="translate(403 0)" d="M50 -1H69V90H51V82Q44 92 30 92C12 92 0 77 0 57S12 23 30 23Q44 23 50 33Z M19 57.5a16 17.5 0 1 0 32 0a16 17.5 0 1 0 -32 0" /></g>
  </svg>
}

// MARK: Bubble

/** The card's outline, drawn as one line. A plain rounded card, as on the phones (a speech-bubble tail
 *  at the bottom left can be added with `tail`). */
export function Bubble({ playing = false, className, style, children, id, radius = 28, tail = false }: {
  playing?: boolean; className?: string; style?: CSSProperties; children: ReactNode; id?: string; radius?: number; tail?: boolean
}) {
  const ref = useRef<HTMLDivElement>(null)
  const [size, setSize] = useState({ w: 0, h: 0 })
  useLayoutEffect(() => {
    const el = ref.current
    if (!el) return
    const measure = () => setSize(s => (s.w === el.offsetWidth && s.h === el.offsetHeight ? s : { w: el.offsetWidth, h: el.offsetHeight }))
    measure()
    const watch = new ResizeObserver(measure)
    watch.observe(el)
    return () => watch.disconnect()
  }, [])
  const { w, h } = size
  const r = Math.min(radius, w / 2, h / 2)
  const end = tail
    ? `L18 ${h} L-8 ${h} Q-1 ${h - 3} 0 ${h - 20}`
    : `L${r} ${h} Q0 ${h} 0 ${h - r}`
  const path = w ? `M${r} 0 L${w - r} 0 Q${w} 0 ${w} ${r} L${w} ${h - r} Q${w} ${h} ${w - r} ${h} ${end} L0 ${r} Q0 0 ${r} 0Z` : ''
  const p = playing ? 'play' : 'card'
  return (
    <div ref={ref} id={id} className={cx('bubble', className)} style={style}>
      {path && (
        <svg className="skin" aria-hidden="true">
          <path d={path} fill="var(--bg)" />
          <path d={path} fill={`url(#mp-${p})`} />
          <path d={path} fill="none" stroke={playing ? 'var(--play-rim)' : 'var(--rim)'} />
          <path d={path} fill="none" stroke="url(#mp-light)" opacity=".5" />
        </svg>
      )}
      {children}
    </div>
  )
}

/** The gradients every bubble uses. Rendered once. */
export function BubblePaint() {
  return (
    <svg width="0" height="0" style={{ position: 'absolute' }} aria-hidden="true">
      <defs>
        {(['card', 'play'] as const).map(k => (
          <linearGradient key={k} id={`mp-${k}`} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0" style={{ stopColor: `var(--${k}-top)` }} /><stop offset="1" style={{ stopColor: `var(--${k}-bottom)` }} />
          </linearGradient>
        ))}
        <linearGradient id="mp-light" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0" style={{ stopColor: 'var(--highlight)' }} /><stop offset=".35" style={{ stopColor: 'transparent' }} />
        </linearGradient>
      </defs>
    </svg>
  )
}

// MARK: Waveform

export const seedOf = (id: string) => [...id.slice(0, 12)].reduce((n, c) => (n * 31 + c.charCodeAt(0)) % 0x7fffffff, 0)

function level(i: number, seed: number) {
  const wave = Math.abs(Math.sin((i + 3) * ((seed % 97) * 0.13 + 2.4) * 0.61))
  return (i * 7 + seed * 3) % 11 === 0 ? 0.62 + wave * 0.3 : 0.18 + wave * 0.34
}

/** The thin, quiet waveform. Tap to seek; in the full view, drag sideways too. */
export const Wave = memo(function Wave({ seed, progress = 0, bar = 1.5, gap = 2.2, height, onSeek, label }: {
  seed: number; progress?: number; bar?: number; gap?: number; height: number; onSeek?: (f: number) => void; label?: string
}) {
  const box = useRef<HTMLDivElement>(null)
  const canvas = useRef<HTMLCanvasElement>(null)
  const down = useRef<{ x: number; y: number } | null>(null)
  const [width, setWidth] = useState(0)

  useLayoutEffect(() => {
    const el = box.current
    if (!el) return
    const watch = new ResizeObserver(() => setWidth(el.clientWidth))
    watch.observe(el)
    setWidth(el.clientWidth)
    return () => watch.disconnect()
  }, [])

  useEffect(() => {
    const c = canvas.current, el = box.current
    if (!c || !el || !width) return
    const draw = () => {
      const scale = Math.min(window.devicePixelRatio || 1, 3)
      c.width = width * scale
      c.height = height * scale
      const g = c.getContext('2d')
      if (!g) return
      g.scale(scale, scale)
      const style = getComputedStyle(el)
      const accent = style.getPropertyValue('--accent'), idle = style.getPropertyValue('--wave')
      const n = Math.max(1, Math.floor((width + gap) / (bar + gap)))
      for (let i = 0; i < n; i++) {
        const h = height * level(i, seed)
        g.fillStyle = i / n < progress ? accent : idle
        g.beginPath()
        if (g.roundRect) g.roundRect(i * (bar + gap), (height - h) / 2, bar, h, bar / 2); else g.rect(i * (bar + gap), (height - h) / 2, bar, h)
        g.fill()
      }
    }
    draw()
    // A theme change repaints it.
    const root = el.closest('.mp')
    if (!root) return
    const watch = new MutationObserver(draw)
    watch.observe(root, { attributes: true, attributeFilter: ['data-style'] })
    return () => watch.disconnect()
  }, [width, height, seed, progress, bar, gap])

  const at = (x: number) => {
    const r = box.current!.getBoundingClientRect()
    return Math.min(Math.max((x - r.left) / r.width, 0), 0.99)
  }
  return (
    <div
      ref={box} className="wavebox" style={{ height, cursor: onSeek ? undefined : 'inherit' }}
      {...(onSeek ? {
        role: 'slider', tabIndex: 0, 'aria-label': label ?? 'Position', 'aria-valuemin': 0, 'aria-valuemax': 100, 'aria-valuenow': Math.round(progress * 100),
        onKeyDown: (e: React.KeyboardEvent) => {
          const d = e.key === 'ArrowRight' ? 0.05 : e.key === 'ArrowLeft' ? -0.05 : 0
          if (d) { e.preventDefault(); e.stopPropagation(); onSeek(Math.min(Math.max(progress + d, 0), 0.99)) }
        },
        onPointerDown: (e: React.PointerEvent) => { down.current = { x: e.clientX, y: e.clientY } },
        onPointerUp: (e: React.PointerEvent) => {
          const d = down.current
          down.current = null
          // An up or down swipe is left to the page.
          if (d && Math.abs(e.clientY - d.y) < 24) onSeek(at(e.clientX))
        },
      } : { 'aria-hidden': true })}
    >
      <canvas ref={canvas} className="wave" style={{ height }} />
    </div>
  )
})

// MARK: Avatar

const TINTS = ['#3C3489', '#0F6E56', '#993C1D', '#993556', '#185FA5', '#854F0B', '#3B6D11', '#5F5E5A']
const tint = (name: string) => TINTS[[...name].reduce((n, c) => (n * 31 + c.codePointAt(0)!) % 0x7fffffff, 0) % TINTS.length]

/** Faces are round (`round`); `ring` adds the thin light edge the up-next cards use. */
export function Avatar({ name, src, size = 34, round = false, ring = false }: { name: string; src?: string; size?: number; round?: boolean; ring?: boolean }) {
  const [broken, setBroken] = useState(false)
  useEffect(() => setBroken(false), [src])
  const show = src && !broken
  return (
    <span className={cx('avatar', ring && 'ring')} aria-hidden="true" style={{ width: size, height: size, borderRadius: round ? '50%' : size * 0.28, fontSize: size * 0.44, background: show ? 'var(--avatar)' : tint(name) }}>
      {[...(name || '?')][0]?.toUpperCase()}
      {show && <img src={src} alt="" loading="lazy" decoding="async" referrerPolicy="no-referrer" onError={() => setBroken(true)} />}
    </span>
  )
}

// MARK: Buttons

export function Circle({ icon: Icon, label, size = 42, onClick, dot, fill }: {
  icon: LucideIcon; label: string; size?: number; onClick: () => void; dot?: boolean; fill?: boolean
}) {
  return (
    <button type="button" className="circle glass press" style={{ width: size, height: size }} aria-label={label + (dot ? ', new' : '')} onClick={onClick}>
      <Icon size={size * 0.43} strokeWidth={2} fill={fill ? 'currentColor' : 'none'} />
      {dot && <span className="dot" style={{ top: 2, right: 1 }} />}
    </button>
  )
}

export function PlayButton({ playing, current, onClick, label }: { playing: boolean; current: boolean; onClick: () => void; label?: string }) {
  return (
    <button type="button" className={cx('play press', current && 'on')} aria-label={(playing ? 'Pause' : 'Play') + (label ? ` ${label}` : '')} onClick={onClick}>
      <span>{playing ? <Pause size={17} fill="currentColor" strokeWidth={0} /> : <Play size={17} fill="currentColor" strokeWidth={0} style={{ marginLeft: 2 }} />}</span>
    </button>
  )
}

export interface Action { id: string; icon: LucideIcon; label: string; count?: number; on?: boolean; fillOn?: boolean; run: () => void }

export function Actions({ items, quiet }: { items: Action[]; quiet?: boolean }) {
  return (
    <div className={cx('actions', quiet && 'quiet')}>
      {items.map(a => <ActionButton key={a.id} a={a} size={quiet ? 17 : 19} />)}
    </div>
  )
}
export function ActionButton({ a, size }: { a: Action; size: number }) {
  return (
    <button type="button" className={cx('act press', a.on && 'on', a.on && a.fillOn && 'fill')} aria-label={a.label} aria-pressed={a.on ?? undefined} onClick={a.run}>
      <a.icon size={size} strokeWidth={1.8} />
      {!!a.count && <span className="num">{shortCount(a.count)}</span>}
    </button>
  )
}

export const ICONS = { like: Heart, replies: MessageCircle, repost: Repeat2, zap: Zap, save: Bookmark, share: Share }

/** A clip's numbers where there's no action row. Only real numbers. */
export function CountsLine({ clip }: { clip: Clip }) {
  const items = [
    { icon: Heart, n: clip.likes, name: 'likes' }, { icon: MessageCircle, n: clip.replies, name: 'replies' },
    { icon: Repeat2, n: clip.reposts, name: 'reposts' }, { icon: Zap, n: clip.zaps, name: 'sats zapped' }, { icon: Bookmark, n: clip.saves, name: 'saves' },
  ].filter(i => i.n > 0)
  if (!items.length) return null
  return (
    <div className="counts" role="img" aria-label={items.map(i => `${i.n} ${i.name}`).join(', ')}>
      {items.map(i => <span key={i.name}><i.icon size={13} /> <span className="num">{shortCount(i.n)}</span></span>)}
    </div>
  )
}

export function Pill({ label, on, onClick, title }: { label: string; on?: boolean; onClick: () => void; title?: string }) {
  return (
    <button type="button" className={cx('pill glass press', on && 'on')} aria-label={title ?? label} aria-expanded={on} onClick={onClick}>
      {label}<ChevronDown size={14} strokeWidth={2.4} />
    </button>
  )
}

// MARK: Menus

export interface MenuItem {
  id: string; label: string; icon?: LucideIcon; check?: boolean; soon?: boolean; toggle?: boolean; mix?: boolean; onMix?: () => void; bad?: boolean; run: () => void
}

export function Menu({ items, style, label, note }: { items: (MenuItem | null)[]; style?: CSSProperties; label: string; note?: string }) {
  return (
    <div className="menu glass" style={style} role="menu" aria-label={label}>
      {items.map((m, i) => m === null ? <hr key={i} /> : (
        <div key={m.id} className="row">
          <button type="button" role="menuitem" className={cx('item hov', m.bad && 'bad')} aria-current={m.check || m.mix || undefined} onClick={m.run}>
            {m.icon && <m.icon size={19} strokeWidth={1.8} />}
            <span className="grow">{m.label}</span>
            {m.check && <Check size={17} strokeWidth={3} />}
            {m.soon && <span className="dim" style={{ fontSize: 13, fontWeight: 600 }}>Soon</span>}
            {m.toggle !== undefined && <span className={cx('knob', m.toggle && 'on')} />}
          </button>
          {m.mix !== undefined && m.onMix && (
            <button type="button" style={{ width: 48, height: 46, display: 'grid', placeItems: 'center', flex: 'none', color: m.mix ? 'var(--accent)' : 'var(--dim)' }}
              aria-label={m.mix ? `Remove ${m.label} from the mix` : `Add ${m.label} to the mix`} onClick={m.onMix}>
              {m.mix ? <CircleCheck size={22} fill="var(--accent)" stroke="var(--on-accent)" /> : <CirclePlus size={22} strokeWidth={1.6} />}
            </button>
          )}
        </div>
      ))}
      {note && <div className="meta" style={{ padding: '8px 16px 10px', fontSize: 12.5 }}>{note}</div>}
    </div>
  )
}

export function Switch({ on, onChange, title, detail }: { on: boolean; onChange: (on: boolean) => void; title: string; detail?: string }) {
  return (
    <button type="button" role="switch" aria-checked={on} className="row" style={{ gap: 12, width: '100%', minHeight: 44 }} onClick={() => onChange(!on)}>
      <span className="grow">
        <span style={{ display: 'block', fontSize: 15.5, fontWeight: 500 }}>{title}</span>
        {detail && <span className="dim" style={{ fontSize: 13 }}>{detail}</span>}
      </span>
      <span className={cx('knob', on && 'on')} />
    </button>
  )
}

export const Spinner = () => <span className="spin" role="status" aria-label="Loading" />
export const Waiting = ({ pad = 30 }: { pad?: number }) => <div className="dim" style={{ display: 'grid', placeItems: 'center', padding: pad }}><Spinner /></div>
export const Note = ({ children }: { children: ReactNode }) => <p className="dim center" style={{ fontSize: 15, padding: '22px 12px' }}>{children}</p>

export async function copy(text: string): Promise<boolean> {
  try { await navigator.clipboard.writeText(text); return true } catch {
    const t = document.createElement('textarea')
    t.value = text
    t.style.cssText = 'position:fixed;left:-9999px'
    document.body.append(t)
    t.select()
    const ok = document.execCommand('copy')
    t.remove()
    return ok
  }
}
