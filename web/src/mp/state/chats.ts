// Private chats and groups as the user sees them. Mirrors iOS PrivateChatStore.swift and Android
// MPPrivateStore.kt. What stays in this browser only: what you've heard, groups you made or renamed,
// and who you accepted. Nothing here is published.
import { toast } from './app'
import { create } from 'zustand'
import { deleteClip, fetchMessages, GROUP_FULL, keepForMe, loadVoiceNote, MAX_PARTICIPANTS, reactionKey, roomKey, sendJoined, sendJoinRequest, sendReaction, sendToFriends, sendVoiceNote, sendZapNote, shareEarlierNotes, type ChatZap, type FriendsClip, type Inbox, type Message } from '../core/private'
import { inviteFile, moveGroupInvites, ownInvite, peekPendingInvite, stopInvite, type Invite } from '../core/invite'
import { sidePlayer } from '../core/player'
import { GROUP_PREFIX, marmot, wipeMarmot } from '../core/marmot'
import { getWallet, payWithWallet, plainInvoice } from '../core/zap'
import { load, save } from '../core/storage'
import { now, npubOf, shortNpub } from '../core/nostr'
import { AccountChanged, forgetClosedTabAccounts, me, useAuth } from './auth'
import { forgetDrafts } from './drafts'
import { useFriends } from './friends'
import { blocked } from './lists'
import { fetchProfile, nameOf, want } from './people'
import { useSocial } from './social'

export interface Conversation { peer: string; messages: Message[] } // newest first
export interface Group { id: string; name: string; members: string[]; messages: Message[]; creator: string }

/** A group notice that earlier notes were shared: it shows as a line in the chat, not as a note. */
export const isNotice = (m: Message) => m.sharedNotes !== undefined
interface LocalGroup { name: string; members: string[]; updatedAt: number }

interface Chats {
  owner: string
  messages: Message[]
  loading: boolean
  /** The inbox was read at least once, so an empty list really means no chats. */
  loaded: boolean
  /** No relay answered the last check. */
  failed: boolean
  heard: Set<string>
  accepted: Set<string>
  localGroups: Record<string, LocalGroup>
  /** Groups joined from an invite, and groups left (hidden here; NIP-17 has no way to leave a room). */
  acceptedGroups: Set<string>
  leftGroups: Set<string>
  /** Groups muted in this browser: no new-note dot, and skipped by "Play new notes". */
  mutedGroups: Set<string>
  /** The chat on screen: a person's pubkey, or a group id. */
  open: { kind: 'person' | 'group'; id: string } | null
  sending: boolean
  /** The note or clip being answered in the open chat. */
  replyTo: Message | null
  /** Recorded on the list of chats, waiting for "Send to". */
  waitingNote: { blob: Blob; duration: number; url: string } | null
  /** Hearts by note id: who hearted it. */
  hearts: Record<string, string[]>
  /** Zaps inside chats, by zap note id (so our own copy coming back isn't counted twice). */
  zaps: Record<string, ChatZap>
  /** Marmot groups (by "mls:" id): their name and people, so a group shows before its first note. */
  marmotInfo: Record<string, { name: string; members: string[] }>
  /** Your own hearts in Marmot chats, by note id: the heart's id, to take it back. */
  marmotHearts: Record<string, string>
  /** Requests to join your groups (from your invite links) you said "Not now" to or answered. */
  doneJoins: Set<string>
  /** The newest note from someone new, or invite to a group, that was there when Chats was last open. */
  newPeopleSeenAt: number
  /** Groups you asked to join from someone's link: name and who, until they add you. */
  asked: Record<string, { name: string; from: string; at: number }>
  /** Your clips you deleted, by clip id: relays may still have the sealed note. */
  deletedClips: Set<string>
}

export const useChats = create<Chats>(() => ({
  owner: '', messages: [], loading: false, loaded: false, failed: false, heard: new Set(), accepted: new Set(), localGroups: {}, acceptedGroups: new Set(), leftGroups: new Set(), mutedGroups: new Set(), open: null, sending: false, replyTo: null, waitingNote: null, hearts: {}, zaps: {}, marmotInfo: {}, marmotHearts: {}, doneJoins: new Set(), asked: {}, deletedClips: new Set(), newPeopleSeenAt: 0,
}))

const keyFor = (pk: string) => `mp2.chats.${pk}`

/** Deletes everything this browser keeps for an account that has signed out: chats, lists and what Ask remembers. */
/** True once all of it is really gone; otherwise what's left is deleted when MiniPod next starts. */
export async function forgetAccount(pk: string): Promise<boolean> {
  if (!pk || me() === pk) return false
  const chatsGone = await wipeMarmot(pk)
  const draftsGone = await forgetDrafts(pk)
  let keysGone = true
  try {
    for (const k of Object.keys(localStorage)) if (k.endsWith('.' + pk)) localStorage.removeItem(k)
    keysGone = !Object.keys(localStorage).some(k => k.endsWith('.' + pk))
  } catch { keysGone = false }
  return chatsGone && draftsGone && keysGone
}
/** On a plain sign-out: the account's direct-chat copy goes (its texts and the keys to its voice
 *  notes); they load again from relays on the next sign-in. What it has heard and accepted, and its
 *  group chats (which only this browser keeps), stay. */
