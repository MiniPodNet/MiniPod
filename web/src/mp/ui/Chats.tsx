// Speak → Chats. Voice notes for one person or a small group, end-to-end encrypted
// (NIP-17). The list, the welcome, one conversation as speech bubbles, and the hold-to-talk bar.
// Mirrors iOS MPPrivateView.swift and Android MPPrivate.kt.
import { useEffect, useMemo, useRef, useState } from 'react'
import { Bell, ChevronLeft, ChevronRight, Heart, Link2, Lock, Mic, Pause, Play, Plus, Reply, Search, Send, Square, Trash2, Users, X, Zap } from 'lucide-react'
import { getWallet, WalletPending } from '../core/zap'
import { age, clock, now, npubOf, pubkeyFrom, shortNpub } from '../core/nostr'
import { INVITE_PREFIX } from '../core/marmot'
import { GROUP_FULL, MAX_PARTICIPANTS, type Message } from '../core/private'
import { feedPlayer, sidePlayer, usePlayer } from '../core/player'
import { haptic, openSheet, toast, useApp } from '../state/app'
import { me, useAuth } from '../state/auth'
import {
  addMembers, catchUpCount, clipTitle, closeChat, conversations, createGroup, deleteOwnClip, doneWithJoin, dropWaitingNote, joinRequests, firstName, friendsClips, groups, acceptPerson, joinedFromLinks, hasHeart, hasZapped, heartCount, isGroupInvite, isNotice, isOnlyMe, isRequest, isUnheard, joinGroup, leaveGroup, openChat, openNotes, playNote, refreshChats,
  renameGroup, sendToOpen, sendWaitingNote, shareEarlier, startCatchUp, toggleHeart, toggleMuteGroup, useChats, zapNote, zapSats,
  type Conversation, type Group,
} from '../state/chats'
import { playFriendClip } from '../state/feed'
import { useFriends } from '../state/friends'
import { nameOf, profileOf, searchPeople, usePeople, usePerson, want, type Profile } from '../state/people'
import { useSocial } from '../state/social'
import { blocked } from '../state/lists'
import { Avatar, cx, ICONS, Spinner, Switch, type Action } from './kit'
import { Bars, useRecorder } from './mic'
import { Sheet } from './Sheet'
import { needsHomeScreen, PUSH_TEXT, pushSupported, turnOnPush, usePush } from '../core/push'
import { load, save } from '../core/storage'
import { groupMessage, noteMessage, ShareMeButton, shareText, ShareReady } from './LinkInvite'
import { groupInvites, groupLink, makeNoteLink, NOTE_DAYS, stopGroupInvites, stopInvite, waitingNoteLinks, type Made } from '../core/invite'
import { addFriends } from '../state/friends'

/** Someone with no profile name: a plain label, with the key's last 4 characters so two unknown people can be told apart. */
export const chatName = (name: string, pubkey: string) => name === shortNpub(pubkey) ? `New person …${npubOf(pubkey).slice(-4)}` : name

const inviterName = (name: string, pubkey: string) => name === shortNpub(pubkey) ? chatName(name, pubkey) : name.split(' ')[0]

export function GroupIcon({ size = 44 }: { size?: number }) {
  return <span className="groupicon" aria-hidden="true" style={{ width: size, height: size }}><Users size={size * 0.45} strokeWidth={2.2} /></span>
}

function Face({ pubkey, size = 44 }: { pubkey: string; size?: number }) {
  const p = usePerson(pubkey)
  return <Avatar name={p.name} src={p.avatar} size={size} round />
}

// MARK: The page

export function ChatsPage() {
  const signedIn = !!useAuth(s => s.pubkey)
  const open = useChats(s => s.open)
  useEffect(() => { if (signedIn) void refreshChats() }, [signedIn])
  if (!signedIn) return (
    <div className="col stack center" style={{ padding: '40px 24px', gap: 14, alignItems: 'center' }}>
      <Lock size={32} style={{ color: 'var(--icon)' }} />
      <div style={{ fontWeight: 600 }}>Sign in to send private voice notes</div>
      <button type="button" className="btn main press" onClick={() => openSheet({ type: 'signIn' })}>Sign in</button>
    </div>
  )
  return open ? <ConversationView key={open.kind + open.id} /> : <ChatsList />
}

function ChatsList() {
  const s = useChats()
  const follows = useSocial(x => x.following)
  useFriends(x => x.friends)
  const clips = friendsClips(s).filter(m => isUnheard(m, s))
  const all = conversations(s)
  const chats = all.filter(c => !isRequest(c, s, follows))
  const requests = all.filter(c => isRequest(c, s, follows))
  const gs = groups(s).filter(g => !isGroupInvite(g, s, follows))
  const invites = groups(s).filter(g => isGroupInvite(g, s, follows))
  const joins = joinRequests(s)
  const joined = joinedFromLinks(s)
  const [, redraw] = useState(0)
  const noteLinks = waitingNoteLinks(s.owner)
  // People whose group you're in since asking: the "Asked to join" line goes.
  const inGroups = new Set(Object.values(s.asked).filter(a => groups(s).some(g => g.members.includes(a.from) && (g.messages[0]?.createdAt ?? 0) >= a.at)).map(a => a.from))
  type Row = { at: number; key: string; chat?: Conversation; group?: Group }
  const rows: Row[] = [
    ...chats.map(c => ({ at: c.messages[0].createdAt, key: 'p' + c.peer, chat: c })),
    ...gs.map(g => ({ at: g.messages[0]?.createdAt ?? s.localGroups[g.id]?.updatedAt ?? 0, key: 'g' + g.id, group: g })),
  ].sort((a, b) => b.at - a.at)
  useEffect(() => { want(all.map(c => c.peer)) }, [all.length]) // eslint-disable-line react-hooks/exhaustive-deps

  const empty = !clips.length && !rows.length && !requests.length && !invites.length && !joins.length && !joined.length && !noteLinks.length
  const fresh = catchUpCount(s, follows)
  return (
    <div className="col stack" style={{ padding: '6px 16px 130px', gap: 10, minHeight: '100%' }}>
      <TurnOnRow />
      {empty ? <Welcome loading={s.loading && !s.loaded} failed={s.failed && !s.loaded} /> : <>
        {fresh > 0 && (
          // Plays your new private notes, then group notes, one after another.
          <button type="button" className="press catchup" title="Plays your new private and group notes one after another" onClick={() => startCatchUp(follows)}>
            <Play size={14} fill="currentColor" strokeWidth={0} /> Play new notes · {fresh}
          </button>
        )}
        <div className="row dim" style={{ gap: 6, fontSize: 12.5, justifyContent: 'space-between', padding: '2px 0 4px' }}>
          <span className="row" style={{ gap: 6 }}><Lock size={12} /> Only the people in a chat can hear it.</span>
          <NewGroupButton />
        </div>
        {clips.length > 0 && <FriendsClipsRow first={clips[clips.length - 1]} count={clips.length} />}
        {requests.length > 0 && (
          <button type="button" className="chatrow press" onClick={() => openSheet({ type: 'chatRequests' })}>
            <span className="groupicon" style={{ width: 44, height: 44 }}><Mic size={20} /></span>
            <span className="grow stack" style={{ gap: 2, textAlign: 'left' }}><b>Requests</b><span className="dim one" style={{ fontSize: 13.5 }}>{requests.length === 1 ? '1 new person sent you a note' : `${requests.length} new people sent you notes`}</span></span>
          </button>
        )}
        {joins.map(j => <JoinCard key={'j' + j.m.id} m={j.m} g={j.group} />)}
        {joined.map(m => <JoinedCard key={'n' + m.id} m={m} />)}
        {noteLinks.map(l => <NoteLinkRow key={'l' + l.id} link={l} onStop={() => { stopInvite(s.owner, l.id); redraw(n => n + 1); toast('Link switched off', 'success') }} />)}
        {invites.map(g => <InviteCard key={'i' + g.id} g={g} />)}
        {Object.entries(s.asked).filter(([, a]) => !inGroups.has(a.from) && now() - a.at < 7 * 86400).map(([id, a]) => (
          <div key={'a' + id} className="chatrow"><GroupIcon /><span className="grow stack" style={{ gap: 2, minWidth: 0 }}><b className="one">{a.name}</b><span className="dim one" style={{ fontSize: 13.5 }}>Asked to join · {firstName(a.from)} will add you</span></span></div>
        ))}
        {rows.map(r => r.chat ? <ChatRow key={r.key} c={r.chat} /> : <GroupRow key={r.key} g={r.group!} />)}
      </>}
      <ListMic />
    </div>
  )
}

