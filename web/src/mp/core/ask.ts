// Ask (Gemini Live through the MiniPod Talk bridge). The browser streams the microphone as 16 kHz
// 16-bit PCM; Gemini's spoken answer comes back as 24 kHz PCM, and both sides arrive as text too.
// The bridge holds the Gemini key; the person signs in with a NIP-98 proof. Mirrors iOS
// TalkSession.swift and Android TalkSession.kt.
import { create } from 'zustand'
import { load, save } from './storage'
import { now } from './nostr'
import { decrypt44, encrypt44, me, sign } from '../state/auth'
import { pool } from './relays'
import { GUIDE, runTool } from './askClips'

export type Phase = 'idle' | 'connecting' | 'listening' | 'speaking' | 'failed'

interface AskState {
  phase: Phase; heard: string; reply: string; error: string; muted: boolean
  /** Typing instead of talking: the microphone stays off. */
  typed: boolean
  /** Something was typed and the answer hasn't started yet. */
  thinking: boolean
}
export const useAsk = create<AskState>(() => ({ phase: 'idle', heard: '', reply: '', error: '', muted: false, typed: false, thinking: false }))

export const DEFAULT_BRIDGE = 'wss://minipod-talk-119382910365.us-central1.run.app'
const BRIDGE_KEY = 'mp2.askBridge'
export const bridgeUrl = () => load<string>(BRIDGE_KEY, '') || DEFAULT_BRIDGE

const originOf = (u: string) => { const x = new URL(u); return `${x.protocol}//${x.host}${x.pathname || '/'}` }
const memoryUrlOf = (u: string) => { const x = new URL(u); return `${x.protocol === 'ws:' ? 'http:' : 'https:'}//${x.host}/memory` }

const toHex = (b: ArrayBuffer) => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, '0')).join('')

/** NIP-98 sign-in proof: names the address, works once, for a minute. */
export async function proof(url: string, method: string, body?: Uint8Array, signWith: typeof sign = sign): Promise<string> {
  const tags = [['u', url], ['method', method]]
  if (body) tags.push(['payload', toHex(await crypto.subtle.digest('SHA-256', body as BufferSource))])
  const event = await signWith({ kind: 27235, tags, content: '' })
  return btoa(unescape(encodeURIComponent(JSON.stringify(event))))
}

// MARK: Memory (the person's instructions and a short memory, NIP-44 to themselves, NIP-78 app data)

export interface Memory { instructions: string; memory: string; remember: boolean; updated: number }
const D_TAG = 'minipod/talk'
const memKey = (pk: string) => `mp2.askMemory.${pk}`
export const loadMemory = (): Memory => ({ instructions: '', memory: '', remember: true, updated: 0, ...load<Partial<Memory>>(memKey(me()), {}) })

const pendingKey = (pk: string) => `mp2.askMemory.pending.${pk}`

/** Saves here at once; true when the relays took it too (other devices get it from there).
 *  If they didn't, it's sent again the next time Ask's memory is opened. */
export async function saveMemory(m: Memory): Promise<boolean> {
  const pk = me()
  const saved = { ...m, updated: Math.max(now(), loadMemory().updated + 1) }
  save(memKey(pk), saved)
  return sendMemory(pk, saved)
}

async function sendMemory(pk: string, saved: Memory): Promise<boolean> {
  save(pendingKey(pk), true)
  try {
    const content = await encrypt44(pk, JSON.stringify(saved))
    if (me() !== pk) return false // another account took over while waiting; it must not sign this
    const ok = !!(await pool.publish(await sign({ kind: 30078, created_at: saved.updated, tags: [['d', D_TAG]], content })))
    if (ok) try { localStorage.removeItem(pendingKey(pk)) } catch { /* private */ }
    return ok
  } catch { return false }
}

/** Picks up a newer copy saved on another device. */
export async function syncMemory() {
  const pk = me()
  if (!pk) return
  // A change that never reached the relays (a "Forget" offline, say) goes out first.
  if (load<boolean>(pendingKey(pk), false)) { await sendMemory(pk, loadMemory()); return }
  try {
    const events = await pool.query([{ authors: [pk], kinds: [30078], '#d': [D_TAG], limit: 1 }], { timeout: 5000 })
    const latest = events.filter(e => e.pubkey === pk).sort((a, b) => b.created_at - a.created_at)[0]
    if (me() !== pk) return
    if (!latest || latest.created_at <= loadMemory().updated) return
    const remote = JSON.parse(await decrypt44(pk, latest.content)) as Memory
    if (me() !== pk) return // another account took over while waiting
    if (remote.updated > loadMemory().updated) save(memKey(pk), remote)
  } catch { /* stays as it is */ }
}