export function forgetMessages(pk: string) {
  if (!pk || me() === pk) return
  const saved = load<Saved | null>(keyFor(pk), null)
  if (!saved) return
  const { heard, accepted, groups, acceptedGroups, leftGroups, mutedGroups, deletedClips, newPeopleSeenAt } = saved
  save(keyFor(pk), { heard, accepted, groups, acceptedGroups, leftGroups, mutedGroups, deletedClips, newPeopleSeenAt, messages: [] } satisfies Saved)
  // If the browser won't write the shorter copy, none is kept.
  if (load<Saved | null>(keyFor(pk), null)?.messages.length) try { localStorage.removeItem(keyFor(pk)) } catch { /* private */ }
}
interface Saved { heard: string[]; accepted: string[]; groups: Record<string, LocalGroup>; acceptedGroups?: string[]; leftGroups?: string[]; mutedGroups?: string[]; messages: Message[]; hearts?: Record<string, string[]>; zaps?: Record<string, ChatZap>
  doneJoins?: string[]; asked?: Chats['asked']; deletedClips?: string[]; newPeopleSeenAt?: number
  /** When the inbox was last read: the next check asks from there. Never taken from a note, whose date the sender writes. */
  checkedAt?: number }

function persist() {
  const s = useChats.getState()
  if (!s.owner) return
  save(keyFor(s.owner), {
    heard: [...s.heard].slice(-2000), accepted: [...s.accepted], groups: s.localGroups,
    acceptedGroups: [...s.acceptedGroups], leftGroups: [...s.leftGroups], mutedGroups: [...s.mutedGroups],
    // Only what's needed to show the list straight away; the voice notes themselves stay encrypted on the server.
    // Marmot notes are kept by Marmot itself (in this browser's database), so they aren't saved twice.
    messages: s.messages.filter(m => m.via !== 'marmot').slice(0, 300), hearts: s.hearts, zaps: s.zaps,
    checkedAt: lastFetch || undefined, doneJoins: [...s.doneJoins].slice(-500), asked: s.asked, deletedClips: [...s.deletedClips], newPeopleSeenAt: s.newPeopleSeenAt,
  } satisfies Saved)
}

function configure(pk: string) {
  if (useChats.getState().owner === pk) return
  for (const url of opened.values()) URL.revokeObjectURL(url)
  opened.clear()
  // Nothing of the last account's goes on: its unsent note, and its Marmot client.
  const note = useChats.getState().waitingNote
  if (note) URL.revokeObjectURL(note.url)
  if (!pk) marmot.stop()
  const saved = pk ? load<Saved | null>(keyFor(pk), null) : null
  useChats.setState({
    owner: pk, messages: saved?.messages ?? [], heard: new Set(saved?.heard ?? []), accepted: new Set(saved?.accepted ?? []),
    localGroups: saved?.groups ?? {}, acceptedGroups: new Set(saved?.acceptedGroups ?? []), leftGroups: new Set(saved?.leftGroups ?? []), mutedGroups: new Set(saved?.mutedGroups ?? []), open: null, replyTo: null, waitingNote: null, sending: (sendsUnderWay.get(pk) ?? 0) > 0, loaded: false, failed: false, loading: false, hearts: saved?.hearts ?? {}, zaps: saved?.zaps ?? {}, marmotInfo: {}, marmotHearts: {},
    doneJoins: new Set(saved?.doneJoins ?? []), asked: saved?.asked ?? {}, deletedClips: new Set(saved?.deletedClips ?? []), newPeopleSeenAt: saved?.newPeopleSeenAt ?? 0,
  })
  lastFetch = saved?.checkedAt ?? 0
}

let lastFetch = 0
let timer: ReturnType<typeof setInterval> | null = null

export async function refreshChats(force = false) {
  const pk = me()
  configure(pk)
  if (!pk) return
  const s = useChats.getState()
  if (s.loading || (!force && now() - lastFetch < 20)) return
  useChats.setState({ loading: true })
  // Marmot starts alongside; its notes join the list as they're read.
  void marmot.start().then(syncMarmot)
  try {
    const started = now()
    const since = Math.min(lastFetch, started)
    const found = await fetchMessages(since || undefined, soFar => add(pk, soFar))
    if (useChats.getState().owner !== pk) return
    // No relay answered: ask for the same period next time, or a note sent meanwhile is missed.
    if (!found) { useChats.setState({ failed: true }); return }
    lastFetch = started
    add(pk, found)
    useChats.setState({ loaded: true, failed: false })
    persist()
  } catch { /* try again next time */ } finally {
    if (useChats.getState().owner === pk) useChats.setState({ loading: false })
  }
}

function add(pk: string, found: Inbox) {
  if (useChats.getState().owner !== pk) return
  const all = new Map(useChats.getState().messages.map(m => [m.id, m]))
  for (const m of found.messages) all.set(m.id, m)
  // Only your own word deletes a clip, and only one of yours.
  const deletedClips = new Set([...useChats.getState().deletedClips, ...found.deletions.filter(d => d.sender === pk).map(d => d.clipId)])
  const messages = [...all.values()].filter(m => !(m.sender === pk && m.clipId && deletedClips.has(m.clipId))).sort((a, b) => b.createdAt - a.createdAt)
  want([...new Set(messages.flatMap(m => m.participants))])
  const hearts = { ...useChats.getState().hearts }
  for (const r of found.reactions) {
    const set = new Set(hearts[r.target] ?? [])
    if (r.content === '-') set.delete(r.sender); else set.add(r.sender)
    hearts[r.target] = [...set]
  }
  const zaps = { ...useChats.getState().zaps }
  for (const z of found.zaps) zaps[z.id] = z
  useChats.setState({ messages, hearts, zaps, deletedClips })
  answeredInvites(pk, found.messages)
}