/** While notifications are off: without them, a note is only found by opening MiniPod. */
function TurnOnRow() {
  const on = usePush(x => x.on)
  const [hidden, setHidden] = useState(() => load('mp2.push.rowHidden', false))
  const [asking, setAsking] = useState(false)
  const [busy, setBusy] = useState(false)
  if (on || hidden || !(pushSupported() || needsHomeScreen())) return null
  const hide = () => { save('mp2.push.rowHidden', true); setHidden(true) }
  const turnOn = async () => { setBusy(true); const problem = await turnOnPush(); setBusy(false); if (problem) toast(problem, 'error') }
  return (
    <div className="chatrow" style={{ flexWrap: 'wrap' }}>
      <button type="button" className="row grow press" style={{ gap: 12, textAlign: 'left', minWidth: 0 }} aria-expanded={asking} onClick={() => setAsking(!asking)}>
        <span className="groupicon" style={{ width: 44, height: 44 }}><Bell size={19} /></span>
        <span className="grow stack" style={{ gap: 2, minWidth: 0 }}><b>Turn on notifications</b><span className="dim" style={{ fontSize: 13.5 }}>Know when a voice note arrives</span></span>
      </button>
      <button type="button" className="press" style={{ width: 40, height: 40, display: 'grid', placeItems: 'center' }} aria-label="Dismiss" onClick={hide}><X size={16} /></button>
      {asking && <div className="stack" style={{ width: '100%', gap: 10 }}>
        <p className="dim" style={{ fontSize: 13.5 }}>{PUSH_TEXT.footnote} You can change this in Settings.</p>
        <button type="button" className="btn main press" disabled={busy} onClick={() => void turnOn()}>{busy ? <Spinner /> : 'Turn on'}</button>
      </div>}
    </div>
  )
}

/** The small mic under the chats: hold and talk, then choose who gets it in "Send to". */
function ListMic() {
  const rec = useRecorder()
  useEffect(() => {
    if (!rec.clip || rec.recording) return
    const clip = rec.clip
    rec.setClip(null)
    dropWaitingNote()
    useChats.setState({ waitingNote: { blob: clip.blob, duration: clip.duration, url: clip.url } })
    openSheet({ type: 'sendTo' })
  }, [rec.clip, rec.recording]) // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <div className="stack" style={{ position: 'sticky', bottom: 'calc(96px + var(--safe-b))', marginTop: 'auto', paddingTop: 16, alignItems: 'center', gap: 6 }}>
      {rec.error && <p role="alert" className="center" style={{ color: 'var(--danger)', fontSize: 13.5 }}>{rec.error}</p>}
      {/* One and the same button before and during recording: a new one wouldn't know it's being held,
          so letting go would leave the microphone on. */}
      <div style={{ width: rec.recording ? '100%' : undefined }}><HoldPill rec={rec} small /></div>
      {!rec.recording && <span className="dim" style={{ fontSize: 13 }}>Hold to talk</span>}
    </div>
  )
}

