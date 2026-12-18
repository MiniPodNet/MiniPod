// Ask, MiniPod's AI assistant. Two eyes over a field of dots; talk or type, and it can find and play public clips. Gemini Live
// through the MiniPod Talk bridge, after a consent prompt. Mirrors iOS MPTalkView.swift and Android MPTalk.kt.
import { useEffect, useRef, useState } from 'react'
import { Keyboard, Mic, Play, Plus, Square, Volume2, VolumeX } from 'lucide-react'
import { isActive, sendText, startAsk, stopAsk, useAsk } from '../core/ask'
import { feedPlayer } from '../core/player'
import { openSheet, useApp } from '../state/app'
import { clearClips, clipTitle, hideClips, playFound, setOnPlay, useAskClips } from '../core/askClips'
import { clock } from '../core/nostr'
import { playClip } from '../state/feed'
import { nameOf } from '../state/people'
import { useAuth } from '../state/auth'
import { load, save } from '../core/storage'
import { Circle } from './kit'
import { Sheet } from './Sheet'

const CONSENT = 'mp2.askConsent.v2'
const GREETING = 'Ask me anything'

export function AskConsentSheet({ onYes }: { onYes: () => void }) {
  const close = useApp(s => s.close)
  return (
    <Sheet auto title="Ask uses Google Gemini">
      <div className="center" style={{ padding: '10px 10px 14px' }}>
        <div style={{ fontSize: 17, fontWeight: 600 }}>Ask uses Google Gemini</div>
        <p className="dim" style={{ fontSize: 14.5, marginTop: 8 }}>What you say or type is sent to Google Gemini to understand you and answer, with the titles of public clips it finds for you. Ask also remembers useful things you tell it, like your name and interests. You can see, change or delete that in Settings → Ask. Nothing is sent until you ask.</p>
      </div>
      <div className="stack" style={{ gap: 8 }}>
        <button type="button" className="btn main press" onClick={() => { save(CONSENT, true); close(); onYes() }}>Allow</button>
        <button type="button" className="btn plain press" onClick={close}>Not now</button>
      </div>
    </Sheet>
  )
}

type Mood = 'idle' | 'listening' | 'thinking' | 'speaking'