/** Someone answered a link you made: they're no longer a stranger, and the note from the link joins
 *  your chat with them, so it reads as it happened. Only links still working count (7 days). A note's
 *  link is for one person, so their first reply also closes it. */
function answeredInvites(pk: string, found: Message[]) {
  const s = useChats.getState()
  const accepted = new Set(s.accepted)
  const extra: Message[] = []
  for (const m of found) {
    if (!m.invite || m.join || m.sender === pk) continue
    const mine = ownInvite(pk, m.invite)
    if (!mine || mine.group) continue
    if (!m.joined) stopInvite(pk, mine.id, true)
    if (accepted.has(m.sender)) continue
    accepted.add(m.sender)
    if (mine.note) extra.push(inviteNote(mine.id, pk, m.sender, mine.note, mine.createdAt))
  }
  if (accepted.size === s.accepted.size) return
  const known = new Set(s.messages.map(m => m.id))
  useChats.setState({ accepted, messages: [...s.messages, ...extra.filter(m => !known.has(m.id))].sort((a, b) => b.createdAt - a.createdAt), heard: new Set([...s.heard, ...extra.map(m => m.id)]) })
  persist()
}

/** The note an invite link carried, as a note in the chat between its maker and the person. */
const inviteNote = (id: string, from: string, to: string, note: NonNullable<Invite['note']>, at: number): Message =>
  ({ id: `link-${id}-${to.slice(0, 8)}`, sender: from, participants: [from, to], createdAt: at, file: inviteFile(note), fromInvite: true })

// MARK: Marmot

/** Reads the Marmot chats and puts their notes and hearts in the list with the NIP-17 ones. */
let syncing = false, again = false
export async function syncMarmot() {
  if (syncing) { again = true; return }
  syncing = true
  try {
    do {
      again = false
      const owner = useChats.getState().owner
      if (!owner || !marmot.ready) return
      await marmot.readInvites()
      const chats = await marmot.chats()
      const s = useChats.getState()
      if (s.owner !== owner) return
      const notes = chats.flatMap(c => c.messages)
      const all = new Map(s.messages.filter(m => m.via !== 'marmot').map(m => [m.id, m]))
      for (const m of notes) all.set(m.id, m)
      const hearts = { ...s.hearts }, marmotHearts: Record<string, string> = {}
      for (const c of chats) for (const m of c.messages) hearts[m.id] = []
      for (const c of chats) for (const r of c.reactions) {
        if (r.content === '-' || !hearts[r.target]) continue
        hearts[r.target] = [...new Set([...hearts[r.target], r.sender])]
        if (r.sender === owner) marmotHearts[r.target] = r.id
      }
      const marmotInfo: Chats['marmotInfo'] = {}
      for (const c of chats) if (!c.direct) marmotInfo[GROUP_PREFIX + c.id] = { name: c.name, members: c.members }
      want([...new Set(notes.flatMap(m => m.participants))])
      useChats.setState({ messages: [...all.values()].sort((a, b) => b.createdAt - a.createdAt), hearts, marmotHearts, marmotInfo })
    } while (again)
  } catch (e) { console.warn('[Marmot] sync', e) } finally { syncing = false }
}
marmot.onChange = () => { void syncMarmot() }
marmot.blocked = pk => blocked.has(pk)
marmot.wanted = (pk, group) => {
  const s = useChats.getState()
  return useSocial.getState().following.has(pk) || useFriends.getState().friends.includes(pk) || s.accepted.has(pk) || s.acceptedGroups.has(GROUP_PREFIX + group)
}

const isMarmotGroup = (id: string) => id.startsWith(GROUP_PREFIX)
const mlsId = (id: string) => id.slice(GROUP_PREFIX.length)

/** A person is reached by Marmot when there's a Marmot chat with them or they publish a join key. */
async function goesByMarmot(peer: string) {
  return marmot.ready && (!!marmot.directChat(peer) || await marmot.hasJoinKey(peer))
}

/** Checks the inbox while signed in. */
export function startChats() {
  const go = () => { void refreshChats() }
  useAuth.subscribe((a, b) => { if (a.pubkey !== b.pubkey) { configure(a.pubkey); if (a.pubkey) void refreshChats(true) } })
  configure(me())
  if (me()) void refreshChats(true)
  timer ??= setInterval(() => { if (me() && document.visibilityState === 'visible') go() }, 45_000)
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible' && me()) go() })
}

// MARK: Reading the list

const isGroupMsg = (m: Message) => m.participants.length > 2 || !!m.groupId
const groupKey = (m: Message) => m.groupId ?? 'room:' + roomKey(m)