/** Choose who gets the note recorded on the list of chats. */
export function SendToSheet() {
  const s = useChats()
  const close = useApp(x => x.close)
  const follows = useSocial(x => x.following)
  const note = s.waitingNote
  const view = usePlayer(sidePlayer)
  const [choice, setChoice] = useState<{ kind: 'person' | 'group'; id: string } | null>(null)
  const [busy, setBusy] = useState(false)
  const [link, setLink] = useState<Made | null>(null)
  const [making, setMaking] = useState(false)
  type Row = { at: number; kind: 'person' | 'group'; id: string; name: string }
  const rows: Row[] = [
    ...conversations(s).filter(c => !isRequest(c, s, follows)).map(c => ({ at: c.messages[0].createdAt, kind: 'person' as const, id: c.peer, name: chatName(nameOf(c.peer), c.peer) })),
    ...groups(s).filter(g => !isGroupInvite(g, s, follows)).map(g => ({ at: g.messages[0]?.createdAt ?? s.localGroups[g.id]?.updatedAt ?? 0, kind: 'group' as const, id: g.id, name: g.name })),
  ].sort((a, b) => b.at - a.at).slice(0, 30)
  // Friends and people you follow that you have no chat with yet, by name.
  const friends = useFriends(x => x.friends)
  const chatted = new Set(conversations(s).filter(c => !isRequest(c, s, follows)).map(c => c.peer))
  const people: Row[] = [...new Set([...follows, ...friends])].filter(p => p !== s.owner && !chatted.has(p) && !blocked.has(p))
    .map(p => ({ at: 0, kind: 'person' as const, id: p, name: chatName(nameOf(p), p) })).sort((a, b) => a.name.localeCompare(b.name))
  usePeople([...rows, ...people].filter(r => r.kind === 'person').map(r => r.id).sort())
  useEffect(() => { want([...rows, ...people].filter(r => r.kind === 'person').slice(0, 300).map(r => r.id)) }, [rows.length, people.length]) // eslint-disable-line react-hooks/exhaustive-deps
  if (!note) return <Sheet auto title="Send to"><p className="dim center">Nothing to send.</p></Sheet>
  const playing = view.key === note.url && view.state === 'playing'
  // A link made but not sent to anyone is taken back.
  const cancel = () => { if (view.key === note.url) sidePlayer.stop(); if (link) stopInvite(s.owner, link.id); dropWaitingNote(); close() }
  const send = async () => {
    if (!choice) return
    setBusy(true)
    if (view.key === note.url) sidePlayer.stop()
    const ok = await sendWaitingNote(choice.kind, choice.id)
    setBusy(false)
    if (ok) { close(); toast('Sent', 'success') }
  }
  const pickOther = (group: boolean) => { close(); openSheet({ type: 'pickPeople', group }) }
  // Someone not on MiniPod: the note goes up scrambled, and the link carries the key to it.
  const makeLink = async () => {
    setMaking(true)
    if (view.key === note.url) sidePlayer.stop()
    try { setLink(await makeNoteLink(s.owner, { blob: note.blob, duration: note.duration })) }
    catch (e) { toast((e as Error).message || "Couldn't make the link. Try again", 'error') } finally { setMaking(false) }
  }
  const linkShared = () => { dropWaitingNote(); close() }
  const row = (r: Row) => {
    const on = choice?.kind === r.kind && choice.id === r.id
    return (
      <button key={r.kind + r.id} type="button" className="chatrow press" aria-pressed={on} onClick={() => setChoice({ kind: r.kind, id: r.id })}>
        {r.kind === 'group' ? <GroupIcon /> : <Face pubkey={r.id} />}
        <b className="grow one" style={{ textAlign: 'left' }}>{r.name}</b>
        <span className={cx('checkcircle', on && 'on')} aria-hidden="true" />
      </button>
    )
  }
  return (
    <Sheet title="Send to" cancel="Cancel" onCancel={cancel} done={busy ? 'Sending…' : 'Send'} locked={busy}>
      <div className="stack" style={{ gap: 8, padding: '4px 2px 30px' }}>
        <div className="talkpill glass" style={{ marginBottom: 6 }}>
          <button type="button" className="circle press" aria-label={playing ? 'Pause' : 'Play'} onClick={() => (view.key === note.url ? sidePlayer.toggle() : sidePlayer.load(note.url, note.url))}>
            {playing ? <Pause size={17} fill="currentColor" strokeWidth={0} /> : <Play size={17} fill="currentColor" strokeWidth={0} />}
          </button>
          <span className="grow num" style={{ fontWeight: 600 }}>{clock(note.duration)}</span>
          <button type="button" className="sendbtn press" aria-label="Send" disabled={!choice || busy} onClick={() => void send()}>{busy ? <Spinner /> : <Send size={18} />}</button>
        </div>
        {rows.map(row)}
        <button type="button" className="chatrow press" onClick={() => pickOther(false)}><span className="groupicon" style={{ width: 44, height: 44 }}><Search size={19} /></span><b className="grow" style={{ textAlign: 'left' }}>Someone else</b></button>
        <button type="button" className="chatrow press" onClick={() => pickOther(true)}><GroupIcon /><b className="grow" style={{ textAlign: 'left' }}>New group</b></button>
        {link ? <ShareReady text={noteMessage(link.url)} onDone={linkShared} />
          : <button type="button" className="chatrow press" disabled={making || busy} onClick={() => void makeLink()}><span className="groupicon" style={{ width: 44, height: 44 }}>{making ? <Spinner /> : <Link2 size={19} />}</span>
            <span className="grow stack" style={{ gap: 2, textAlign: 'left' }}><b>Not on MiniPod? Send a link</b><span className="dim" style={{ fontSize: 13 }}>{making ? 'Making a private link…' : 'They join, hear this note and reply'}</span></span></button>}
        {people.length > 0 && <b className="dim" style={{ fontSize: 14, padding: '10px 6px 0' }}>People you follow</b>}
        {people.map(row)}
      </div>
    </Sheet>
  )
}

/** "New clip from Amina · Plays in Follow": above the chats until it's been heard. */
function FriendsClipsRow({ first, count }: { first: Message; count: number }) {
  const p = usePerson(first.sender)
  return (
    <button type="button" className="chatrow clipsrow press" onClick={() => { useApp.getState().setTab('listen'); playFriendClip(first.id) }}>
      <Avatar name={p.name} src={p.avatar} size={44} round />
      <span className="grow stack" style={{ gap: 2, textAlign: 'left', minWidth: 0 }}>
        <b className="one">{count === 1 ? `New clip from ${firstName(first.sender)}` : `${count} new clips from friends`}</b>
        <span className="dim one" style={{ fontSize: 13.5 }}>Plays in Follow</span>
      </span>
      <Play size={20} fill="var(--signal)" strokeWidth={0} aria-hidden="true" />
    </button>
  )
}

/** "No chats" only once the inbox was really read. */
function Welcome({ loading, failed }: { loading: boolean; failed: boolean }) {
  if (loading) return <div className="stack center dim" role="status" style={{ padding: 40, gap: 12, alignItems: 'center', fontSize: 14.5 }}><Spinner />Checking for your chats…</div>
  if (failed) return <div className="stack center dim" style={{ padding: 40, gap: 14, alignItems: 'center', fontSize: 14.5 }}>
    {useAuth.getState().login?.type === 'nsec' ? "Couldn't check your chats." : "Couldn't open your chats. Your signer may need you to allow MiniPod to read private notes."}<button type="button" className="btn glass press" style={{ width: 'auto', padding: '0 22px' }} onClick={() => void refreshChats(true)}>Try again</button>
  </div>
  const steps = ['Start a chat with one person or a group.', 'Hold the button and talk. Let go to send.', "Notes from people you don't follow wait in Requests."]
  return (
    <div className="stack center" style={{ alignItems: 'center', gap: 10, padding: '28px 8px 8px' }}>
      <span className="groupicon" aria-hidden="true" style={{ width: 86, height: 86 }}><Lock size={34} /></span>
      <h2 style={{ fontSize: 22, fontWeight: 700, marginTop: 6 }}>Your chats</h2>
      <p className="dim" style={{ fontSize: 14.5, maxWidth: 320 }}>Voice notes for one person or a small group. Only they can hear them.</p>
      <ol className="stack" style={{ gap: 10, marginTop: 10, textAlign: 'left', listStyle: 'none', padding: 0 }}>
        {steps.map((t, i) => <li key={i} className="row" style={{ gap: 10 }}><span className="stepnum">{i + 1}</span><span style={{ fontSize: 15 }}>{t}</span></li>)}
      </ol>
      <NewGroupButton big />
      <div style={{ marginTop: 4 }}><ShareMeButton /></div>
    </div>
  )
}

/** Starts a group with just a name: no note to record first, people can come later. */
function NewGroupButton({ big }: { big?: boolean }) {
  return (
    <button type="button" className={cx('newgroup press', big && 'big')} onClick={() => { dropWaitingNote(); openSheet({ type: 'pickPeople', group: true }) }}>
      <Users size={big ? 17 : 14} aria-hidden="true" /> New group
    </button>
  )
}

function ChatRow({ c }: { c: Conversation }) {
  const s = useChats()
  const p = usePerson(c.peer)
  const unheard = c.messages.some(m => isUnheard(m, s))
  const last = c.messages[0]
  return (
    <button type="button" className="chatrow press" onClick={() => openChat('person', c.peer)}>
      <Avatar name={p.name} src={p.avatar} size={44} round />
      <span className="grow stack" style={{ gap: 2, textAlign: 'left', minWidth: 0 }}>
        <b className="one">{chatName(p.name, c.peer)}</b>
        <span className="dim one" style={{ fontSize: 13.5 }}>{summary(last)}</span>
      </span>
      <span className="stack" style={{ alignItems: 'flex-end', gap: 4 }}><span className="dim" style={{ fontSize: 12.5 }}>{age(last.createdAt)}</span>{unheard && <span className="dot inline" aria-label="New" />}</span>
    </button>
  )
}