export function AskPage() {
  const { phase, heard, reply, error, muted, typed, thinking } = useAsk()
  const shown = useAskClips(s => s.shown)
  const signedIn = !!useAuth(s => s.pubkey)
  const [typing, setTyping] = useState<string | null>(null)
  const [said, setSaid] = useState('')
  const [answer, setAnswer] = useState(GREETING)
  const active = phase !== 'idle' && phase !== 'failed'
  const wasPlaying = useRef(false)
  useEffect(() => {
    setOnPlay(clip => {
      if (isActive()) stopAsk()
      wasPlaying.current = false
      useApp.getState().setTab('listen')
      playClip(clip)
    })
    return () => { if (isActive()) stopAsk() }
  }, [])
  // A typed conversation left open would use up the day's minutes while nobody is asking.
  const typedIdle = typed && phase === 'listening' && !thinking
  useEffect(() => {
    if (!typedIdle) return
    const t = setTimeout(() => {
      const s = useAsk.getState()
      setSaid(s.heard)
      if (s.reply) setAnswer(s.reply)
      stopAsk()
    }, 90_000)
    return () => clearTimeout(t)
  }, [typedIdle])
  // When the conversation ends, whatever was playing before carries on.
  const wasActive = useRef(false)
  useEffect(() => {
    if (wasActive.current && !active && wasPlaying.current) { wasPlaying.current = false; feedPlayer.resume() }
    wasActive.current = active
  }, [active])

  const begin = (text?: string) => {
    wasPlaying.current = feedPlayer.current.state === 'playing'
    feedPlayer.pause()
    if (!text) clearClips()
    void startAsk(text)
  }
  const talk = () => {
    if (active) return stopAsk()
    if (!signedIn) return openSheet({ type: 'signIn' })
    if (load<boolean>(CONSENT, false)) begin(); else openSheet({ type: 'askConsent', onYes: () => begin() })
  }
  const sendTyped = (text: string) => {
    const t = text.trim()
    if (!t) return
    if (active) { hideClips(); return sendText(t) }
    clearClips()
    if (load<boolean>(CONSENT, false)) begin(t); else openSheet({ type: 'askConsent', onYes: () => begin(t) })
  }
  const mood: Mood = phase === 'connecting' ? 'thinking' : phase === 'speaking' ? 'speaking'
    : phase === 'listening' ? (thinking ? 'thinking' : typed ? 'idle' : 'listening') : 'idle'
  // Only while something is happening: the eyes and dots say the rest.
  const status = phase === 'connecting' ? 'CONNECTING' : phase === 'speaking' ? 'SPEAKING' : phase === 'failed' ? 'NOT CONNECTED'
    : phase === 'listening' ? (typed ? (thinking ? 'THINKING' : '') : 'LISTENING') : ''
  const color = { idle: '#4a4a4e', connecting: '#f2c46b', listening: '#3ddc84', speaking: 'var(--signal)', failed: '#ff5a52' }[phase]
  const shownSaid = active ? heard : said
  const shownAnswer = phase === 'failed' ? error : active ? reply || (typed ? (thinking ? 'One moment…' : 'What else?') : phase === 'connecting' ? 'Connecting…' : 'I’m listening.') : answer

  return (
    <div className="ask">
      <DotField mood={mood} />
      <div className="col askcol">
        <div className="row" style={{ justifyContent: 'center', minHeight: 48, padding: '4px 0', position: 'relative' }}>
          {status && (
            <div className="row center" style={{ gap: 8 }} aria-label={`Status: ${status}`} aria-live="polite">
              <span style={{ width: 7, height: 7, borderRadius: 4, background: color }} />
              <span className="dim" style={{ fontSize: 11, fontWeight: 600, fontFamily: 'var(--mono)', letterSpacing: 2 }}>{status}</span>
            </div>
          )}
          {(active || shownAnswer !== GREETING || shown.length > 0) && (
            <div style={{ position: 'absolute', right: 0 }}>
              <Circle icon={Plus} label="New conversation" size={40} onClick={() => { if (active) stopAsk(); clearClips(); setSaid(''); setAnswer(GREETING); useAsk.setState({ heard: '', reply: '', error: '', phase: 'idle' }) }} />
            </div>
          )}
        </div>
        <Eyes happy={phase === 'speaking'} mood={mood} />
        <div className="stack center askwords" style={{ gap: 8 }} aria-live="polite">
          {shownSaid && <p style={{ fontSize: 14.5, color: '#a9a9ae' }} className="three">{shownSaid}</p>}
          <p style={{ fontSize: 18, fontWeight: 500, color: 'var(--hi)', lineHeight: 1.35 }}>{shownAnswer}</p>
        </div>
        {shown.length > 0 && (
          <div className="stack" style={{ gap: 8, marginTop: 4 }}>
            {shown.slice(0, 3).map((c, i) => (
              <button key={c.id} type="button" className="panel row press" style={{ gap: 12, minHeight: 50, padding: '0 14px', borderRadius: 16, textAlign: 'left' }}
                aria-label={`Play ${clipTitle(c)} by ${nameOf(c.pubkey, c.name)}`} onClick={() => playFound(c)}>
                <b className="dim" style={{ width: 14, fontSize: 13 }}>{i + 1}</b>
                <span className="grow" style={{ minWidth: 0 }}>
                  <span className="one" style={{ display: 'block', fontSize: 15, fontWeight: 600, color: 'var(--hi)' }}>{clipTitle(c)}</span>
                  <span className="meta one" style={{ display: 'block' }}>{nameOf(c.pubkey, c.name)}{c.duration ? ` · ${clock(c.duration)}` : ''}</span>
                </span>
                <Play size={16} fill="currentColor" style={{ color: 'var(--signal)' }} />
              </button>
            ))}
          </div>
        )}
        <div className="grow" />
        <div className="row" style={{ gap: 34, justifyContent: 'center' }}>
          <Circle icon={Keyboard} label="Type instead" size={46} onClick={() => (signedIn ? setTyping('') : openSheet({ type: 'signIn' }))} />
          <button type="button" className="askmic press" aria-label={active ? 'Stop talking' : 'Talk'} onClick={talk}>
            {active ? <Square size={24} fill="currentColor" strokeWidth={0} /> : <Mic size={28} />}
          </button>
          <Circle icon={muted ? VolumeX : Volume2} label={muted ? 'Unmute replies' : 'Mute replies'} size={46} onClick={() => useAsk.setState({ muted: !muted })} />
        </div>
      </div>
      {typing !== null && (
        <div className="sheetwrap" onClick={e => { if (e.target === e.currentTarget) setTyping(null) }}>
          <form className="sheet auto" onSubmit={e => { e.preventDefault(); const t = typing; setTyping(null); sendTyped(t) }}>
            <div style={{ fontSize: 17, fontWeight: 600, marginBottom: 10 }}>Type your question</div>
            <div className="field"><input autoFocus value={typing} placeholder="Ask anything" aria-label="Your question" onChange={e => setTyping(e.target.value)} /></div>
            <div className="row" style={{ gap: 8, marginTop: 12 }}>
              <button type="button" className="btn plain press grow" onClick={() => setTyping(null)}>Cancel</button>
              <button type="submit" className="btn main press grow">Send</button>
            </div>
          </form>
        </div>
      )}
    </div>
  )
}

