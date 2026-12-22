// Share as video: a short portrait video of a clip, the cassette turning with the clip's sound, who
// it's from, and a "Get MiniPod" card at the end. Shared as a file, it plays inside any chat app
// (WhatsApp included) and in stories, where a link only shows a picture. Made in the browser: the
// clip's sound and the frames never go to a MiniPod server. Mirrors iOS ClipVideoMaker.swift.
//
// A browser can only record a canvas as it plays, so making the video takes as long as the clip.
import { create } from 'zustand'
import { publicHttps } from '../core/nostr'
import { titleOf, type Clip } from '../core/posts'
import { toast } from '../state/app'
import { nameOf } from '../state/people'
import { clipLink } from './share'
import { drawCassette, reelRadii } from './cassette'
import { seedOf } from './kit'

const W = 720, H = 1280, FPS = 24
/** Seconds of "Get MiniPod" after the clip. */
const END_SECONDS = 2.5
const MAX_SECONDS = 15 * 60
const SIGNAL = '#ff6a1a'
/** The card is laid out at phone size and scaled up into the video, as on iPhone. */
const CARD_W = 360, SCALE = 1.8, CARD_X = (W - CARD_W * SCALE) / 2, CARD_Y = 270
const HEADER_H = 100, DECK_W = CARD_W - 2 * 9 - 2 * 6, DECK_H = 116

interface VideoState { progress: number | null; ready: File | null; text: string }
export const useClipVideo = create<VideoState>(() => ({ progress: null, ready: null, text: '' }))
let stopper: AbortController | null = null

/** The best format this browser can record: MP4 where it can (Safari, recent Chrome), else WebM. */
function recordType(): string | null {
  if (typeof MediaRecorder === 'undefined') return null
  return ['video/mp4;codecs=avc1.42E01E,mp4a.40.2', 'video/mp4', 'video/webm;codecs=vp9,opus', 'video/webm;codecs=vp8,opus', 'video/webm']
    .find(t => MediaRecorder.isTypeSupported(t)) ?? null
}
export const canMakeVideo = () => typeof document !== 'undefined' && !!recordType() && 'captureStream' in HTMLCanvasElement.prototype

/** Makes the video, then offers it with "Share" (sharing needs a fresh tap after the wait). */
export async function shareClipVideo(clip: Clip) {
  if (useClipVideo.getState().progress !== null) return
  if (!canMakeVideo()) return toast("This browser can't make videos. Try Share instead", 'error')
  stopper = new AbortController()
  useClipVideo.setState({ progress: 0, ready: null })
  try {
    const file = await makeVideo(clip, stopper.signal, p => useClipVideo.setState({ progress: p }))
    useClipVideo.setState({ progress: null, ready: file, text: `Listen on MiniPod: ${await clipLink(clip)}` })
  } catch (e) {
    useClipVideo.setState({ progress: null })
    if ((e as Error).name !== 'AbortError') toast("Couldn't make the video", 'error')
  } finally { stopper = null }
}

export function cancelClipVideo() {
  stopper?.abort()
  useClipVideo.setState({ progress: null, ready: null })
}

/** Opens the share sheet with the finished video, or saves it where the browser can't share files. */
export async function sendClipVideo() {
  const { ready: file, text } = useClipVideo.getState()
  if (!file) return
  try {
    if (navigator.canShare?.({ files: [file] })) { await navigator.share({ files: [file], text }); useClipVideo.setState({ ready: null }); return }
  } catch (e) { if ((e as Error).name === 'AbortError') return }
  const a = document.createElement('a')
  a.href = URL.createObjectURL(file)
  a.download = file.name
  a.click()
  setTimeout(() => URL.revokeObjectURL(a.href), 30_000)
  useClipVideo.setState({ ready: null })
  toast('Video saved', 'success')
}

// MARK: Making it