async function learn(transcript: { role: string; text: string }[], pk: string) {
  if (!pk || me() !== pk) return // switched accounts since: never one account's words into another's memory
  const m = loadMemory()
  if (!m.remember || !transcript.length) return
  try {
    const url = memoryUrlOf(bridgeUrl())
    const body = new TextEncoder().encode(JSON.stringify({ memory: m.memory, transcript }))
    const r = await fetch(url, { method: 'POST', headers: { authorization: 'Nostr ' + await proof(url, 'POST', body), 'content-type': 'application/json' }, body })
    if (!r.ok) return
    const memory = (await r.json() as { memory?: string }).memory
    if (me() !== pk) return
    // Only onto the memory this was worked out from: if it was edited, forgotten or turned off
    // meanwhile, that wins and this answer is dropped.
    const now = loadMemory()
    if (now.updated !== m.updated || !now.remember) return
    if (typeof memory === 'string' && memory !== m.memory) await saveMemory({ ...now, memory })
  } catch { /* the memory stays as it was */ }
}

// MARK: The conversation

let socket: WebSocket | null = null
let mic: MediaStream | null = null
let inCtx: AudioContext | null = null
let outCtx: AudioContext | null = null
let node: ScriptProcessorNode | null = null
let playAt = 0
let playingUntil = 0
let turnDone = false
let delivered = 0
const transcript: { role: string; text: string }[] = []
/** Whose conversation this is. */
let talker = ''
let firstMessage: string | null = null
const tools = new Map<string, boolean>()
const set = (p: Partial<AskState>) => useAsk.setState(p)
export const isActive = () => !['idle', 'failed'].includes(useAsk.getState().phase)

function recordTurn() {
  const { heard, reply } = useAsk.getState()
  const h = heard.trim(), r = reply.trim()
  if (h && transcript[transcript.length - 1]?.text !== h) transcript.push({ role: 'user', text: h })
  if (r && transcript[transcript.length - 1]?.text !== r) transcript.push({ role: 'assistant', text: r })
}

function finish() {
  tools.clear()
  set({ thinking: false })
  recordTurn()
  const said = transcript.splice(0)
  if (said.length) void learn(said, talker)
}

function stopAudio() {
  node?.disconnect(); node = null
  mic?.getTracks().forEach(t => t.stop()); mic = null
  void inCtx?.close(); inCtx = null
  void outCtx?.close(); outCtx = null
  playAt = 0; playingUntil = 0
}

const send = (o: unknown) => { if (socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify(o)) }

/** typed: the first message when typing; the microphone isn't used then. */
/** Counts starts and stops, so a start that was left while it waited (for the microphone, say) goes no further. */
let attempt = 0