export function conversations(s: Chats): Conversation[] {
  const by = new Map<string, Message[]>()
  for (const m of s.messages) {
    if (isGroupMsg(m) || isFriendsClip(m, s) || m.join || m.joined || !m.participants.includes(s.owner)) continue
    const peer = m.participants.find(p => p !== s.owner)
    if (!peer) continue
    by.set(peer, [...(by.get(peer) ?? []), m])
  }
  return [...by.entries()].map(([peer, messages]) => ({ peer, messages })).sort((a, b) => b.messages[0].createdAt - a.messages[0].createdAt)
}

export function isRequest(c: Conversation, s: Chats, follows: Set<string>) {
  return !follows.has(c.peer) && !useFriends.getState().friends.includes(c.peer) && !s.accepted.has(c.peer) && !c.messages.some(m => m.sender === s.owner)
}

// MARK: Clips for Friends

/** A clip that belongs in Follow rather than in a chat: your own, or from someone you follow, chose as
 *  a friend or accepted. A clip from anyone else waits in Requests like any other note. */
export const isFriendsClip = (m: Message, s: Chats) => !!m.clipId && !!m.file
  && (m.sender === s.owner || useSocial.getState().following.has(m.sender) || useFriends.getState().friends.includes(m.sender) || s.accepted.has(m.sender))

/** Your own clip that went to nobody else. */
export const isOnlyMe = (m: Message, s: Chats) => m.sender === s.owner && !!m.clipId && m.friendCount === 0

/** Clips friends shared with you, and your own, newest first. One per clip: sending again after a
 *  missed friend leaves a second copy of your own. */
export function friendsClips(s: Chats): Message[] {
  const seen = new Set<string>()
  return s.messages.filter(m => isFriendsClip(m, s) && !blocked.has(m.sender))
    .sort((a, b) => b.createdAt - a.createdAt || (b.friendCount ?? 0) - (a.friendCount ?? 0))
    .filter(m => !seen.has(m.sender + m.clipId) && seen.add(m.sender + m.clipId))
}

/** The title of the Friends clip a note answers, when that clip is known here. */
export function clipTitle(m: Message, s: Chats): string | undefined {
  if (!m.aboutClip) return undefined
  const peer = m.participants.find(p => p !== s.owner)
  const clip = s.messages.find(x => x.clipId === m.aboutClip && (x.sender === s.owner || x.sender === peer))
  return clip ? clip.title ?? 'Voice note' : 'a clip for friends'
}

/** Sends the clip to everyone still waiting for it, and keeps your own copy. One for only you is just kept. */
export async function shareWithFriends(clip: FriendsClip, progress: (sent: number) => void) {
  const m = clip.onlyMe ? await keepForMe(clip) : await sendToFriends(clip, progress)
  const s = useChats.getState()
  if (s.owner !== m.sender) return
  opened.set(m.id, URL.createObjectURL(clip.audio))
  useChats.setState({ messages: [m, ...s.messages.filter(x => x.id !== m.id)], heard: new Set([...s.heard, m.id]) })
  persist()
}

/** Deletes one of your Friends or Only me clips from your devices and the servers. Throws, with nothing deleted, when no relay took it.
 *  Returns whether the servers confirmed its file is gone too. */
export async function deleteOwnClip(m: Message): Promise<boolean> {
  const clean = await deleteClip(m)
  const s = useChats.getState()
  if (s.owner !== m.sender) return clean
  useChats.setState({ messages: s.messages.filter(x => x.sender !== m.sender || x.clipId !== m.clipId), deletedClips: new Set([...s.deletedClips, m.clipId!]) })
  persist()
  const url = opened.get(m.id)
  if (url) { opened.delete(m.id); URL.revokeObjectURL(url) }
  return clean
}

/** Voice notes opened on this page, so each is downloaded and decrypted once. */
const opened = new Map<string, string>()
export async function noteAudio(m: Message): Promise<string> {
  const known = opened.get(m.id)
  if (known) return known
  if (!m.file) throw new Error('This note has no audio')
  const owner = useChats.getState().owner
  const blob = m.via === 'marmot' ? await marmot.download(m) : await loadVoiceNote(m.file)
  // Another account took over while it was downloading.
  if (useChats.getState().owner !== owner) throw new Error('The account changed')
  const url = opened.get(m.id) ?? URL.createObjectURL(blob)
  opened.set(m.id, url)
  return url
}

export const firstName = (pk: string) => {
  if (pk === me()) return 'You'
  const name = nameOf(pk)
  // Someone with no profile name: "New person …xypc", as in the chat list.
  return name === shortNpub(pk) ? `New person …${npubOf(pk).slice(-4)}` : name.split(' ')[0]
}

export function groups(s: Chats): Group[] {
  const by = new Map<string, Message[]>()
  for (const m of s.messages) if (isGroupMsg(m) && m.participants.includes(s.owner) && !s.leftGroups.has(groupKey(m))) by.set(groupKey(m), [...(by.get(groupKey(m)) ?? []), m])
  for (const id of Object.keys(s.localGroups)) if (!by.has(id)) by.set(id, [])
  for (const id of Object.keys(s.marmotInfo)) if (!by.has(id) && !s.leftGroups.has(id)) by.set(id, [])
  return [...by.entries()].map(([id, notes]) => {
    const local = s.localGroups[id]
    const latest = notes[0]
    const mls = s.marmotInfo[id]
    // A Marmot group's people are whoever is in it now, whatever the last note says.
    const members = mls ? [...new Set([...mls.members, s.owner])]
      : local && local.updatedAt >= (latest?.createdAt ?? 0) ? [...new Set([...local.members, s.owner])] : latest?.participants ?? [s.owner]
    const subject = notes.find(m => m.subject)
    const name = local && local.updatedAt >= (subject?.createdAt ?? 0) ? local.name
      : mls?.name || subject?.subject || members.filter(p => p !== s.owner).map(firstName).sort().slice(0, 3).join(', ')
    return { id, name, members, messages: notes, creator: notes[notes.length - 1]?.sender ?? s.owner }
  }).sort((a, b) => Math.max(b.messages[0]?.createdAt ?? 0, s.localGroups[b.id]?.updatedAt ?? 0) - Math.max(a.messages[0]?.createdAt ?? 0, s.localGroups[a.id]?.updatedAt ?? 0))
}