const fileName = (clip: Clip, ext: string) => {
  const cleaned = titleOf(clip).replace(/[^\p{L}\p{N} ]/gu, '').trim().slice(0, 40)
  return `${cleaned || 'MiniPod clip'}.${ext}`
}

async function loadAvatar(url?: string): Promise<ImageBitmap | null> {
  const safe = url ? publicHttps(url) : null
  if (!safe) return null
  try {
    const res = await fetch(safe, { signal: AbortSignal.timeout(8000) })
    return res.ok ? await createImageBitmap(await res.blob()) : null
  } catch { return null }
}

async function makeVideo(clip: Clip, stop: AbortSignal, onProgress: (p: number) => void): Promise<File> {
  const type = recordType()!
  const url = publicHttps(clip.audioUrl)
  if (!url) throw new Error('No audio')
  const res = await fetch(url, { signal: stop })
  if (!res.ok) throw new Error('No audio')
  const audio = new AudioContext()
  try {
    const buffer = await audio.decodeAudioData(await res.arrayBuffer())
    const duration = Math.min(buffer.duration, MAX_SECONDS)
    if (!(duration > 0.5)) throw new Error('No audio')
    const avatar = await loadAvatar(clip.avatar)
    if (stop.aborted) throw new DOMException('Cancelled', 'AbortError')

    const canvas = document.createElement('canvas')
    canvas.width = W; canvas.height = H
    const g = canvas.getContext('2d')!
    const still = document.createElement('canvas')
    still.width = W; still.height = H
    drawCard(still.getContext('2d')!, clip, avatar)
    const end = document.createElement('canvas')
    end.width = W; end.height = H
    drawEnd(end.getContext('2d')!)

    // The clip's sound goes into the recording only, not to the speakers.
    const out = audio.createMediaStreamDestination()
    const source = audio.createBufferSource()
    source.buffer = buffer
    source.connect(out)
    const stream = canvas.captureStream(FPS)
    for (const track of out.stream.getAudioTracks()) stream.addTrack(track)
    const recorder = new MediaRecorder(stream, { mimeType: type, videoBitsPerSecond: 700_000, audioBitsPerSecond: 96_000 })
    const chunks: Blob[] = []
    recorder.ondataavailable = e => { if (e.data.size) chunks.push(e.data) }
    const done = new Promise<void>(resolve => { recorder.onstop = () => resolve() })

    const seed = seedOf(clip.id), length = Math.round(duration)
    let angleL = 0, angleR = 40, last = 0
    const frame = (t: number) => {
      if (t < duration) {
        const progress = t / duration
        const [rL, rR] = reelRadii(progress)
        const dt = Math.max(0, t - last)
        angleL += 60 / rL * dt * 57.3; angleR += 60 / rR * dt * 57.3
        last = t
        g.drawImage(still, 0, 0)
        g.save()
        g.translate(CARD_X + (9 + 6) * SCALE, CARD_Y + (9 + HEADER_H + 6 + 6) * SCALE)
        g.scale(SCALE, SCALE)
        g.beginPath(); g.roundRect(0, 0, DECK_W, DECK_H, 15); g.clip()
        drawCassette(g, DECK_W, DECK_H, [angleL, angleR], progress, seed, SIGNAL)
        drawStatus(g, DECK_W, DECK_H, Math.floor(t), length)
        g.restore()
      } else g.drawImage(end, 0, 0)
    }

    frame(0)
    recorder.start(1000)
    const start = audio.currentTime + 0.1
    source.start(start, 0, duration)
    await new Promise<void>((resolve, reject) => {
      const timer = setInterval(() => {
        if (stop.aborted) { clearInterval(timer); reject(new DOMException('Cancelled', 'AbortError')); return }
        const t = Math.max(0, audio.currentTime - start)
        frame(t)
        onProgress(Math.min(1, t / (duration + END_SECONDS)))
        if (t >= duration + END_SECONDS) { clearInterval(timer); resolve() }
      }, 1000 / FPS)
    }).finally(() => { try { source.stop() } catch { /* already stopped */ } })
    recorder.stop()
    await done
    const mime = type.split(';')[0]
    return new File(chunks, fileName(clip, mime === 'video/mp4' ? 'mp4' : 'webm'), { type: mime })
  } finally { void audio.close() }
}

