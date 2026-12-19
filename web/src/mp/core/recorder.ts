// Recording from the microphone. Clips are made in formats every MiniPod app can play: AAC in MP4
// where the browser can record it, otherwise WAV (iPhones can't play the WebM most browsers record).
import { stripAudioTags } from './audioTags'

export interface Recording { blob: Blob; duration: number; url: string; name?: string }

const AAC = ['audio/mp4;codecs=mp4a.40.2', 'audio/mp4']
const isSafari = () => /^((?!chrome|android|crios|fxios).)*safari/i.test(navigator.userAgent)
/** Chrome's plain audio/mp4 may hold Opus, which iPhones can't play, so there it must say AAC. */
const mp4Type = () => typeof MediaRecorder === 'undefined' ? undefined
  : AAC.find((t, i) => MediaRecorder.isTypeSupported(t) && (i === 0 || isSafari()))

export class MicError extends Error {}

export class Recorder {
  private stream: MediaStream | null = null
  private recorder: MediaRecorder | null = null
  private chunks: Blob[] = []
  private context: AudioContext | null = null
  private analyser: AnalyserNode | null = null
  private started = 0

  async start(): Promise<void> {
    if (!navigator.mediaDevices?.getUserMedia || typeof MediaRecorder === 'undefined') {
      throw new MicError("This browser can't record. Try Chrome, Safari or the MiniPod app, or upload a file.")
    }
    try {
      this.stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, channelCount: 1 } })
    } catch (e) {
      const name = (e as DOMException).name
      throw new MicError(name === 'NotAllowedError' ? 'MiniPod needs the microphone. Allow it in your browser, then try again.'
        : name === 'NotFoundError' ? 'No microphone found.' : "Couldn't start the microphone. Try again.")
    }
    // From here the microphone is on: if anything fails, it's turned off again before the error goes up.
    try {
      const type = mp4Type()
      this.chunks = []
      this.recorder = new MediaRecorder(this.stream, { ...(type ? { mimeType: type } : {}), audioBitsPerSecond: 96_000 })
      this.recorder.ondataavailable = e => { if (e.data.size) this.chunks.push(e.data) }
      // A recorder that fails later (the mic unplugged, another app took it) lets the mic go too.
      this.recorder.onerror = () => this.cancel()
      this.recorder.start(1000)
      this.started = performance.now()
    } catch {
      this.release()
      throw new MicError("Couldn't start recording. Try again.")
    }
    try {
      this.context = new AudioContext()
      this.analyser = this.context.createAnalyser()
      this.analyser.fftSize = 512
      this.context.createMediaStreamSource(this.stream).connect(this.analyser)
    } catch { /* only the moving bars need it */ }
  }

  get elapsed() { return this.recorder ? (performance.now() - this.started) / 1000 : 0 }

  /** 0 to 1. */
  level(): number {
    if (!this.analyser) return 0
    const data = new Uint8Array(this.analyser.fftSize)
    this.analyser.getByteTimeDomainData(data)
    let sum = 0
    for (const v of data) sum += ((v - 128) / 128) ** 2
    return Math.min(1, Math.sqrt(sum / data.length) * 4.5)
  }

  async stop(): Promise<Recording> {
    const recorder = this.recorder
    const duration = this.elapsed
    if (!recorder) throw new MicError('Nothing was recorded.')
    try {
      await new Promise<void>((done, fail) => { recorder.onstop = () => done(); try { recorder.stop() } catch (e) { fail(e) } })
    } catch {
      this.release()
      throw new MicError("Couldn't finish the recording. Try again.")
    }
    const type = (recorder.mimeType || 'audio/webm').split(';')[0]
    let blob = new Blob(this.chunks, { type })
    this.release()
    if (duration < 0.7 || !blob.size) throw new MicError('That was too short. Hold the button while you talk.')
    if (!type.includes('mp4')) blob = await toWav(blob)
    return { blob, duration, url: URL.createObjectURL(blob) }
  }

  cancel() { try { this.recorder?.stop() } catch { /* not recording */ } this.release() }

  private release() {
    this.stream?.getTracks().forEach(t => t.stop())
    void this.context?.close().catch(() => undefined)
    this.stream = this.recorder = this.context = this.analyser = null
  }
}

/** Mono 24 kHz WAV: plays everywhere, about 5.8 MB for two minutes. */
async function toWav(input: Blob): Promise<Blob> {
  const rate = 24_000
  const context = new AudioContext()
  const decoded = await context.decodeAudioData(await input.arrayBuffer())
  void context.close()
  const offline = new OfflineAudioContext(1, Math.ceil(decoded.duration * rate), rate)
  const source = offline.createBufferSource()
  source.buffer = decoded
  source.connect(offline.destination)
  source.start()
  const samples = (await offline.startRendering()).getChannelData(0)
  const view = new DataView(new ArrayBuffer(44 + samples.length * 2))
  const text = (at: number, s: string) => { for (let i = 0; i < s.length; i++) view.setUint8(at + i, s.charCodeAt(i)) }
  text(0, 'RIFF'); view.setUint32(4, 36 + samples.length * 2, true); text(8, 'WAVEfmt ')
  view.setUint32(16, 16, true); view.setUint16(20, 1, true); view.setUint16(22, 1, true)
  view.setUint32(24, rate, true); view.setUint32(28, rate * 2, true); view.setUint16(32, 2, true); view.setUint16(34, 16, true)
  text(36, 'data'); view.setUint32(40, samples.length * 2, true)
  for (let i = 0; i < samples.length; i++) {
    const s = Math.max(-1, Math.min(1, samples[i]))
    view.setInt16(44 + i * 2, s < 0 ? s * 0x8000 : s * 0x7fff, true)
  }
  return new Blob([view.buffer], { type: 'audio/wav' })
}

export async function fromFile(file: File): Promise<Recording> {
  if (file.size > 100 * 1024 * 1024) throw new MicError('That file is too big. The limit is 100 MB.')
  if (file.type && !file.type.startsWith('audio/') && file.type !== 'video/mp4') throw new MicError("That isn't an audio file.")
  const types: Record<string, string> = { mp3: 'audio/mpeg', m4a: 'audio/mp4', wav: 'audio/wav', aac: 'audio/aac', flac: 'audio/flac', ogg: 'audio/ogg', opus: 'audio/ogg', aif: 'audio/aiff', aiff: 'audio/aiff', caf: 'audio/x-caf', amr: 'audio/amr' }
  const type = file.type || types[file.name.split('.').pop()?.toLowerCase() ?? ''] || 'audio/mpeg'
  // Its hidden details (names, artwork, where and when it was made) are removed: they'd be published
  // with it. A kind of file that can't be cleaned is refused with a message saying so.
  const blob = new Blob([stripAudioTags(new Uint8Array(await file.arrayBuffer())) as Uint8Array<ArrayBuffer>], { type })
  const url = URL.createObjectURL(blob)
  const duration = await new Promise<number>((resolve, reject) => {
    const a = new Audio()
    const timer = setTimeout(() => reject(new MicError("That file can't be played.")), 15_000)
    a.preload = 'metadata'
    a.onloadedmetadata = () => {
      clearTimeout(timer)
      if (Number.isFinite(a.duration)) return resolve(a.duration)
      a.onseeked = () => resolve(Number.isFinite(a.duration) ? a.duration : 0)
      a.currentTime = 1e6
    }
    a.onerror = () => { clearTimeout(timer); reject(new MicError("That file can't be played.")) }
    a.src = url
  }).catch(e => { URL.revokeObjectURL(url); throw e })
  return { blob, duration, url, name: file.name }
}