/** Someone you don't follow added you to a group: Join, Look inside first, or Leave. */
function InviteCard({ g }: { g: Group }) {
  const creator = usePerson(g.creator)
  return (
    <div className="stack" style={{ gap: 10, padding: 12, borderRadius: 16, border: '1px solid var(--rim)' }}>
      <div className="row" style={{ gap: 12 }}>
        <GroupIcon />
        <span className="grow stack" style={{ gap: 2, minWidth: 0 }}>
          <b className="one">{g.name || 'Group'}</b>
          <span className="dim one" style={{ fontSize: 13.5 }}>{inviterName(creator.name, g.creator)} added you{g.messages[0]?.id.startsWith(INVITE_PREFIX) ? '' : ` · ${g.members.length} people`}</span>
        </span>
      </div>
      <InviteButtons g={g} look />
    </div>
  )
}

/** "Sam wants to join Book club": from a link you made. Only you can add them. */
function JoinCard({ m, g }: { m: Message; g: Group }) {
  const person = usePerson(m.sender)
  const pill = { height: 34, padding: '0 16px', borderRadius: 17, fontSize: 14, fontWeight: 600 } as const
  const add = () => { doneWithJoin(m.id); addPeople(g, [m.sender], () => {}) }
  return (
    <div className="stack" style={{ gap: 10, padding: 12, borderRadius: 16, border: '1px solid var(--rim)' }}>
      <div className="row" style={{ gap: 12 }}>
        <Avatar name={person.name} src={person.avatar} size={44} />
        <span className="grow stack" style={{ gap: 2, minWidth: 0 }}>
          <b className="one">{chatName(person.name, m.sender)}</b>
          <span className="dim one" style={{ fontSize: 13.5 }}>Wants to join {g.name || 'your group'} · from your link</span>
        </span>
      </div>
      <div className="row" style={{ gap: 8 }}>
        <button type="button" className="press" style={{ ...pill, background: 'var(--signal)', color: 'var(--on-signal, #fff)' }} onClick={add}>Add</button>
        <button type="button" className="press glass" style={pill} onClick={() => doneWithJoin(m.id)}>Not now</button>
      </div>
    </div>
  )
}

/** "Amina joined from your link": the quickest moment to say hello or make them a friend. */
function JoinedCard({ m }: { m: Message }) {
  const person = usePerson(m.sender)
  const friends = useFriends(x => x.friends)
  const pill = { height: 34, padding: '0 16px', borderRadius: 17, fontSize: 14, fontWeight: 600 } as const
  const hello = () => { doneWithJoin(m.id); acceptPerson(m.sender); openChat('person', m.sender) }
  const friend = () => addFriends([m.sender]).then(() => { acceptPerson(m.sender); toast('Added to Friends', 'success') }, e => toast((e as Error).message, 'error'))
  return (
    <div className="stack" style={{ gap: 10, padding: 12, borderRadius: 16, border: '1px solid var(--rim)' }}>
      <div className="row" style={{ gap: 12 }}>
        <Avatar name={person.name} src={person.avatar} size={44} />
        <span className="grow stack" style={{ gap: 2, minWidth: 0 }}><b className="one">{chatName(person.name, m.sender)}</b><span className="dim one" style={{ fontSize: 13.5 }}>Joined from your link</span></span>
        <button type="button" className="press" aria-label="Dismiss" onClick={() => doneWithJoin(m.id)}><X size={18} className="dim" /></button>
      </div>
      <div className="row" style={{ gap: 8 }}>
        <button type="button" className="press" style={{ ...pill, background: 'var(--signal)', color: 'var(--on-signal, #fff)' }} onClick={hello}>Say hello</button>
        {!friends.includes(m.sender) && <button type="button" className="press glass" style={pill} onClick={() => void friend()}>Add to Friends</button>}
      </div>
    </div>
  )
}

/** A voice note sent as a link that nobody has answered yet. */
function NoteLinkRow({ link, onStop }: { link: Made; onStop: () => void }) {
  const days = Math.max(1, Math.ceil(NOTE_DAYS - (now() - link.createdAt) / 86400))
  return (
    <div className="chatrow">
      <span className="groupicon" style={{ width: 44, height: 44 }}><Link2 size={19} /></span>
      <span className="grow stack" style={{ gap: 2, minWidth: 0 }}><b className="one">Voice note link · {clock(link.note?.duration ?? 0)}</b><span className="dim one" style={{ fontSize: 13.5 }}>No reply yet · ends in {days} day{days === 1 ? '' : 's'}</span></span>
      <button type="button" className="press textlink" style={{ fontSize: 13.5, padding: 8 }} onClick={() => openSheet({ type: 'actions', title: 'Voice note link', message: 'Anyone with it can listen until they reply.', actions: [
        { label: 'Share again', run: () => void shareText(noteMessage(link.url)) }, { label: 'Switch off', destructive: true, run: onStop },
      ] })}>Manage</button>
    </div>
  )
}

function InviteButtons({ g, look = false }: { g: Group; look?: boolean }) {
  const pill = { height: 34, padding: '0 16px', borderRadius: 17, fontSize: 14, fontWeight: 600 } as const
  return (
    <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
      <button type="button" className="press" style={{ ...pill, background: 'var(--signal)', color: 'var(--on-signal, #fff)' }} onClick={() => joinGroup(g.id)}>Join</button>
      {/* See who's in it and play its notes first. Nobody is told you looked. */}
      {look && <button type="button" className="press glass" style={pill} onClick={() => openChat('group', g.id)}>Look inside</button>}
      <button type="button" className="press glass" style={pill} onClick={() => leaveGroup(g.id)}>Leave</button>
    </div>
  )
}

function GroupRow({ g }: { g: Group }) {
  const s = useChats()
  const unheard = !s.mutedGroups.has(g.id) && g.messages.some(m => isUnheard(m, s))
  const last = g.messages.find(m => !isNotice(m))
  return (
    <button type="button" className="chatrow press" onClick={() => openChat('group', g.id)}>
      <GroupIcon />
      <span className="grow stack" style={{ gap: 2, textAlign: 'left', minWidth: 0 }}>
        <b className="one">{g.name || 'Group'}</b>
        <span className="dim one" style={{ fontSize: 13.5 }}>{g.members.length === 1 ? 'Only you' : `${g.members.length} people`}{last ? ' · ' + summary(last) : ''}</span>
      </span>
      <span className="stack" style={{ alignItems: 'flex-end', gap: 4 }}>{last && <span className="dim" style={{ fontSize: 12.5 }}>{age(last.createdAt)}</span>}{unheard && <span className="dot inline" aria-label="New" />}</span>
    </button>
  )
}

function summary(m: Message) {
  const who = m.sender === me() ? 'You' : nameOf(m.sender).split(' ')[0]
  if (isNotice(m)) return `${who} shared earlier notes`
  if (m.clipId) return `${who}: ${m.title ?? 'clip for friends'}`
  if (m.file) return `${who}: voice note${m.file.duration ? ' · ' + clock(m.file.duration) : ''}`
  return `${who}: ${m.text ?? ''}`
}

// MARK: One conversation