/** The slow field of dots, brighter near the eyes; on wide screens it fades out at the sides. */
function DotField({ mood }: { mood: Mood }) {
  const ref = useRef<HTMLCanvasElement>(null)
  const moodRef = useRef(mood)
  moodRef.current = mood
  useEffect(() => {
    // How much the dots show each mood, eased so changes flow.
    const e = { listen: 0, think: 0, speak: 0, last: 0 }
    const c = ref.current!
    const g = c.getContext('2d')!
    let frame = 0
    const start = performance.now()
    let drawn = 0
    const draw = (t0: number) => {
      frame = requestAnimationFrame(draw)
      // The field drifts slowly: 30 drawings a second are plenty.
      if (t0 - drawn < 30) return
      drawn = t0
      const w = c.clientWidth, h = c.clientHeight, dpr = Math.min(devicePixelRatio || 1, 2)
      if (c.width !== Math.round(w * dpr)) { c.width = Math.round(w * dpr); c.height = Math.round(h * dpr) }
      g.setTransform(dpr, 0, 0, dpr, 0, 0)
      g.clearRect(0, 0, w, h)
      const t = (t0 - start) / 1000
      const signal = getComputedStyle(c).getPropertyValue('--signal').trim() || '#ff6a1a'
      g.fillStyle = signal
      const dt = Math.min(0.1, Math.max(0, t - e.last)); e.last = t
      const ease = Math.min(1, dt * 3), m = moodRef.current
      e.listen += ((m === 'listening' ? 1 : 0) - e.listen) * ease
      e.think += ((m === 'thinking' ? 1 : 0) - e.think) * ease
      e.speak += ((m === 'speaking' ? 1 : 0) - e.speak) * ease
      const step = 15, ex = w / 2, ey = h * 0.3
      for (let y = step / 2; y < h; y += step) for (let x = step / 2; x < w; x += step) {
        const nx = x * 0.0085, ny = y * 0.0085
        let v = 0.5 + 0.28 * Math.sin(nx * 1.3 + t * 0.08 + Math.sin(ny * 1.7 - t * 0.21) * 1.6) + 0.22 * Math.sin(ny * 1.1 - t * 0.07 + Math.cos(nx * 0.9 + t * 0.17) * 2.1)
        const dx = x - ex, dy = (y - ey) * 1.1
        const d = Math.hypot(dx, dy) / w
        v = v * 0.55 + Math.max(0, 1 - d * 1.8) * 0.22
        // Calm when idle. Listening: rings move in. Thinking: a sweep turns. Speaking: rings pulse out.
        v *= 0.9 + 0.1 * Math.max(e.listen, e.think, e.speak)
        if (e.listen > 0.01) v += e.listen * Math.max(0, Math.sin(d * 15 + t * 2.4)) ** 6 * 0.32 * Math.max(0, 1 - d * 0.9)
        if (e.speak > 0.01) v += e.speak * Math.max(0, Math.sin(d * 12 - t * 2.2)) ** 4 * 0.42 * Math.max(0, 1 - d * 0.8)
        if (e.think > 0.01) v += e.think * Math.max(0, Math.cos(Math.atan2(dy, dx) - t * 1.3)) ** 10 * 0.38 * Math.max(0, 1 - d * 1.1)
        v = Math.min(1, Math.max(0, v))
        const edge = w > 500 ? Math.min(1, Math.min(x, w - x) / (w * 0.12)) : 1
        g.globalAlpha = (0.12 + 0.48 * v) * edge
        g.beginPath(); g.arc(x, y, 0.4 + 4.2 * v ** 1.6, 0, Math.PI * 2); g.fill()
      }
    }
    frame = requestAnimationFrame(draw)
    return () => cancelAnimationFrame(frame)
  }, [])
  return <canvas ref={ref} className="askdots" aria-hidden="true" />
}