// MARK: The video's pictures

/** The app's line icons (Lucide, ISC licence), drawn on the canvas. */
const ICON_PATHS: Record<string, string[]> = {
  heart: ['M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z'],
  comment: ['M7.9 20A9 9 0 1 0 4 16.1L2 22Z'],
  repost: ['m2 9 3-3 3 3', 'M13 18H7a2 2 0 0 1-2-2V6', 'm22 15-3 3-3-3', 'M11 6h6a2 2 0 0 1 2 2v10'],
  zap: ['M4 14a1 1 0 0 1-.78-1.63l9.9-10.2a.5.5 0 0 1 .86.46l-1.92 6.02A1 1 0 0 0 13 10h7a1 1 0 0 1 .78 1.63l-9.9 10.2a.5.5 0 0 1-.86-.46l1.92-6.02A1 1 0 0 0 11 14z'],
  bookmark: ['m19 21-7-4-7 4V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v16z'],
  share: ['M4 12v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8', 'M16 6l-4-4-4 4', 'M12 2v13'],
  mic: ['M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3Z', 'M19 10v2a7 7 0 0 1-14 0v-2', 'M12 19v3'],
  globe: ['M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20Z', 'M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20', 'M2 12h20'],
}
function icon(g: CanvasRenderingContext2D, name: string, cx: number, cy: number, size: number, color: string) {
  g.save()
  g.translate(cx - size / 2, cy - size / 2)
  g.scale(size / 24, size / 24)
  g.strokeStyle = color; g.lineWidth = 2; g.lineCap = 'round'; g.lineJoin = 'round'
  for (const d of ICON_PATHS[name]) g.stroke(new Path2D(d))
  g.restore()
}

const clock = (s: number) => `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`
const FONT = '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif'

function background(g: CanvasRenderingContext2D) {
  const bg = g.createLinearGradient(0, 0, 0, H)
  bg.addColorStop(0, '#1C130C'); bg.addColorStop(0.5, '#050505'); bg.addColorStop(1, '#000')
  g.fillStyle = bg; g.fillRect(0, 0, W, H)
}

/** The MiniPod "M" mark, as at the top of the app. */
function mark(g: CanvasRenderingContext2D, x: number, y: number, size: number) {
  g.fillStyle = SIGNAL
  g.beginPath(); g.roundRect(x, y, size, size, size * 0.3); g.fill()
  g.fillStyle = '#fff'; g.font = `800 ${size * 0.56}px ${FONT}`; g.textAlign = 'center'; g.textBaseline = 'middle'
  g.fillText('M', x + size / 2, y + size / 2 + size * 0.03)
}

function rounded(g: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number, fill: string | CanvasGradient, stroke = 'rgba(255,255,255,.1)') {
  g.beginPath(); g.roundRect(x, y, w, h, r); g.fillStyle = fill; g.fill()
  g.strokeStyle = stroke; g.lineWidth = 1; g.stroke()
}

function fitText(g: CanvasRenderingContext2D, text: string, max: number) {
  if (g.measureText(text).width <= max) return text
  let t = text
  while (t.length > 1 && g.measureText(t + '…').width > max) t = t.slice(0, -1)
  return t + '…'
}