function ConversationView() {
  const s = useChats()
  const open = s.open!
  const group = open.kind === 'group' ? groups(s).find(g => g.id === open.id) : undefined
  const notes = useMemo(() => openNotes(s), [s.messages, s.localGroups, open.id]) // eslint-disable-line react-hooks/exhaustive-deps
  const person = usePerson(open.kind === 'person' ? open.id : '')
  const follows = useSocial(x => x.following)
  const invite = group && isGroupInvite(group, s, follows) ? group : undefined
  const inviter = usePerson(invite?.creator ?? '')
  const list = useRef<HTMLDivElement>(null)
  useEffect(() => { list.current?.scrollTo({ top: list.current.scrollHeight }) }, [notes.length])
  useEffect(() => { useApp.getState().set({ barHidden: true }); return () => useApp.getState().set({ barHidden: false }) }, [])

  return (
    <div className="convo">
      <div className="convobar col">
        <button type="button" className="row press" style={{ gap: 2, color: 'var(--signal)', fontWeight: 600, minHeight: 44 }} onClick={closeChat}><ChevronLeft size={22} /> Back to chats</button>
        {/* A group's name opens its people and settings. */}
        <button type="button" className="row press" style={{ gap: 10, marginTop: 4, textAlign: 'left', width: '100%' }} disabled={!group || !!invite}
          aria-label={group ? `${group.name || 'Group'}, people and settings` : undefined} onClick={() => group && openSheet({ type: 'groupInfo', id: group.id })}>
          {group ? <GroupIcon size={40} /> : <Avatar name={person.name} src={person.avatar} size={40} round />}
          <div className="grow" style={{ minWidth: 0 }}>
            <div className="one" style={{ fontWeight: 700, fontSize: 17 }}>{group ? group.name || 'Group' : chatName(person.name, open.id)}</div>
            <div className="dim row" style={{ gap: 5, fontSize: 12.5 }}><Lock size={11} /> {group ? `${group.members.length === 1 ? 'Only you' : `${group.members.length} people`} · ${group.members.length === 1 ? 'nobody else yet' : 'only they can hear this'}` : 'Only you two can hear this'}</div>
          </div>
          {group && !invite && <ChevronRight size={18} className="dim" />}
        </button>
      </div>
      {invite && (
        <div className="row" style={{ gap: 10, padding: '10px 14px', background: 'color-mix(in srgb, var(--signal) 8%, transparent)', borderBottom: '1px solid var(--rim)', flexWrap: 'wrap' }}>
          <span className="grow stack" style={{ gap: 2, minWidth: 180 }}>
            <b style={{ fontSize: 14.5 }}>{inviterName(inviter.name, invite.creator)} added you</b>
            <span className="dim" style={{ fontSize: 12.5 }}>You haven't joined yet. Nobody is told you looked.</span>
          </span>
          <InviteButtons g={invite} />
        </div>
      )}
      <div ref={list} className="convolist col">
        {!notes.length && <div className="center stack" style={{ padding: '50px 20px', gap: 6 }}>
          {group && group.members.length < 2
            ? <><b style={{ fontSize: 17 }}>Nobody here yet</b><span className="dim" style={{ fontSize: 14 }}>Tap the group's name to add people or invite them by link.</span></>
            : <><b style={{ fontSize: 17 }}>No notes yet</b><span className="dim" style={{ fontSize: 14 }}>{group ? 'Hold the button below. Everyone in the group hears it.' : 'Hold the button below and say hello.'}</span></>}
        </div>}
        {notes.map(m => isNotice(m) ? <NoticeLine key={m.id} m={m} /> : <NoteBubble key={m.id} m={m} showName={!!group} />)}
      </div>
      <TalkBar />
    </div>
  )
}

/** "Amina shared 12 earlier notes": the notice sent when people were added. */
function NoticeLine({ m }: { m: Message }) {
  const who = m.sender === me() ? 'You' : firstName(m.sender)
  const n = m.sharedNotes ?? 0
  return <div className="dim center" style={{ fontSize: 12.5, padding: '6px 0' }}>{who} shared {n === 1 ? 'an earlier note' : `${n} earlier notes`}</div>
}

function NoteBubble({ m, showName }: { m: Message; showName: boolean }) {
  const mine = m.sender === me()
  const view = usePlayer(sidePlayer)
  const current = view.key === m.id
  const playing = current && (view.state === 'playing' || view.state === 'loading')
  const [busy, setBusy] = useState(false)
  const progress = current && view.duration ? view.time / view.duration : 0
  const play = async () => {
    if (current) return sidePlayer.toggle()
    if (!m.file) return
    setBusy(true)
    try { await playNote(m) } catch (e) { toast((e as Error).message, 'error') } finally { setBusy(false) }
  }
  const fresh = isUnheard(m, useChats.getState())
  const about = useChats(s => clipTitle(m, s))
  return (
    <div className={cx('note', mine && 'mine')}>
      {(m.sharedFrom || (showName && !mine)) && <div className="dim" style={{ fontSize: 12, margin: '0 0 3px 12px' }}>{m.sharedFrom ? `${nameOf(m.sharedFrom)} · shared by ${mine ? 'you' : nameOf(m.sender).split(' ')[0]}` : nameOf(m.sender)}</div>}
      {about && <div className="row" style={{ gap: 4, fontSize: 12.5, color: 'var(--signal)', margin: '0 8px 3px', maxWidth: '100%' }}><Reply size={13} style={{ flex: 'none' }} /><span className="one" dir="auto">About “{about}”</span></div>}
      <div className="notebubble" style={{ ['--p' as string]: progress }} onDoubleClick={() => void heart(m)}>
        {m.file ? <>
          <button type="button" className={cx('noteplay press', playing && 'on')} aria-label={playing ? 'Pause' : 'Play voice note'} onClick={() => void play()}>
            {busy ? <Spinner /> : playing ? <Pause size={16} fill="currentColor" strokeWidth={0} /> : <Play size={16} fill="currentColor" strokeWidth={0} style={{ marginLeft: 2 }} />}
          </button>
          <span className="stack grow" style={{ gap: 3 }}>
            <span className="row" style={{ gap: 6, fontSize: 13 }}>
              <span className="num">{current ? clock(view.time) : clock(m.file.duration ?? 0)}</span>
              <span className="dim">· {age(m.createdAt)}</span>
              {fresh && <span className="dot inline" aria-label="New" />}
            </span>
            <span className="noteline"><i /></span>
          </span>
        </> : <span dir="auto" style={{ fontSize: 15 }}>{m.text} <span className="dim" style={{ fontSize: 12 }}>· {age(m.createdAt)}</span></span>}
      </div>
      {!m.fromInvite && <NoteReactions m={m} mine={mine} />}
    </div>
  )
}

/** Heart and Zap for a friend's clip in Follow: only the two of you hear of them. */
export function useFriendActions(id: string): Action[] {
  const s = useChats()
  const m = s.messages.find(x => x.id === id)
  if (!m) return []
  const remove: Action = { id: 'delete', icon: Trash2, label: 'Delete clip', run: () => askDelete(m, !isOnlyMe(m, s)) }
  if (isOnlyMe(m, s)) return [remove] // nobody else can heart or zap it
  const mine = m.sender === s.owner, sats = zapSats(s, m), liked = hasHeart(s, m), hearts = heartCount(s, m)
  return [
    // Your own clip went to each friend apart, so there's nobody to tell.
    { id: 'like', icon: ICONS.like, label: liked ? `Remove heart, ${hearts}` : `Heart, ${hearts}`, count: hearts, on: liked, fillOn: true, run: () => (mine ? toast('Hearts from your friends show here') : void heart(m)) },
    { id: 'zap', icon: ICONS.zap, label: `Zap, ${sats} sats`, count: sats, on: hasZapped(s, m), fillOn: true, run: () => (mine ? toast("You can't zap your own note") : askZap(m)) },
    ...(mine ? [remove] : []),
  ]
}