/** Someone you don't follow added you, and you haven't joined, written or made it yourself. */
export function isGroupInvite(g: Group, s: Chats, follows: Set<string>) {
  // You asked to join it from their link.
  if (Object.values(s.asked).some(a => g.members.includes(a.from) && (g.messages[0]?.createdAt ?? 0) >= a.at)) return false
  return !s.acceptedGroups.has(g.id) && !s.localGroups[g.id] && !g.messages.some(m => m.sender === s.owner) && !follows.has(g.creator)
}

export const isUnheard = (m: Message, s: Chats) => m.sender !== s.owner && !s.heard.has(m.id) && !isNotice(m)

/** When each request (a note from someone you don't follow) and group invite last had a note. */
const newPeopleTimes = (s: Chats, follows: Set<string>) => [
  ...conversations(s).filter(c => isRequest(c, s, follows)).map(c => c.messages[0].createdAt),
  ...groups(s).filter(g => isGroupInvite(g, s, follows) && g.messages.length).map(g => g.messages[0].createdAt),
]

export function markNewPeopleSeen() {
  const s = useChats.getState()
  const newest = Math.max(0, ...newPeopleTimes(s, useSocial.getState().following))
  if (newest > s.newPeopleSeenAt) { useChats.setState({ newPeopleSeenAt: newest }); persist() }
}

/** For the dot on "Chats": notes in your chats and groups you haven't played, and new people.
 *  Someone new here follows nobody yet, so a friend's first note is a request. */
export function useChatsUnheard(): number {
  const s = useChats()
  const follows = useSocial(x => x.following)
  useFriends(x => x.friends)
  if (!s.owner) return 0
  const clips = friendsClips(s).filter(m => isUnheard(m, s)).length
  const fromChats = conversations(s).filter(c => !isRequest(c, s, follows)).reduce((n, c) => n + c.messages.filter(m => isUnheard(m, s)).length, 0)
  return clips + fromChats + newPeopleTimes(s, follows).filter(t => t > s.newPeopleSeenAt).length + groups(s).filter(g => !isGroupInvite(g, s, follows) && !s.mutedGroups.has(g.id)).reduce((n, g) => n + g.messages.filter(m => isUnheard(m, s)).length, 0)
}

// MARK: Changes

export function markHeard(id: string) {
  const s = useChats.getState()
  if (s.heard.has(id)) return
  useChats.setState({ heard: new Set([...s.heard, id]) })
  persist()
}

export function openChat(kind: 'person' | 'group', id: string) {
  const s = useChats.getState()
  if (kind === 'person' && !s.accepted.has(id)) useChats.setState({ accepted: new Set([...s.accepted, id]) })
  useChats.setState({ open: { kind, id }, replyTo: null })
  persist()
  // Opening a request says yes to it, so a private chat that was waiting is joined now.
  if (kind === 'person') void syncMarmot()
}
export const closeChat = () => { catchingUp = false; useChats.setState({ open: null, replyTo: null }) }

// MARK: Playing notes in order

/** The open chat's notes, oldest first (newest at the bottom, like a chat). */
export function openNotes(s: Chats): Message[] {
  const open = s.open
  if (!open) return []
  if (open.kind === 'group') return [...(groups(s).find(g => g.id === open.id)?.messages ?? [])].reverse()
  return s.messages.filter(m => m.participants.length === 2 && !m.groupId && !isFriendsClip(m, s) && m.participants.includes(open.id)).reverse()
}

/** Plays a voice note in its bubble; downloads and decrypts it first. */
export async function playNote(m: Message) {
  const url = await noteAudio(m)
  markHeard(m.id)
  sidePlayer.load(m.id, url)
}

let catchingUp = false

/** For "Play new notes": chats and groups with voice notes you haven't played (muted groups left out). */
export function catchUpCount(s: Chats, follows: Set<string>): number {
  const fresh = (ms: Message[]) => ms.filter(m => m.file && isUnheard(m, s)).length
  return conversations(s).filter(c => !isRequest(c, s, follows)).reduce((n, c) => n + fresh(c.messages), 0)
    + groups(s).filter(g => !isGroupInvite(g, s, follows) && !s.mutedGroups.has(g.id)).reduce((n, g) => n + fresh(g.messages), 0)
}

/** Opens each chat with new notes in turn (people first, then groups) and plays them one after another. */
export function startCatchUp(follows: Set<string>) {
  catchingUp = true
  catchUpFollows = follows
  nextCatchUp()
}
let catchUpFollows = new Set<string>()

