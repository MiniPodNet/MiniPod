// Turning notes into clips: which notes are audio, and their title, description and tags.
// Mirrors iOS FeedService. Deliberate difference: browsers also play WebM, Ogg and FLAC, so those
// clips are kept wherever this browser can play them.
import { Kind, publicHttps, shortNpub, type NostrEvent } from './nostr'

export interface Clip {
  id: string
  pubkey: string
  name: string
  avatar?: string
  /** lud16 from the author's profile, for zaps. */
  lightning?: string
  title: string
  description: string
  tags: string[]
  audioUrl: string
  duration: number
  timestamp: number
  likes: number
  zaps: number
  reposts: number
  replies: number
  saves: number
  liked: boolean
  saved: boolean
  zapped: boolean
  reposted: boolean
  /** Set when this clip is a voice reply. */
  replyTo?: string
  /** A clip for Friends: who may hear it is private, and so is its audio. In your own, how many friends
   *  got it, or ONLY_ME; 0 in someone else's. Such a clip is never saved with the feed nor asked about on relays. */
  friends?: number
  event: NostrEvent
}

/** `friends` of a clip you kept for yourself. */
export const ONLY_ME = -1

const URL_RE = /https?:\/\/[^\s"'<>]+/g
const AUDIO_EXT = ['mp3', 'm4a', 'aac', 'wav', 'aif', 'aiff', 'caf', 'mpga', 'webm', 'weba', 'ogg', 'oga', 'opus', 'flac']
const NOT_AUDIO_EXT = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'svg', 'bmp', 'heic', 'heif', 'avif', 'pdf', 'txt', 'json', 'html', 'htm',
  'css', 'js', 'md', 'mov', 'mkv', 'avi', 'm3u8', 'mp4']

const extOf = (url: string) => {
  try { return /\.([a-z0-9]{2,5})$/i.exec(new URL(url).pathname)?.[1].toLowerCase() ?? '' } catch { return '' }
}

const probe = typeof document !== 'undefined' ? document.createElement('audio') : null
const playable = new Map<string, boolean>()
/** Whether this browser can play a container (Safari can't play some Ogg and WebM clips). */
function canPlay(mime: string): boolean {
  const type = mime.toLowerCase().split(';')[0].trim()
  const known = playable.get(type)
  if (known !== undefined) return known
  const ok = !probe || probe.canPlayType(type) !== ''
  playable.set(type, ok)
  return ok
}
const EXT_MIME: Record<string, string> = {
  webm: 'audio/webm', weba: 'audio/webm', ogg: 'audio/ogg', oga: 'audio/ogg', opus: 'audio/ogg', flac: 'audio/flac',
  aif: 'audio/aiff', aiff: 'audio/aiff', caf: 'audio/x-caf',
}
const extPlays = (ext: string) => !EXT_MIME[ext] || canPlay(EXT_MIME[ext])

type MediaKind = 'audio' | 'visual' | 'unknown'
const kindOf = (mime: string | undefined, dim: boolean): MediaKind => {
  const type = mime?.toLowerCase().trim() ?? ''
  if (type.startsWith('image/') || dim) return 'visual'
  if (type.startsWith('audio/') || type === 'application/ogg') return 'audio'
  if (type.startsWith('video/')) return 'visual'
  return 'unknown'
}

/** What a note's metadata says about each of its links. */
function mediaInfo(event: NostrEvent) {
  const perUrl = new Map<string, MediaKind>()
  const imeta: MediaKind[] = []
  let wide: MediaKind = 'unknown'
  const mimes: string[] = []
  for (const tag of event.tags) {
    const key = tag[0]?.toLowerCase()
    if ((key === 'm' || key === 'mime') && tag[1]) { wide = kindOf(tag[1], false); mimes.push(tag[1]) }
    else if (key === 'imeta') {
      let url: string | undefined, mime: string | undefined, dim = false
      for (const entry of tag.slice(1)) {
        if (entry.startsWith('url ')) url = entry.slice(4).trim()
        if (entry.startsWith('m ')) mime = entry.slice(2).trim()
        if (entry.startsWith('dim ')) dim = true
      }
      // Voice clips recorded in a browser are often declared as video/webm with no picture.
      const kind = mime?.toLowerCase().startsWith('video/webm') && !dim && event.kind === Kind.voice ? 'audio' : kindOf(mime, dim)
      if (mime) mimes.push(mime)
      imeta.push(kind)
      if (url) perUrl.set(url, kind)
    }
  }
  if (wide === 'unknown' && imeta.length === 1) wide = imeta[0]
  return {
    kind: (url: string): MediaKind => { const k = perUrl.get(url); return k && k !== 'unknown' ? k : wide },
    unplayable: mimes.some(m => m.toLowerCase().startsWith('audio/') && !canPlay(m)),
  }
}

const clean = (raw: string) => raw.trim().replace(/[.,;:!?)\]}"']+$/, '')