function askDelete(m: Message, shared: boolean) {
  openSheet({ type: 'actions', title: 'Delete this clip?', message: `It's removed from all your devices. ${shared ? 'Friends who already played it may still have it. ' : ''}This can't be undone.`, actions: [
    { label: 'Delete', destructive: true, run: () => { void deleteOwnClip(m).then(
      clean => toast(clean ? 'Clip deleted' : 'Clip deleted. A server may keep a scrambled copy', clean ? 'success' : undefined),
      () => toast("Couldn't delete it. Check your connection and try again", 'error')) } },
  ] })
}

/** Answers a friend's clip in your chat with them. */
export function replyToClip(id: string) {
  const m = useChats.getState().messages.find(x => x.id === id)
  if (!m || m.sender === me()) return
  feedPlayer.pause()
  useApp.setState({ expanded: null })
  useApp.getState().setTab('chats')
  openChat('person', m.sender)
  useChats.setState({ replyTo: m })
}

async function heart(m: Message) {
  if (!(await toggleHeart(m))) toast("The heart couldn't be sent", 'error')
}

/** Zap amounts for a note in a chat: paid from the connected wallet, told only to the chat. */
function askZap(m: Message) {
  const name = nameOf(m.sender)
  if (!getWallet()) {
    openSheet({ type: 'actions', title: `Zap ${name}`, message: 'Zaps in chats are paid from a connected wallet. Connect one in Settings.',
      actions: [{ label: 'Connect a wallet', run: () => openSheet({ type: 'settings' }) }] })
    return
  }
  openSheet({ type: 'actions', title: `Zap ${name}`, message: 'Paid straight to them from your wallet. Only this chat sees the zap.',
    actions: [21, 100, 500, 1000, 5000, 21000].map(sats => ({ label: `⚡ ${sats.toLocaleString()} sats`, run: () => {
      toast(`Zapping ${name}…`)
      zapNote(m, sats)
        .then(told => toast(told ? `⚡ Zapped ${name} ${sats.toLocaleString()} sats` : "Paid, but the chat couldn't be told. Only you can see this zap.", told ? 'success' : 'info'))
        .catch(e => toast(e instanceof WalletPending ? 'Sent to your wallet. It has not confirmed yet' : (e as Error).message || 'Zap failed', e instanceof WalletPending ? 'info' : 'error'))
    } })) })
}

/** The heart and zap under a note. Tap the heart (or double-click the note) to heart it; tap the
 *  bolt to zap. Zaps on your own notes only show their total. */
function NoteReactions({ m, mine }: { m: Message; mine: boolean }) {
  const s = useChats()
  const hearts = heartCount(s, m), liked = hasHeart(s, m), sats = zapSats(s, m), zapped = hasZapped(s, m)
  return (
    <div className="notereacts">
      <button type="button" className={cx('reactpill press', liked && 'on')} aria-label={liked ? `Remove heart, ${hearts}` : `Heart, ${hearts}`} onClick={() => void heart(m)}>
        <Heart size={13} fill={liked ? 'currentColor' : 'none'} strokeWidth={liked ? 0 : 2} />{hearts > 0 && <span className="num">{hearts}</span>}
      </button>
      {(!mine || sats > 0) && (
        <button type="button" className={cx('reactpill press', (zapped || (mine && sats > 0)) && 'on')} disabled={mine}
          aria-label={mine ? `Zapped ${sats} sats` : `Zap, ${sats} sats`} onClick={() => askZap(m)}>
          <Zap size={13} fill={zapped ? 'currentColor' : 'none'} strokeWidth={zapped ? 0 : 2} />{sats > 0 && <span className="num">{sats.toLocaleString()}</span>}
        </button>
      )}
    </div>
  )
}

/** Hold the mic to talk (or tap to start and stop), listen back, then send. */
function TalkBar() {
  const rec = useRecorder()
  const sending = useChats(s => s.sending)
  const replyTo = useChats(s => s.replyTo)
  const answering = replyTo && (
    <div className="row" style={{ gap: 8, fontSize: 13.5, padding: '0 6px 8px' }}>
      <Reply size={15} style={{ color: 'var(--signal)', flex: 'none' }} />
      <span className="one grow" dir="auto">Replying to {firstName(replyTo.sender)} · {replyTo.title ?? 'Clip for friends'}</span>
      <button type="button" className="press dim" style={{ width: 36, height: 36, display: 'grid', placeItems: 'center', flex: 'none' }} aria-label="Don't reply to this clip" onClick={() => useChats.setState({ replyTo: null })}><X size={16} /></button>
    </div>
  )
  const hasClip = !!rec.clip && !rec.recording
  const view = usePlayer(sidePlayer)
  const previewing = hasClip && view.key === rec.clip!.url && view.state === 'playing'
  const send = async () => {
    const clip = rec.clip
    if (!clip) return
    sidePlayer.pause()
    try { await sendToOpen(clip.blob, clip.duration); haptic(15); rec.reset() } catch (e) { toast((e as Error).message, 'error') }
  }
  if (sending) return <div className="talkbar col"><div className="talkpill main"><Spinner /> Sending privately…</div></div>
  if (hasClip) return (
    <div className="talkbar col">
      {answering}
      <div className="talkpill glass">
        <button type="button" className="circle press" aria-label="Delete" onClick={rec.reset}><Trash2 size={18} /></button>
        <button type="button" className="circle press" aria-label={previewing ? 'Pause' : 'Play'} onClick={() => (view.key === rec.clip!.url ? sidePlayer.toggle() : sidePlayer.load(rec.clip!.url, rec.clip!.url))}>
          {previewing ? <Pause size={17} fill="currentColor" strokeWidth={0} /> : <Play size={17} fill="currentColor" strokeWidth={0} />}
        </button>
        <span className="grow num" style={{ fontWeight: 600 }}>{clock(rec.clip!.duration)}</span>
        <button type="button" className="sendbtn press" aria-label="Send" onClick={() => void send()}><Send size={18} /></button>
      </div>
    </div>
  )
  return (
    <div className="talkbar col">
      {answering}
      {rec.error && <p role="alert" className="center" style={{ color: 'var(--danger)', fontSize: 13.5, marginBottom: 6 }}>{rec.error}</p>}
      <HoldPill rec={rec} />
    </div>
  )
}