export async function startAsk(typed?: string) {
  if (isActive()) return
  const mine = ++attempt
  set({ heard: typed ?? '', reply: '', error: '', phase: 'connecting', typed: !!typed, thinking: !!typed })
  transcript.length = 0
  talker = me()
  turnDone = false
  firstMessage = typed ?? null
  if (!typed) try {
    const heard = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, channelCount: 1 } })
    // Ask was left while the browser asked for permission: the microphone goes off again.
    if (mine !== attempt) { heard.getTracks().forEach(t => t.stop()); return }
    mic = heard
  } catch {
    if (mine !== attempt) return
    return set({ phase: 'failed', error: 'Allow the microphone to talk.' })
  }
  // Anything that goes wrong from here on turns the microphone off again and says so.
  try {
    await syncMemory()
    if (mine !== attempt) return
    // The account changed while this was starting: nothing of the new one's goes to this conversation.
    if (me() !== talker) throw new Error('The account changed')
    const m = loadMemory()
    // The proof goes as a WebSocket protocol, not in the address, so it can't end up in a server log.
    let protocols: string[] = []
    try { protocols = ['nostr.' + (await proof(originOf(bridgeUrl()), 'GET')).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')] } catch { /* the bridge will say */ }
    if (mine !== attempt) return
    if (me() !== talker) throw new Error('The account changed')
    const ws = new WebSocket(bridgeUrl(), protocols)
    socket = ws
    ws.onopen = () => ws.send(JSON.stringify({ minipod: { instructions: m.instructions, memory: m.remember ? m.memory : '', guide: GUIDE, clips: true } }))
    ws.onmessage = e => { if (socket === ws) void handle(String(e.data)) }
    ws.onerror = () => {
      if (socket !== ws || !isActive()) return
      stopAudio(); socket = null
      set({ phase: 'failed', error: "Can't reach Ask right now. Check your connection and try again." })
      finish()
    }
    ws.onclose = () => { if (socket === ws && isActive()) { stopAudio(); socket = null; set({ phase: 'idle' }); finish() } }
  } catch {
    if (mine !== attempt) return
    stopAudio()
    try { socket?.close(1000) } catch { /* already closed */ }
    socket = null
    set({ phase: 'failed', error: "Ask couldn't start. Try again." })
  }
}

export function stopAsk() {
  attempt++
  if (node && !useAsk.getState().typed) send({ realtimeInput: { audioStreamEnd: true } })
  stopAudio()
  socket?.close(1000); socket = null
  set({ phase: 'idle' })
  finish()
}

export function sendText(text: string) {
  const t = text.trim()
  if (!t || !socket) return
  recordTurn()
  turnDone = false
  set({ heard: t, reply: '', thinking: true })
  send({ clientContent: { turns: [{ role: 'user', parts: [{ text: t }] }], turnComplete: true } })
}

async function handle(text: string) {
  let json: Record<string, any> // eslint-disable-line @typescript-eslint/no-explicit-any
  try { json = JSON.parse(text) } catch { return }
  if (json.error) {
    stopAudio(); socket?.close(1000); socket = null
    set({ phase: 'failed', error: json.error.message || 'Gemini stopped the conversation.' })
    return finish()
  }
  if (json.setupComplete) {
    if (useAsk.getState().typed) {
      set({ phase: 'listening' })
      const first = firstMessage
      firstMessage = null
      if (first) { set({ heard: '' }); sendText(first) }
      return
    }
    try { startMic(); set({ phase: 'listening' }); checkMic(1) } catch {
      stopAudio(); socket?.close(1000); socket = null
      set({ phase: 'failed', error: "The microphone couldn't start." })
      finish()
    }
    return
  }
  if (json.toolCall?.functionCalls) {
    for (const call of json.toolCall.functionCalls) void answerTool(call)
    return
  }
  if (json.toolCallCancellation?.ids) {
    for (const id of json.toolCallCancellation.ids) tools.delete(id)
    return
  }
  const c = json.serverContent
  if (!c) return
  if (turnDone && (c.inputTranscription || c.modelTurn)) { recordTurn(); turnDone = false; set({ heard: '', reply: '' }) }
  if (c.inputTranscription?.text) set({ heard: useAsk.getState().heard + c.inputTranscription.text })
  if (c.outputTranscription?.text) set({ reply: useAsk.getState().reply + c.outputTranscription.text, thinking: false })
  for (const part of c.modelTurn?.parts ?? []) {
    const b64 = part?.inlineData?.data
    if (b64) { play(b64); set({ phase: 'speaking' }) }
  }
  if (c.interrupted) {
    // The person spoke over the answer: drop what's still queued.
    void outCtx?.close(); outCtx = null; playAt = 0; playingUntil = 0
    set({ phase: 'listening' })
  }
  if (c.turnComplete) { turnDone = true; set({ thinking: false }); if (useAsk.getState().phase === 'speaking') set({ phase: 'listening' }) }
}

/** Gemini asked the app to do something; the answer goes back when it's ready. */
async function answerTool(call: { id?: string; name?: string; args?: Record<string, unknown> }) {
  if (!call.id || !call.name) return
  const asked = socket
  tools.set(call.id, true)
  const response = await runTool(call.name, call.args ?? {}).catch(() => ({ error: 'Not available' }))
  if (socket !== asked || !asked || !tools.delete(call.id)) return
  send({ toolResponse: { functionResponses: [{ id: call.id, name: call.name, response }] } })
}

function startMic() {
  if (!mic) throw new Error('mic')
  inCtx = new AudioContext()
  const source = inCtx.createMediaStreamSource(mic)
  node = inCtx.createScriptProcessor(4096, 1, 1)
  const ratio = inCtx.sampleRate / 16000
  delivered = 0
  node.onaudioprocess = e => {
    const input = e.inputBuffer.getChannelData(0)
    delivered++
    if (Date.now() < playingUntil) return // quiet while the answer plays, so Ask doesn't hear itself
    const n = Math.floor(input.length / ratio)
    const pcm = new Int16Array(n)
    for (let i = 0; i < n; i++) { const v = input[Math.floor(i * ratio)]; pcm[i] = Math.max(-1, Math.min(1, v)) * 0x7fff }
    let bin = ''
    const bytes = new Uint8Array(pcm.buffer)
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i])
    send({ realtimeInput: { audio: { data: btoa(bin), mimeType: 'audio/pcm;rate=16000' } } })
  }
  source.connect(node)
  node.connect(inCtx.destination)
}

/** If no sound arrives in the first 1.2 seconds, the mic is started again, up to twice; then it says so. */
function checkMic(attempt: number) {
  setTimeout(() => {
    if (!isActive() || !node || delivered > 0) return
    if (attempt <= 2) { node.disconnect(); void inCtx?.close(); try { startMic(); return checkMic(attempt + 1) } catch { /* below */ } }
    stopAsk()
    set({ phase: 'failed', error: "The microphone didn't start. Tap to talk again." })
  }, 1200)
}

function play(b64: string) {
  if (useAsk.getState().muted) return
  const bin = atob(b64)
  const pcm = new Int16Array(bin.length >> 1)
  for (let i = 0; i < pcm.length; i++) pcm[i] = (bin.charCodeAt(i * 2) | (bin.charCodeAt(i * 2 + 1) << 8)) << 16 >> 16
  if (!pcm.length) return
  outCtx ??= new AudioContext()
  const buffer = outCtx.createBuffer(1, pcm.length, 24000)
  const ch = buffer.getChannelData(0)
  for (let i = 0; i < pcm.length; i++) ch[i] = pcm[i] / 0x8000
  const src = outCtx.createBufferSource()
  src.buffer = buffer
  src.connect(outCtx.destination)
  playAt = Math.max(playAt, outCtx.currentTime + 0.05)
  src.start(playAt)
  playAt += buffer.duration
  // The room's echo dies down 400 ms after the answer ends.
  playingUntil = Date.now() + (playAt - outCtx.currentTime) * 1000 + 400
}