export function audioUrlOf(event: NostrEvent): string | null {
  const media = mediaInfo(event)
  if (media.unplayable) return null
  const isVoice = event.kind === Kind.voice || event.kind === Kind.voiceComment || event.kind === Kind.voiceReply
  const candidates: string[] = []
  for (const tag of event.tags) {
    const key = tag[0]?.toLowerCase()
    if (['url', 'audio', 'r', 'u'].includes(key) && tag[1]) candidates.push(tag[1])
    else if (key === 'imeta') for (const entry of tag.slice(1)) { const m = entry.match(URL_RE); if (m) candidates.push(m[0]) }
  }
  candidates.push(...(event.content.match(URL_RE) ?? []))

  for (const raw of candidates) {
    const url = publicHttps(clean(raw))
    if (!url) continue
    const ext = extOf(url)
    if (!extPlays(ext)) continue
    const kind = media.kind(raw.trim())
    if (kind === 'audio') return url
    if (kind === 'visual') {
      // A web recording: WebM without a picture, posted as a voice clip.
      if (isVoice && ext === 'webm' && !event.tags.some(t => t[0] === 'imeta' && t.some(e => e.startsWith('dim ')))) return url
      continue
    }
    if (AUDIO_EXT.includes(ext)) return url
    if (isVoice && !NOT_AUDIO_EXT.includes(ext)) return url
  }
  return null
}

const first = (event: NostrEvent, keys: string[]) => {
  for (const t of event.tags) {
    const v = keys.includes(t[0]?.trim().toLowerCase()) ? t[1]?.trim() : ''
    if (v) return v
  }
  for (const t of event.tags) {
    if (t[0]?.toLowerCase() !== 'imeta') continue
    for (const e of t.slice(1)) for (const k of keys) if (e.toLowerCase().startsWith(k + ' ')) {
      const v = e.slice(k.length + 1).trim()
      if (v) return v
    }
  }
  return ''
}

function contentMeta(content: string): { title: string; description: string } {
  const text = content.trim()
  if (!text) return { title: '', description: '' }
  if (text.startsWith('{')) {
    try {
      const json = JSON.parse(text) as Record<string, unknown>
      const pick = (keys: string[]) => keys.map(k => json[k]).find((v): v is string => typeof v === 'string' && !!v.trim())?.trim() ?? ''
      const title = pick(['title', 'name', 'subject'])
      const description = pick(['summary', 'description', 'desc', 'alt', 'text', 'content', 'body', 'caption'])
      if (title || description) return { title, description }
    } catch { /* plain text */ }
  }
  // Mentions are long codes, not words: a title made of one is unreadable.
  const lines = text.replace(URL_RE, '').replace(/nostr:[a-z0-9]+/gi, '').replace(/[ \t]{2,}/g, ' ')
    .split(/\r?\n/).map(l => l.trim()).filter(Boolean)
  return { title: lines[0] ?? '', description: lines.slice(1).join(' ') }
}

const same = (a: string, b: string) => a.trim().toLowerCase() === b.trim().toLowerCase()

export function clipFrom(event: NostrEvent): Clip | null {
  const audioUrl = audioUrlOf(event)
  if (!audioUrl) return null
  const content = contentMeta(event.content)
  const tagged = first(event, ['title', 'name', 'subject'])
  const title = tagged || content.title
  let description = first(event, ['summary', 'description', 'desc', 'alt']) || content.description
  if (!description && tagged && content.title && !same(tagged, content.title)) description = content.title
  const seen = new Set<string>()
  const tags = event.tags.filter(t => t[0]?.trim().toLowerCase() === 't').map(t => (t[1] ?? '').trim())
    .filter(t => t && !seen.has(t.toLowerCase()) && seen.add(t.toLowerCase()))
  const duration = Math.floor(Number(event.tags.find(t => t[0]?.trim().toLowerCase() === 'duration')?.[1]
    ?? event.tags.find(t => t[0] === 'imeta')?.find(e => e.startsWith('duration '))?.slice(9) ?? 0))
  return {
    id: event.id, pubkey: event.pubkey, name: shortNpub(event.pubkey),
    title, description, tags, audioUrl,
    duration: Number.isFinite(duration) && duration > 0 ? duration : 0,
    timestamp: event.created_at,
    likes: 0, zaps: 0, reposts: 0, replies: 0, saves: 0,
    liked: false, saved: false, zapped: false, reposted: false,
    event,
  }
}

export const titleOf = (clip: Pick<Clip, 'title'>) => clip.title || 'Voice note'

export function clipsFrom(events: NostrEvent[]): Clip[] {
  const seen = new Set<string>()
  return events.filter(e => !seen.has(e.id) && seen.add(e.id))
    .sort((a, b) => b.created_at - a.created_at)
    .map(clipFrom).filter((c): c is Clip => !!c)
}