function Eyes({ happy, mood }: { happy: boolean; mood: Mood }) {
  const ref = useRef<HTMLCanvasElement>(null)
  const happyRef = useRef(happy)
  happyRef.current = happy
  const moodRef = useRef(mood)
  moodRef.current = mood
  useEffect(() => {
    const c = ref.current!
    const g = c.getContext('2d')!
    const m = { lookX: 0, lookY: 0, wantX: 0, wantY: 0, happy: 0, blinkStart: -1, nextBlink: 1.5, nextGlance: 2, last: 0, speak: 0, listen: 0 }
    let frame = 0
    const start = performance.now()
    const draw = (t0: number) => {
      const W = 240, H = 200, dpr = Math.min(devicePixelRatio || 1, 2)
      if (c.width !== W * dpr) { c.width = W * dpr; c.height = H * dpr }
      g.setTransform(dpr, 0, 0, dpr, 0, 0)
      g.clearRect(0, 0, W, H)
      const now = (t0 - start) / 1000, dt = Math.min(0.05, Math.max(0, now - m.last)); m.last = now
      let blink = 1
      if (now > m.nextBlink && m.blinkStart < 0) m.blinkStart = now
      if (m.blinkStart >= 0) { const p = (now - m.blinkStart) / 0.22; if (p < 1) blink = 1 - 0.9 * Math.sin(p * Math.PI); else {
        m.blinkStart = -1
        m.nextBlink = now + 3.5 + Math.random() * 3
      } }
      const mood = moodRef.current
      if (now > m.nextGlance) {
        // Listening: looks at you. Thinking: looks up and to the side.
        if (mood === 'listening') { m.wantX = Math.random() * 6 - 3; m.wantY = 0 }
        else if (mood === 'thinking') { m.wantX = (7 + Math.random() * 5) * (Math.random() < 0.5 ? 1 : -1); m.wantY = -7 }
        // Speaking: stays with you, with small slow looks. Idle: looks around a little.
        else if (mood === 'speaking') { m.wantX = Math.random() * 6 - 3; m.wantY = Math.random() * 2 - 1 }
        else { m.wantX = Math.random() * 16 - 8; m.wantY = Math.random() * 6 - 3 }
        m.nextGlance = now + 3 + Math.random() * 3
      }
      const isHappy = happyRef.current
      m.lookX += ((isHappy ? 0 : m.wantX) - m.lookX) * Math.min(1, dt * 3)
      m.lookY += ((isHappy ? 0 : m.wantY) - m.lookY) * Math.min(1, dt * 3)
      m.happy += ((isHappy ? 1 : 0) - m.happy) * Math.min(1, dt * 10)
      // Speaking: a slow, gentle breath. Listening: a little taller, paying attention.
      m.speak += ((mood === 'speaking' ? 1 : 0) - m.speak) * Math.min(1, dt * 3)
      m.listen += ((mood === 'listening' ? 1 : 0) - m.listen) * Math.min(1, dt * 3)
      const bounce = 1 + 0.03 * m.speak * Math.sin(now * 2.2) + 0.06 * m.listen
      const cx = W / 2 + m.lookX, cy = H / 2 + m.lookY, w = 22, h = Math.max(5, 59 * blink * bounce), gap = 48
      // The eyes take the theme's strongest text colour, so they still show on Light.
      const hex = /^#([0-9a-f]{6})$/i.exec(getComputedStyle(c).getPropertyValue('--hi').trim())?.[1] ?? 'f4f4f6'
      const rgb = [0, 2, 4].map(i => parseInt(hex.slice(i, i + 2), 16)).join(','), eye = `rgb(${rgb})`
      for (const s of [-1, 1]) {
        const x = cx + s * gap / 2
        const glow = g.createRadialGradient(x, cy, 0, x, cy, 34)
        glow.addColorStop(0, `rgba(${rgb},.22)`); glow.addColorStop(1, `rgba(${rgb},0)`)
        g.fillStyle = glow; g.beginPath(); g.arc(x, cy, 34, 0, Math.PI * 2); g.fill()
        g.fillStyle = g.strokeStyle = eye
        if (m.happy > 0.5) { g.lineWidth = 8; g.lineCap = 'round'; g.beginPath(); g.arc(x, cy + 11, 17, Math.PI * 1.11, Math.PI * 1.89); g.stroke() }
        else { g.beginPath(); g.roundRect(x - w / 2, cy - h / 2, w, h, w / 2); g.fill() }
      }
      // Thinking: three small dots under the eyes, lighting up in turn.
      if (mood === 'thinking') for (let i = 0; i < 3; i++) {
        g.globalAlpha = 0.25 + 0.75 * Math.max(0, Math.sin(now * 5 - i * 0.9)) ** 2
        g.fillStyle = '#f4f4f6'; g.beginPath(); g.arc(W / 2 + (i - 1) * 16, H / 2 + 56, 4, 0, Math.PI * 2); g.fill()
      }
      g.globalAlpha = 1
      frame = requestAnimationFrame(draw)
    }
    frame = requestAnimationFrame(draw)
    return () => cancelAnimationFrame(frame)
  }, [])
  return <canvas ref={ref} aria-hidden="true" style={{ width: 240, height: 200, margin: '14px auto 0', display: 'block' }} />
}