function nextCatchUp() {
  const s = useChats.getState()
  const fresh = (ms: Message[]) => ms.some(m => m.file && isUnheard(m, s))
  const chat = conversations(s).find(c => !isRequest(c, s, catchUpFollows) && fresh(c.messages))
  const group = chat ? undefined : groups(s).find(g => !isGroupInvite(g, s, catchUpFollows) && !s.mutedGroups.has(g.id) && fresh(g.messages))
  if (!chat && !group) { closeChat(); toast("You're all caught up"); return }
  openChat(chat ? 'person' : 'group', chat ? chat.peer : group!.id)
  const first = openNotes(useChats.getState()).find(m => m.file && isUnheard(m, useChats.getState()))
  if (first) playNote(first).catch(e => { toast((e as Error).message, 'error'); catchingUp = false })
}

// When a note ends, the next unheard one in the same chat plays; while catching up, then the next chat.
sidePlayer.onEnded = () => {
  const s = useChats.getState()
  const notes = openNotes(s)
  const at = notes.findIndex(m => m.id === sidePlayer.snapshot().key)
  if (at < 0) return
  const next = notes.slice(at + 1).find(m => m.file && isUnheard(m, s))
  if (next) playNote(next).catch(e => toast((e as Error).message, 'error'))
  else if (catchingUp) nextCatchUp()
}

export function joinGroup(id: string) {
  const s = useChats.getState()
  useChats.setState({ acceptedGroups: new Set([...s.acceptedGroups, id]) })
  persist()
  if (isMarmotGroup(id)) void syncMarmot()
}

export function leaveGroup(id: string) {
  if (isMarmotGroup(id)) void marmot.leave(mlsId(id))
  const s = useChats.getState()
  const { [id]: _, ...rest } = s.localGroups
  useChats.setState({ leftGroups: new Set([...s.leftGroups, id]), localGroups: rest, open: s.open?.id === id ? null : s.open })
  persist()
}

/** Changes go out with the next note, as on the phones. */
function changeGroup(g: Group, change: Partial<LocalGroup>) {
  const s = useChats.getState()
  const local = s.localGroups[g.id] ?? { name: g.name, members: g.members.filter(p => p !== s.owner), updatedAt: 0 }
  useChats.setState({ localGroups: { ...s.localGroups, [g.id]: { ...local, members: g.members.filter(p => p !== s.owner), ...change, updatedAt: now() } } })
  persist()
}
export const renameGroup = (g: Group, name: string) => changeGroup(g, { name })
export function addMembers(g: Group, people: string[]) {
  const all = [...new Set([...g.members, ...people])].filter(p => p !== useChats.getState().owner)
  if (all.length + 1 > MAX_PARTICIPANTS) throw new Error(GROUP_FULL)
  if (isMarmotGroup(g.id)) {
    // Marmot sends the invites itself; the group's people change once they're in.
    void marmot.invite(mlsId(g.id), people.filter(p => !g.members.includes(p)))
      .then(ok => { if (!ok) toast("Some people couldn't be added. They may not use a Marmot app.", 'error') })
    return
  }
  changeGroup(g, { members: all })
}
export function toggleMuteGroup(id: string) {
  const s = useChats.getState()
  const muted = new Set(s.mutedGroups)
  if (muted.has(id)) muted.delete(id); else muted.add(id)
  useChats.setState({ mutedGroups: muted })
  persist()
}

/** Re-sends earlier notes in a group to people just added. `last` undefined means all of them. */
export async function shareEarlier(groupId: string, people: string[], last?: number): Promise<number> {
  const s = useChats.getState()
  const g = groups(s).find(x => x.id === groupId)
  // Marmot groups don't share earlier notes: new people only hear from when they joined.
  if (!g || groupId.startsWith('room:') || isMarmotGroup(groupId)) return 0
  const voice = g.messages.filter(m => m.file && !isNotice(m) && !people.includes(m.sharedFrom ?? m.sender)) // newest first
  const notes = (last ? voice.slice(0, last) : voice).reverse()
  if (!notes.length) return 0
  const notice = await shareEarlierNotes(notes, people, g.members, g.id, g.name)
  const now2 = useChats.getState()
  if (now2.owner !== s.owner) return 0
  useChats.setState({ messages: [notice, ...now2.messages.filter(x => x.id !== notice.id)] })
  persist()
  return notice.sharedNotes ?? 0
}

// MARK: Invite links (docs/invites.md)

/** Someone's link opened here: they count as someone you chose, and their note waits in your chat. */
export function openInvite(inv: Invite) {
  // Right after signing up, the chats may not have loaded this account yet.
  configure(me())
  const s = useChats.getState()
  if (!s.owner || inv.from === s.owner) return
  const accepted = new Set([...s.accepted, inv.from])
  const note = inv.note && !inv.group ? inviteNote(inv.id, inv.from, s.owner, inv.note, now()) : undefined
  const messages = note && !s.messages.some(m => m.id === note.id) ? [note, ...s.messages] : s.messages
  useChats.setState({ accepted, messages })
  want([inv.from])
  persist()
}

/** Asks the link's maker to add you to their group. */
export async function askToJoin(inv: Invite) {
  if (!inv.group) return
  const owner = useChats.getState().owner
  const m = await sendJoinRequest(inv.from, inv.id, inv.group.id)
  const s = useChats.getState()
  if (s.owner !== owner) return
  useChats.setState({ messages: [m, ...s.messages], asked: { ...s.asked, [inv.group.id]: { name: inv.group.name, from: inv.from, at: now() } } })
  persist()
}

