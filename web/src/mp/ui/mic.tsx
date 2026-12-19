// The mic: hold to talk, or tap to start and tap again to stop. Up to 2 minutes.
import { useCallback, useEffect, useRef, useState } from 'react'
import { Mic, Pause, Play, Square } from 'lucide-react'
import { feedPlayer, sidePlayer, usePlaying } from '../core/player'
import { fromFile, Recorder, type Recording } from '../core/recorder'
import { haptic } from '../state/app'
import { cx } from './kit'

export const MAX_SECONDS = 120

export function useRecorder() {
  const recorder = useRef<Recorder | null>(null)
  const wanted = useRef(false)
  const [recording, setRecording] = useState(false)
  const [holding, setHolding] = useState(false)
  const [seconds, setSeconds] = useState(0)
  const [levels, setLevels] = useState<number[]>(() => Array(30).fill(0.12))
  const [clip, setClip] = useState<Recording | null>(null)
  const [error, setError] = useState('')
  const latest = useRef<Recording | null>(null)
  latest.current = clip

  const reset = useCallback(() => {
    wanted.current = false
    recorder.current?.cancel()
    recorder.current = null
    if (latest.current) { if (sidePlayer.current.key === latest.current.url) sidePlayer.stop(); URL.revokeObjectURL(latest.current.url) }
    setRecording(false); setClip(null); setSeconds(0); setError('')
  }, [])

  const start = useCallback(async () => {
    if (recorder.current) return
    feedPlayer.pause()
    sidePlayer.pause()
    reset()
    wanted.current = true
    const r = new Recorder()
    recorder.current = r
    try {
      await r.start()
      if (recorder.current !== r) return r.cancel()
      haptic(20)
      setRecording(true)
      // Let go before the microphone was ready (for example while allowing it).
      if (!wanted.current) void finish()
    } catch (e) { recorder.current = null; setHolding(false); setError((e as Error).message) }
  }, [reset])

  const finish = useCallback(async () => {
    const r = recorder.current
    if (!r) return
    recorder.current = null
    wanted.current = false
    haptic(20)
    setRecording(false)
    setHolding(false)
    try { setClip(await r.stop()) } catch (e) { setError((e as Error).message) }
  }, [])

  const pick = useCallback(async (file: File) => {
    reset()
    try { setClip(await fromFile(file)) } catch (e) { setError((e as Error).message) }
  }, [reset])

  useEffect(() => {
    if (!recording) return
    let frame = 0, last = 0
    const tick = (t: number) => {
      const r = recorder.current
      if (r && t - last > 70) {
        last = t
        setSeconds(r.elapsed)
        setLevels(l => [...l.slice(1), Math.max(0.1, r.level())])
        if (r.elapsed >= MAX_SECONDS) { void finish(); return }
      }
      frame = requestAnimationFrame(tick)
    }
    frame = requestAnimationFrame(tick)
    return () => cancelAnimationFrame(frame)
  }, [recording, finish])

  useEffect(() => () => { recorder.current?.cancel(); recorder.current = null }, [])

  return { recording, holding, setHolding, seconds, levels, clip, setClip, error, setError, start, finish, pick, reset, cancelWanted: () => { wanted.current = false } }
}
export type Rec = ReturnType<typeof useRecorder>

/** `bold`: the big orange button on Speak, the one thing to press there. */
export function MicButton({ rec, size, label, bold }: { rec: Rec; size: number; label: string; bold?: boolean }) {
  const pressed = useRef<{ at: number; started: boolean } | null>(null)
  const { recording } = rec
  return (
    <button
      type="button" className={cx('mic', bold && 'bold', recording && 'live', rec.holding && 'held')} style={{ width: size, height: size, margin: 10 }}
      aria-label={recording ? 'Stop recording' : label}
      onPointerDown={e => {
        if (e.button) return
        e.currentTarget.setPointerCapture(e.pointerId)
        pressed.current = { at: Date.now(), started: !recording }
        if (!recording) { rec.setHolding(true); void rec.start() }
      }}
      onPointerUp={() => {
        const p = pressed.current
        pressed.current = null
        if (!p) return
        const held = Date.now() - p.at
        rec.setHolding(false)
        // A short press is a tap: keep recording until the next tap.
        if (p.started) { if (held >= 500) { if (rec.recording) void rec.finish(); else rec.cancelWanted() } } else if (rec.recording) void rec.finish()
      }}
      // The browser took the press away (a call, a scroll, the screen locking): a recording this press
      // started is dropped and the mic let go. One already running from a tap carries on, as shown.
      onPointerCancel={() => { const p = pressed.current; pressed.current = null; rec.setHolding(false); if (p?.started) rec.reset() }}
      onContextMenu={e => e.preventDefault()}
      onClick={e => { if (e.detail === 0) { if (recording) void rec.finish(); else void rec.start() } }}
    >
      {recording ? <Square size={size * 0.28} fill="currentColor" strokeWidth={0} /> : <Mic size={size * 0.38} strokeWidth={1.7} />}
    </button>
  )
}

export function Bars({ rec }: { rec: Rec }) {
  const still = (i: number) => (rec.clip ? 0.18 + Math.abs(Math.sin((i + 2) * 1.7)) * 0.82 : 0.12)
  return (
    <div className={cx('bars', rec.recording && 'live')} aria-hidden="true">
      {rec.levels.map((l, i) => <i key={i} style={{ height: `${Math.round((rec.recording ? Math.max(l, 0.14 + 0.1 * (Math.sin(rec.seconds * 5 + i * 0.55) + 1)) : still(i)) * 100)}%` }} />)}
    </div>
  )
}

export function PreviewButton({ recording }: { recording: Recording }) {
  const { current, playing } = usePlaying(sidePlayer, recording.url)
  return (
    <button type="button" className="btn glass press" onClick={() => (current ? sidePlayer.toggle() : sidePlayer.load(recording.url, recording.url))}>
      {playing ? <><Pause size={17} fill="currentColor" strokeWidth={0} /> Pause</> : <><Play size={17} fill="currentColor" strokeWidth={0} /> Play preview</>}
    </button>
  )
}