function HoldPill({ rec, small }: { rec: ReturnType<typeof useRecorder>; small?: boolean }) {
  const pressed = useRef<{ at: number; started: boolean } | null>(null)
  return (
    <button
      type="button" className={cx('talkpill', rec.recording ? 'live' : small ? 'smallmic' : 'main')} aria-label={rec.recording ? 'Stop recording' : 'Hold to talk'}
      onPointerDown={e => {
        if (e.button) return
        e.currentTarget.setPointerCapture(e.pointerId)
        pressed.current = { at: Date.now(), started: !rec.recording }
        if (!rec.recording) { rec.setHolding(true); void rec.start() }
      }}
      onPointerUp={() => {
        const p = pressed.current
        pressed.current = null
        if (!p) return
        rec.setHolding(false)
        if (p.started) { if (Date.now() - p.at >= 500) { if (rec.recording) void rec.finish(); else rec.cancelWanted() } } else if (rec.recording) void rec.finish()
      }}
      // The browser took the press away (a call, a scroll, the screen locking): a recording this press
      // started is dropped and the mic let go. One already running from a tap carries on, as shown.
      onPointerCancel={() => { const p = pressed.current; pressed.current = null; rec.setHolding(false); if (p?.started) rec.reset() }}
      onContextMenu={e => e.preventDefault()}
      onClick={e => { if (e.detail === 0) { if (rec.recording) void rec.finish(); else void rec.start() } }}
    >
      {rec.recording ? <>
        <Square size={14} fill="currentColor" strokeWidth={0} />
        <span className="num" style={{ fontWeight: 700 }}>{clock(rec.seconds)}</span>
        <span className="grow" style={{ height: 22, overflow: 'hidden' }}><Bars rec={rec} /></span>
        <span style={{ fontSize: 13 }}>{rec.holding ? 'Let go to send' : 'Tap to stop'}</span>
      </> : small ? <Mic size={24} /> : <><Mic size={20} /> Hold to talk</>}
    </button>
  )
}

// MARK: Starting a chat

export function NewChatSheet() {
  const close = useApp(s => s.close)
  const pick = (group: boolean) => { close(); openSheet({ type: 'pickPeople', group }) }
  return (
    <Sheet auto title="Start a chat">
      <div className="center" style={{ padding: '10px 10px 14px', fontSize: 17, fontWeight: 600 }}>Start a chat</div>
      <div className="stack" style={{ gap: 8 }}>
        <button type="button" className="btn glass press" onClick={() => pick(false)}>With one person</button>
        <button type="button" className="btn glass press" onClick={() => pick(true)}>With a group</button>
        <button type="button" className="btn plain press" onClick={close}>Cancel</button>
      </div>
    </Sheet>
  )
}

export function PickPeopleSheet({ group, addTo }: { group: boolean; addTo?: string }) {
  const close = useApp(s => s.close)
  const existing = useChats(s => (addTo ? groups(s).find(g => g.id === addTo) : undefined))
  const taken = existing?.members.length ?? 1
  const following = useSocial(s => s.following)
  const [query, setQuery] = useState('')
  const [found, setFound] = useState<Profile[]>([])
  const [chosen, setChosen] = useState<string[]>([])
  const [name, setName] = useState('')
  const [searching, setSearching] = useState(false)
  useEffect(() => { want([...following].slice(0, 200)) }, [following])
  useEffect(() => {
    const q = query.trim()
    if (q.length < 2 || pubkeyFrom(q)) { setFound([]); return }
    const t = setTimeout(() => { setSearching(true); void searchPeople(q).then(setFound).finally(() => setSearching(false)) }, 350)
    return () => clearTimeout(t)
  }, [query])
  const pasted = pubkeyFrom(query.trim())
  const people = (pasted ? [pasted] : found.length ? found.map(p => p.pubkey) : [...following].filter(pk => !query || nameOf(pk).toLowerCase().includes(query.toLowerCase())).slice(0, 60))
    .filter(pk => pk !== me() && !existing?.members.includes(pk))
  const toggle = (pk: string) => {
    if (!group) { close(); if (useChats.getState().waitingNote) void sendWaitingNote('person', pk); else openChat('person', pk); return }
    if (chosen.includes(pk)) return setChosen(chosen.filter(x => x !== pk))
    if (chosen.length + taken >= MAX_PARTICIPANTS) return toast(GROUP_FULL)
    setChosen([...chosen, pk])
  }
  // Adding needs someone; a new group needs only a name: people can be added or invited by link later.
  const canStart = existing ? chosen.length > 0 : chosen.length > 0 || name.trim().length > 0
  const start = () => {
    if (!canStart) return
    if (existing) return addPeople(existing, chosen, close)
    const id = createGroup(name.trim() || chosen.map(pk => nameOf(pk).split(' ')[0]).slice(0, 3).join(', '), chosen)
    close()
    if (useChats.getState().waitingNote) void sendWaitingNote('group', id); else openChat('group', id)
  }
  return (
    <Sheet title={existing ? 'Add people' : group ? 'New group' : 'New chat'} cancel="Cancel">
      <div className="stack" style={{ gap: 12, padding: '4px 2px 30px' }}>
        {group && !existing && <div className="field"><input value={name} maxLength={60} placeholder="Group name" aria-label="Group name" onChange={e => setName(e.target.value)} /></div>}
        <div className="field"><input value={query} placeholder="Name, or paste a Nostr address" aria-label="Find people" autoCapitalize="none" autoCorrect="off" spellCheck={false} onChange={e => setQuery(e.target.value)} /></div>
        {group && (
          <div className="row" style={{ justifyContent: 'space-between', fontSize: 11, fontWeight: 600, letterSpacing: 1.3 }}>
            <span className="dim">PEOPLE</span><span style={{ color: 'var(--signal)' }}>{chosen.length + taken >= MAX_PARTICIPANTS ? 'FULL' : chosen.length + taken}</span>
          </div>
        )}
        {group && chosen.length > 0 && (
          <div className="chips" style={{ gap: 6 }}>{chosen.map(pk => <button key={pk} type="button" className="chip on press" onClick={() => toggle(pk)}>{nameOf(pk).split(' ')[0]} <X size={13} /></button>)}</div>
        )}
        {searching && <div className="center"><Spinner /></div>}
        {!people.length && !searching && <p className="dim center" style={{ fontSize: 14 }}>Search a name or paste an npub to find someone.</p>}
        {people.map(pk => {
          const p = profileOf(pk)
          return (
            <button key={pk} type="button" className="chatrow press" onClick={() => toggle(pk)} aria-pressed={group ? chosen.includes(pk) : undefined}>
              <Face pubkey={pk} />
              <span className="grow stack" style={{ textAlign: 'left', gap: 2, minWidth: 0 }}><b className="one">{nameOf(pk)}</b>{p?.nip05 && <span className="dim one" style={{ fontSize: 13 }}>{p.nip05}</span>}</span>
              {group && <span className={cx('checkcircle', chosen.includes(pk) && 'on')} aria-hidden="true" />}
            </button>
          )
        })}
        {group && <button type="button" className="btn main press" disabled={!canStart} onClick={start}>{existing ? 'Add' : 'Start group'}</button>}
      </div>
    </Sheet>
  )
}

/** Adds people to a group, then asks whether they should hear earlier notes (MiniPod groups with notes only). */
function addPeople(g: Group, people: string[], close: () => void) {
  try { addMembers(g, people) } catch (e) { toast((e as Error).message, 'error'); return }
  close()
  if (g.id.startsWith('room:') || !g.messages.some(m => m.file && !isNotice(m))) return toast('Added. They join with your next note', 'success')
  const share = (last?: number) => {
    toast('Sharing earlier notes…')
    shareEarlier(g.id, people, last)
      .then(n => toast(n ? `Shared ${n} earlier note${n === 1 ? '' : 's'}` : 'Nothing to share', 'success'))
      .catch(e => toast("Couldn't share earlier notes. " + ((e as Error).message || ''), 'error'))
  }
  openSheet({ type: 'actions', title: 'Share earlier notes?', message: "They'll see they came from you.", actions: [
    { label: 'No', run: () => toast('Added. They join with your next note', 'success') },
    { label: 'Last 20', run: () => share(20) },
    { label: 'All', run: () => share() },
  ] })
}