/** People asking to join one of your groups by a link you made, newest first. */
export function joinRequests(s: Chats): { m: Message; group: Group }[] {
  const gs = groups(s)
  const seen = new Set<string>()
  return s.messages.filter(m => m.join && m.invite && m.sender !== s.owner && !s.doneJoins.has(m.id) && !blocked.has(m.sender))
    .flatMap(m => {
      const mine = ownInvite(s.owner, m.invite!)
      const group = mine && mine.ref === m.join ? gs.find(g => g.id === mine.group) : undefined
      if (!group || group.members.includes(m.sender) || seen.has(m.sender + group.id)) return []
      seen.add(m.sender + group.id)
      return [{ m, group }]
    })
}
/** People who joined MiniPod from a link of yours, newest first. A few at most: your public link is
 *  public, so strangers could send these too. */
export function joinedFromLinks(s: Chats): Message[] {
  const seen = new Set<string>()
  return s.messages.filter(m => {
    if (!m.joined || m.sender === s.owner || s.doneJoins.has(m.id) || blocked.has(m.sender) || now() - m.createdAt > 30 * 86400 || seen.has(m.sender)) return false
    seen.add(m.sender)
    return true
  }).slice(0, 3)
}
/** Says yes to someone: their notes come to Chats, not Requests. */
export function acceptPerson(pubkey: string) {
  useChats.setState({ accepted: new Set([...useChats.getState().accepted, pubkey]) })
  persist()
}

/** A new account made from someone's link lets that person know. (For a group, asking to join does it.) */
export async function tellInviter(inviter: string) {
  const inv = peekPendingInvite()?.inv
  if (inv?.group) return
  for (let i = 0; i < 2; i++) {
    try { if (await sendJoined(inviter, inv?.from === inviter ? inv.id : undefined)) return } catch { /* tried once more */ }
    await new Promise(r => setTimeout(r, 4000))
  }
}
export function doneWithJoin(id: string) {
  const s = useChats.getState()
  useChats.setState({ doneJoins: new Set([...s.doneJoins, id]) })
  persist()
}

export function createGroup(name: string, members: string[]): string {
  const id = crypto.randomUUID().toLowerCase()
  const s = useChats.getState()
  useChats.setState({ localGroups: { ...s.localGroups, [id]: { name, members: members.filter(p => p !== s.owner), updatedAt: now() } } })
  persist()
  return id
}

/** Sends a voice note to the open chat. */
/** Sends under way, per account: "sending" shows only while one of the account in use is. */
const sendsUnderWay = new Map<string, number>()
const sendsChanged = (owner: string, by: number) => {
  const n = (sendsUnderWay.get(owner) ?? 0) + by
  if (n > 0) sendsUnderWay.set(owner, n); else sendsUnderWay.delete(owner)
  if (useChats.getState().owner === owner) useChats.setState({ sending: n > 0 })
}

export async function sendToOpen(audio: Blob, duration: number) {
  const s = useChats.getState()
  if (!s.open) return
  let recipients: string[], opts: { subject?: string; groupId?: string; replyTo?: string; aboutClip?: string; invite?: string } = {}
  if (s.open.kind === 'person') recipients = [s.open.id]
  else {
    const g = groups(s).find(x => x.id === s.open!.id)
    if (!g) return
    recipients = g.members.filter(p => p !== s.owner)
    if (!recipients.length) throw new Error('Nobody is in this group yet. Add people or send them an invite link first.')
    // Notes from other apps have no MiniPod id; keep their room as it is so it stays one chat.
    opts = { subject: g.name, groupId: g.id.startsWith('room:') ? undefined : g.id }
  }
  const answers = s.replyTo
  if (answers) opts = { ...opts, replyTo: answers.id, aboutClip: answers.clipId }
  // The first answer to someone's link says which link, so their app knows who you are.
  const link = s.open.kind === 'person' ? s.messages.find(m => m.fromInvite && m.sender === s.open!.id) : undefined
  if (link && !s.messages.some(m => m.sender === s.owner && !m.joined && m.participants.includes(link.sender))) opts = { ...opts, invite: link.id.split('-')[1] }
  if (recipients.length + 1 > MAX_PARTICIPANTS) throw new Error(GROUP_FULL)
  // Everything below waits (relays, uploads, Marmot), and someone may switch accounts meanwhile:
  // a result is only kept while the account that sent it is still the one in use.
  const owner = s.owner
  const here = () => !!owner && useChats.getState().owner === owner && me() === owner
  sendsChanged(owner, 1)
  try {
    const open = s.open
    const group = open.kind === 'group' ? groups(s).find(x => x.id === open.id) : undefined
    let marmotGroup: string | undefined
    // The first answer to someone's link goes as NIP-17: it has to name the link.
    if (open.kind === 'person' && !opts.invite && await goesByMarmot(open.id)) marmotGroup = await marmot.startDirect(open.id)
    else if (group && isMarmotGroup(group.id)) marmotGroup = mlsId(group.id)
    // A new group with nothing in it yet goes by Marmot when everyone in it can.
    else if (group && !group.messages.length && !group.id.startsWith('room:') && s.localGroups[group.id] && marmot.ready && await marmot.everyoneHasJoinKey(recipients)) {
      marmotGroup = await marmot.createGroup(group.name, recipients)
      if (!here()) throw new AccountChanged()
      const now1 = useChats.getState()
      const { [group.id]: _, ...rest } = now1.localGroups
      moveGroupInvites(owner, group.id, GROUP_PREFIX + marmotGroup)
      useChats.setState({ localGroups: rest, marmotInfo: { ...now1.marmotInfo, [GROUP_PREFIX + marmotGroup]: { name: group.name, members: [...recipients, s.owner] } }, open: now1.open?.id === group.id ? { kind: 'group', id: GROUP_PREFIX + marmotGroup } : now1.open })
    }
    if (!here()) throw new AccountChanged()
    if (marmotGroup) {
      const id = await marmot.sendVoiceNote(marmotGroup, audio, duration)
      if (!here()) return // sent; it shows when that account is back
      const now2 = useChats.getState()
      useChats.setState({ heard: new Set([...now2.heard, id]), ...(now2.replyTo === answers ? { replyTo: null } : {}) })
      persist()
      await syncMarmot()
      return
    }
    const m = await sendVoiceNote(audio, duration, recipients, opts)
    if (!here()) return // sent; its copy comes back from that account's inbox
    const now2 = useChats.getState()
    useChats.setState({ messages: [m, ...now2.messages.filter(x => x.id !== m.id)], heard: new Set([...now2.heard, m.id]), ...(now2.replyTo === answers ? { replyTo: null } : {}) })
    persist()
  } finally { sendsChanged(owner, -1) }
}