/** Everything that stays still while the clip plays: the same cassette card as in the app. */
function drawCard(g: CanvasRenderingContext2D, clip: Clip, avatar: ImageBitmap | null) {
  background(g)
  const glow = g.createRadialGradient(360, 640, 0, 360, 640, 450)
  glow.addColorStop(0, 'rgba(255,106,26,.12)'); glow.addColorStop(1, 'transparent')
  g.fillStyle = glow; g.fillRect(0, 0, W, H)

  // MiniPod, at the top.
  g.font = `700 40px ${FONT}`
  const wordW = g.measureText('MiniPod').width
  const left = (W - (60 + 16 + wordW)) / 2
  mark(g, left, 120, 60)
  g.fillStyle = '#fff'; g.textAlign = 'left'; g.textBaseline = 'middle'; g.font = `700 40px ${FONT}`
  g.fillText('MiniPod', left + 76, 152)

  // The card, laid out at phone size.
  g.save()
  g.translate(CARD_X, CARD_Y)
  g.scale(SCALE, SCALE)
  const cardH = 9 + HEADER_H + 6 + (DECK_H + 12) + 6 + 96 + 9
  const frame = g.createLinearGradient(0, 0, 0, cardH)
  frame.addColorStop(0, '#2a2a2e'); frame.addColorStop(1, '#141416')
  rounded(g, 0, 0, CARD_W, cardH, 26, frame, 'rgba(255,255,255,.14)')

  // Header: who, Public, the title.
  rounded(g, 9, 9, CARD_W - 18, HEADER_H, 18, 'rgba(0,0,0,.45)')
  const name = nameOf(clip.pubkey, clip.name) || 'On MiniPod'
  g.save(); g.beginPath(); g.arc(19 + 13, 17 + 13, 13, 0, Math.PI * 2); g.clip()
  if (avatar) g.drawImage(avatar, 19, 17, 26, 26)
  else { g.fillStyle = '#3A3A3E'; g.fillRect(19, 17, 26, 26); g.fillStyle = '#fff'; g.font = `700 13px ${FONT}`; g.textAlign = 'center'; g.textBaseline = 'middle'; g.fillText(name.slice(0, 1).toUpperCase(), 32, 30.5) }
  g.restore()
  g.textAlign = 'left'; g.textBaseline = 'middle'
  g.fillStyle = '#eeeef1'; g.font = `600 14px ${FONT}`
  g.fillText(fitText(g, name, 200), 52, 30)
  g.strokeStyle = 'rgba(255,255,255,.18)'; g.lineWidth = 1
  g.beginPath(); g.roundRect(CARD_W - 19 - 70, 19, 70, 22, 11); g.stroke()
  icon(g, 'globe', CARD_W - 19 - 53, 30, 11, '#eeeef1')
  g.font = `500 12px ${FONT}`; g.textAlign = 'left'; g.fillText('Public', CARD_W - 19 - 44, 30.5)
  g.textAlign = 'left'; g.fillStyle = '#fff'; g.font = `700 18.5px ${FONT}`
  const title = titleOf(clip)
  const words = title.split(/\s+/)
  let line = '', lines: string[] = []
  for (const w of words) {
    const next = line ? line + ' ' + w : w
    if (g.measureText(next).width > CARD_W - 40 && line) { lines.push(line); line = w } else line = next
  }
  lines.push(line)
  if (lines.length > 2) lines = [lines[0], fitText(g, lines.slice(1).join(' '), CARD_W - 40)]
  lines.forEach((l, i) => g.fillText(l, 19, 62 + i * 23))

  // The cassette shell (the tape itself is drawn each frame).
  const shell = g.createLinearGradient(0, 9 + HEADER_H + 6, 0, 9 + HEADER_H + 6 + DECK_H + 12)
  shell.addColorStop(0, '#0c0c0e'); shell.addColorStop(1, '#1d1d21')
  rounded(g, 9, 9 + HEADER_H + 6, CARD_W - 18, DECK_H + 12, 20, shell)

  // Keys: speed, pause (lit), Reply. Then the actions row.
  const keysY = 9 + HEADER_H + 6 + DECK_H + 12 + 6
  rounded(g, 9, keysY, CARD_W - 18, 96, 16, 'rgba(0,0,0,.35)')
  const key = (x: number, w: number, glow: boolean) => {
    const k = g.createLinearGradient(0, keysY + 8, 0, keysY + 46)
    k.addColorStop(0, '#2c2c30'); k.addColorStop(1, '#18181b')
    if (glow) { g.save(); g.shadowColor = 'rgba(255,106,26,.45)'; g.shadowBlur = 9 }
    rounded(g, x, keysY + 8, w, 38, 12, k, glow ? SIGNAL : 'rgba(255,255,255,.12)')
    if (glow) g.restore()
  }
  const inner = CARD_W - 18 - 20, kx = 19
  key(kx, 84, false); key(kx + 94, inner - 84 - 108 - 20, true); key(kx + inner - 108, 108, false)
  g.textAlign = 'center'; g.textBaseline = 'middle'; g.fillStyle = '#eeeef1'; g.font = `600 15.5px ${FONT}`
  g.fillText('1.0×', kx + 42, keysY + 27)
  icon(g, 'mic', kx + inner - 80, keysY + 27, 16, '#eeeef1')
  g.textAlign = 'left'; g.font = `600 16px ${FONT}`; g.fillText('Reply', kx + inner - 68, keysY + 27.5)
  g.fillStyle = SIGNAL
  const px = kx + 94 + (inner - 84 - 108 - 20) / 2
  g.fillRect(px - 7, keysY + 18, 5, 18); g.fillRect(px + 2, keysY + 18, 5, 18)
  g.fillStyle = 'rgba(255,255,255,.12)'; g.fillRect(19, keysY + 55, inner, 1)
  ;['heart', 'comment', 'repost', 'zap', 'bookmark', 'share'].forEach((name, i) => icon(g, name, 19 + inner * (i + 0.5) / 6, keysY + 76, 17, '#eeeef1'))
  g.restore()

  // Where to listen.
  g.textAlign = 'center'; g.textBaseline = 'middle'
  g.fillStyle = SIGNAL; g.font = `700 36px ${FONT}`; g.fillText('Listen on MiniPod', W / 2, 1110)
  g.fillStyle = '#9A9A95'; g.font = `500 30px ${FONT}`; g.fillText('minipod.net', W / 2, 1160)
}