/** A group's people and settings: add people, rename, mute, leave. Mirrors iOS MPGroupInfoView. */
export function GroupInfoSheet({ id }: { id: string }) {
  const s = useChats()
  const close = useApp(x => x.close)
  const g = groups(s).find(x => x.id === id)
  const [renaming, setRenaming] = useState<string | null>(null)
  const [link, setLink] = useState<Made | null>(null)
  const [, redraw] = useState(0)
  useEffect(() => { if (g) want(g.members) }, [g?.members.length]) // eslint-disable-line react-hooks/exhaustive-deps
  if (!g) return <Sheet auto title="Group"><p className="dim center" style={{ padding: 20 }}>This group is gone.</p></Sheet>
  const members = [s.owner, ...g.members.filter(p => p !== s.owner).sort((a, b) => nameOf(a).localeCompare(nameOf(b)))]
  const label = { fontSize: 11, fontWeight: 600, letterSpacing: 1.3, padding: '0 6px' } as const
  const saveName = () => { const t = renaming?.trim(); if (t) renameGroup(g, t); setRenaming(null) }
  const leave = () => openSheet({ type: 'actions', title: `Leave ${g.name || 'group'}?`, message: 'The group disappears from MiniPod in this browser and its notes are ignored.',
    actions: [{ label: 'Leave group', destructive: true, run: () => { close(); leaveGroup(g.id) } }] })
  return (
    <Sheet title={g.name || 'Group'} cancel="Done">
      <div className="stack" style={{ gap: 10, padding: '4px 2px 30px' }}>
        <div className="stack center" style={{ alignItems: 'center', gap: 6, padding: '4px 0 8px' }}>
          <GroupIcon size={56} />
          <b style={{ fontSize: 20 }}>{g.name || 'Group'}</b>
          <span className="dim" style={{ fontSize: 13.5 }}>{g.members.length === 1 ? 'Only you' : `${g.members.length} people`} · end-to-end encrypted</span>
        </div>
        <div className="row dim" style={{ ...label, justifyContent: 'space-between' }}><span>PEOPLE</span><span>{g.members.length >= MAX_PARTICIPANTS ? 'FULL' : g.members.length}</span></div>
        {g.members.length < MAX_PARTICIPANTS && (
          <button type="button" className="chatrow press" style={{ color: 'var(--signal)' }} onClick={() => openSheet({ type: 'pickPeople', group: true, addTo: g.id })}>
            <span className="groupicon" style={{ width: 44, height: 44, color: 'var(--signal)' }}><Plus size={20} /></span><b className="grow" style={{ textAlign: 'left' }}>Add people</b>
          </button>
        )}
        {g.members.length < MAX_PARTICIPANTS && !g.id.startsWith('room:') && (link ? <ShareReady group text={groupMessage(g.name || 'Group', link.url)} onDone={() => setLink(null)} /> : (
          <button type="button" className="chatrow press" style={{ color: 'var(--signal)' }} onClick={() => void groupLink(s.owner, { id: g.id, name: g.name || 'Group' }).then(setLink, () => toast("Couldn't make the link. Check your connection and try again", 'error'))}>
            <span className="groupicon" style={{ width: 44, height: 44, color: 'var(--signal)' }}><Link2 size={19} /></span>
            <span className="grow stack" style={{ gap: 2, textAlign: 'left' }}><b>Invite by link</b><span className="dim" style={{ fontSize: 13 }}>For people not on MiniPod. You choose who gets in.</span></span>
          </button>
        ))}
        {groupInvites(s.owner, g.id).length > 0 && !link && (
          <button type="button" className="chatrow press" onClick={() => { stopGroupInvites(s.owner, g.id); redraw(n => n + 1); toast('Link switched off. The next one will be new', 'success') }}>
            <span className="grow" style={{ textAlign: 'left' }}>Switch off the invite link</span>
          </button>
        )}
        {members.map(pk => (
          <div key={pk} className="chatrow">
            <Face pubkey={pk} />
            <span className="grow stack" style={{ gap: 1, minWidth: 0 }}>
              <b className="one">{pk === s.owner ? 'You' : nameOf(pk)}</b>
              {pk === g.creator && pk !== s.owner && <span className="dim" style={{ fontSize: 13 }}>Started the group</span>}
            </span>
          </div>
        ))}
        <p className="dim" style={{ fontSize: 12.5, padding: '0 6px' }}>When you add people, you can share earlier notes with them. Changes go out with the next note.</p>
        <div className="dim" style={{ ...label, marginTop: 8 }}>SETTINGS</div>
        {renaming === null
          ? <button type="button" className="chatrow press" onClick={() => setRenaming(g.name)}><span className="grow" style={{ textAlign: 'left' }}>Rename group</span><ChevronRight size={16} className="dim" /></button>
          : <div className="stack" style={{ gap: 8 }}>
              <div className="field"><input autoFocus value={renaming} maxLength={60} aria-label="Group name" onChange={e => setRenaming(e.target.value)} onKeyDown={e => { if (e.key === 'Enter') saveName() }} /></div>
              <span className="dim" style={{ fontSize: 12.5, padding: '0 6px' }}>Everyone sees the new name with your next note.</span>
              <div className="row" style={{ gap: 8 }}>
                <button type="button" className="btn glass press" onClick={() => setRenaming(null)}>Cancel</button>
                <button type="button" className="btn main press" disabled={!renaming.trim()} onClick={saveName}>Save</button>
              </div>
            </div>}
        <div style={{ padding: '0 12px' }}><Switch on={s.mutedGroups.has(g.id)} onChange={() => toggleMuteGroup(g.id)} title="Mute" /></div>
        <button type="button" className="btn glass press bad" style={{ marginTop: 8 }} onClick={leave}>Leave group</button>
      </div>
    </Sheet>
  )
}

export function ChatRequestsSheet() {
  const s = useChats()
  const close = useApp(x => x.close)
  const follows = useSocial(x => x.following)
  useFriends(x => x.friends)
  const requests = conversations(s).filter(c => isRequest(c, s, follows))
  return (
    <Sheet title="Requests" cancel="Done">
      <div className="stack" style={{ gap: 8, padding: '4px 2px 30px' }}>
        <p className="dim" style={{ fontSize: 14 }}>Voice notes from people you don't follow. Open one to accept it.</p>
        {requests.map(c => <button key={c.peer} type="button" className="chatrow press" onClick={() => { close(); openChat('person', c.peer) }}>
          <Face pubkey={c.peer} />
          <span className="grow stack" style={{ textAlign: 'left', gap: 2, minWidth: 0 }}><b className="one">{nameOf(c.peer)}</b><span className="dim one" style={{ fontSize: 13.5 }}>{summary(c.messages[0])} · {age(c.messages[0].createdAt)}</span></span>
        </button>)}
        {!requests.length && <p className="dim center">No requests.</p>}
      </div>
    </Sheet>
  )
}