/** Drops a note recorded on the list of chats that wasn't sent. */
export function dropWaitingNote() {
  const n = useChats.getState().waitingNote
  if (n) URL.revokeObjectURL(n.url)
  useChats.setState({ waitingNote: null })
}

/** Sends the note recorded on the list of chats to a chat or group, and opens it. */
export async function sendWaitingNote(kind: 'person' | 'group', id: string): Promise<boolean> {
  const n = useChats.getState().waitingNote
  if (!n) return false
  openChat(kind, id)
  try {
    await sendToOpen(n.blob, n.duration)
    // Only this note: by now another one (or another account's) may be waiting.
    if (useChats.getState().waitingNote === n) dropWaitingNote()
    else URL.revokeObjectURL(n.url)
    return true
  } catch (e) { toast((e as Error).message || "Couldn't send. Try again", 'error'); return false }
}

// MARK: Hearts and zaps

export const heartCount = (s: Chats, m: Message) => s.hearts[reactionKey(m)]?.length ?? 0
export const hasHeart = (s: Chats, m: Message) => !!s.hearts[reactionKey(m)]?.includes(s.owner)
export const zapSats = (s: Chats, m: Message) => Object.values(s.zaps).filter(z => z.target === reactionKey(m)).reduce((n, z) => n + z.sats, 0)
export const hasZapped = (s: Chats, m: Message) => Object.values(s.zaps).some(z => z.target === reactionKey(m) && z.sender === s.owner)

/** Hearts a note, or takes the heart back. Shown at once; undone if nobody could be reached. */
export async function toggleHeart(m: Message): Promise<boolean> {
  const s = useChats.getState()
  const owner = s.owner
  const was = hasHeart(s, m)
  const set = (on: boolean) => useChats.getState().owner === owner && useChats.setState(st => {
    const list = new Set(st.hearts[reactionKey(m)] ?? [])
    if (on) list.add(st.owner); else list.delete(st.owner)
    return { hearts: { ...st.hearts, [reactionKey(m)]: [...list] } }
  })
  set(!was)
  let ok: boolean
  if (m.via === 'marmot') {
    const mine = s.marmotHearts[m.id]
    ok = was ? !!mine && await marmot.unreact(mine, m) : !!await marmot.react(m, '❤️')
    if (ok) void syncMarmot()
  } else ok = await sendReaction(m, was ? '-' : '❤️').catch(() => false)
  if (!ok) set(was)
  if (useChats.getState().owner === owner) persist()
  return ok
}

/** Pays the note's sender from the connected wallet, then tells the room. Returns false when it
 *  was paid but the chat couldn't be told. */
export async function zapNote(m: Message, sats: number): Promise<boolean> {
  const payer = me()
  const wallet = getWallet(payer)
  if (!wallet) throw new Error('Connect a wallet in Settings to zap in chats')
  const lightning = (await fetchProfile(m.sender))?.lightning
  if (!lightning) throw new Error("They haven't set up a lightning address")
  const invoice = await plainInvoice(lightning, sats)
  await payWithWallet(payer, wallet, invoice)
  // Paid. The room is told, and the zap shown, only as the person who paid.
  const zap = await sendZapNote(m, sats, invoice, payer).catch(() => null)
  if (useChats.getState().owner !== payer) return !!zap
  const shown = zap ?? { id: 'local-' + invoice.slice(-16), sender: payer, target: reactionKey(m), sats }
  useChats.setState(st => ({ zaps: { ...st.zaps, [shown.id]: shown } }))
  persist()
  return !!zap
}

// Accounts signed in without "Stay signed in" whose tab has since closed: what this browser kept for
// them goes too, once no tab is using them.
void forgetClosedTabAccounts(forgetAccount)