/** "● PLAYING • 00:12 / 01:05" on the tape, as in the app. */
function drawStatus(g: CanvasRenderingContext2D, w: number, h: number, elapsed: number, length: number) {
  const text = `PLAYING • ${clock(elapsed)} / ${clock(length)}`
  g.font = `500 11.5px ${FONT}`; g.textAlign = 'left'; g.textBaseline = 'middle'
  const tw = g.measureText(text).width + 14
  const x = (w - tw) / 2, y = h - 26 - 6
  g.fillStyle = SIGNAL; g.beginPath(); g.arc(x + 3.5, y, 3.5, 0, Math.PI * 2); g.fill()
  g.fillStyle = '#bdbdb8'; g.fillText(text, x + 14, y + 0.5)
}

/** The last seconds: how to get MiniPod. */
function drawEnd(g: CanvasRenderingContext2D) {
  const bg = g.createLinearGradient(0, 0, 0, H)
  bg.addColorStop(0, '#1C130C'); bg.addColorStop(1, '#000')
  g.fillStyle = bg; g.fillRect(0, 0, W, H)
  mark(g, (W - 170) / 2, 300, 170)
  g.textAlign = 'center'; g.textBaseline = 'middle'
  g.fillStyle = '#fff'; g.font = `700 72px ${FONT}`; g.fillText('Get MiniPod', W / 2, 580)
  g.fillStyle = '#C9C9C4'; g.font = `34px ${FONT}`; g.fillText('Voice clips and private voice chats', W / 2, 660)
  g.fillStyle = '#9A9A95'; g.font = `30px ${FONT}`; g.fillText('Free on iPhone and Android', W / 2, 715)
  g.fillStyle = '#FF6B1A'; g.font = `700 44px ${FONT}`; g.fillText('minipod.net', W / 2, 820)
}
