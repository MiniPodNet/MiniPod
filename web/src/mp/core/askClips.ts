// Ask: finding and playing clips. Ask can do two things in the app, and only these: look for public
// clips, and play one it found. The app does the looking here and tells Gemini the titles; it never
// sees private chats or Friends clips. Mirrors iOS TalkClips.swift and Android TalkClips.kt.
import { create } from 'zustand'
import { age, MINIPICKS_OWNER } from './nostr'
import { titleOf as plainTitle, type Clip } from './posts'
import { clipsBy, searchClips } from '../state/source'
import { followedPubkeys } from '../state/social'
import { blocked } from '../state/lists'
import { nameOf, want } from '../state/people'

const LIMIT = 5
let found: Clip[] = []
/** The clips on screen. The next question hides them, but "play it" still works. */
export const useAskClips = create<{ shown: Clip[] }>(() => ({ shown: [] }))
/** Plays a clip and closes the conversation. */
let onPlay: (c: Clip) => void = () => undefined
export const setOnPlay = (f: (c: Clip) => void) => { onPlay = f }
export const playFound = (c: Clip) => onPlay(c)
export const clearClips = () => { found = []; useAskClips.setState({ shown: [] }) }
export const hideClips = () => useAskClips.setState({ shown: [] })

export const clipTitle = (c: Clip) => (c.title.trim() || c.description.trim() || plainTitle(c)).slice(0, 140)

const SMALL = new Set(['the', 'and', 'for', 'about', 'with', 'from', 'some', 'any', 'clip', 'clips', 'audio', 'new', 'latest'])
const tokens = (t: string) => t.toLowerCase().split(/[^\p{L}\p{N}]+/u).filter(Boolean)
const wordsOf = (q: string) => tokens(q).filter(w => w.length > 1 && !SMALL.has(w))
/** Whole words count, and so do word beginnings ("ferment" finds "fermentation"). */
function score(c: Clip, words: string[]): number {
  const title = tokens(c.title), rest = [...tokens(c.description), ...c.tags.flatMap(tokens)]
  return words.reduce((sum, w) => {
    const starts = (t: string) => t === w || (w.length > 3 && t.startsWith(w))
    return sum + (title.some(starts) ? 3 : rest.some(starts) ? 1 : 0)
  }, 0)
}

async function find(query: string, following: boolean): Promise<{ clips: Clip[]; follows: number }> {
  const words = wordsOf(query)
  let posts: Clip[]
  let follows = 0
  if (following) {
    const people = await followedPubkeys()
    follows = people.length
    posts = people.length ? await clipsBy(people, words.length ? 100 : 20) : []
  } else {
    const [picks, ...others] = await Promise.all([
      clipsBy([MINIPICKS_OWNER], words.length ? 200 : 20),
      ...words.slice(0, 3).map(w => searchClips(w).catch(() => [])),
    ])
    posts = [...picks, ...others.flat()]
  }
  const seen = new Set<string>()
  posts = posts.filter(c => !seen.has(c.id) && !!seen.add(c.id) && !blocked.has(c.pubkey) && !!c.audioUrl)
  posts = words.length
    ? posts.map(c => ({ c, s: score(c, words) })).filter(x => x.s > 0).sort((a, b) => b.s - a.s || b.c.timestamp - a.c.timestamp).map(x => x.c)
    : posts.sort((a, b) => b.timestamp - a.timestamp)
  posts = posts.slice(0, LIMIT)
  want(posts.map(c => c.pubkey))
  return { clips: posts, follows }
}

/** Answers one request from Gemini. */
export async function runTool(name: string, args: Record<string, unknown>): Promise<Record<string, unknown>> {
  if (name === 'find_clips') {
    const query = String(args.query ?? '').trim().slice(0, 80)
    const following = args.from === 'following'
    const { clips, follows } = await find(query, following)
    found = clips
    useAskClips.setState({ shown: clips })
    if (!clips.length) return { clips: [], note: following && !follows ? "The person doesn't follow anyone yet." : 'Nothing found.' }
    return { clips: clips.map((c, i) => ({ number: i + 1, title: clipTitle(c), by: nameOf(c.pubkey, c.name), seconds: c.duration, posted: age(c.timestamp) })) }
  }
  if (name === 'play_clip') {
    const n = Number(args.number) || 0
    const c = found[n - 1]
    if (!c) return { error: 'No clip with that number. Find clips first.' }
    onPlay(c)
    return { ok: true }
  }
  return { error: 'Unknown' }
}

/** How this version of the app works, sent with each conversation so Ask's help matches what's on screen. */
export const GUIDE = `This is the MiniPod web app. The bar at the bottom has four tabs: Home, Chats, Ask, Profile.
Home: public clips play one after another. The pills at the top choose the feeds (MiniPicks: clips picked by MiniPod; Follow: people you follow, and clips friends shared with you; Global: everyone), topics and language, and time. The magnifying glass at the top left searches people, clips and topics.
Record a clip: on Home, tap the orange plus at the top right. Tap the mic to start and tap to stop, up to 2 minutes. Listen back, add a title if you like, then choose who hears it: Everyone (public) or Friends (private, only people you picked). Then post or send.
On a clip: heart to like, speech bubble for replies, arrows to repost, lightning to zap (send sats to the maker from a Lightning wallet), bookmark to save, and the share button. Reply answers with your voice.
Chats: private voice notes with one person or a group. Only the people in the chat can hear them. Notes from people you don't follow wait in Requests.
Profile: your clips and saved clips. The bell shows notifications, the gear opens Settings.
Settings: themes, account and key backup, what Ask remembers, blocked people, relays.
Public clips can't be fully taken back once posted. Your account is a Nostr key: back it up in Settings, because nobody can recover it for you.`
