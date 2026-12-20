// Invite links (minipod.net/i/…, docs/invites.md): the page someone sees when they open one, the
// sheet inside the app, and sharing one. The private part of the link (after #) never leaves the browser.
import { useEffect, useMemo, useState, type MouseEvent } from 'react'
import { ArrowRight, Pause, Play } from 'lucide-react'
import { clock } from '../core/nostr'
import { sidePlayer, usePlayer } from '../core/player'
import { inviteURL, keepPendingInvite, loadInviteNote, parseInvite, type Invite } from '../core/invite'
import { openSheet, toast, useApp } from '../state/app'
import { me } from '../state/auth'
import { askToJoin, openChat, openInvite, useChats } from '../state/chats'
import { usePerson } from '../state/people'
import { Avatar, Mark, Note, Spinner } from './kit'
import { APP_STORE, PLAY_STORE, useThemeColor } from './page'
import { Sheet } from './Sheet'

const agent = navigator.userAgent
const ANDROID = /android/i.test(agent)
// iPads say they are Macs, but Macs have no touch screen.
const APPLE = /iphone|ipad|ipod/i.test(agent) || (/macintosh/i.test(agent) && navigator.maxTouchPoints > 1)

/** What a link says, for the message it goes in. */
export function inviteMessage(inv: Invite) {
  const url = inviteURL(inv)
  if (inv.group) return `Join my group “${inv.group.name}” on MiniPod: ${url}`
  return inv.note ? `I sent you a voice note on MiniPod. Tap to listen: ${url}` : `Talk with me on MiniPod: ${url}`
}

/** Opens the share sheet (or copies, where there's none). Needs a fresh tap: call it from one.
 *  False when it was closed without sharing. */
export async function shareText(text: string): Promise<boolean> {
  try {
    if (navigator.share) { await navigator.share({ text }); return true }
  } catch (e) { if ((e as Error).name === 'AbortError') return false }
  try { await navigator.clipboard.writeText(text); toast('Link copied', 'success'); return true } catch { toast("Couldn't copy the link", 'error'); return false }
}

const inviteTitle = (name: string | undefined, inv: Invite) =>
  inv.group ? `${name ?? 'Someone'} invited you to “${inv.group.name}”` : inv.note ? `${name ?? 'Someone'} sent you a voice note` : `${name ?? 'Someone'} invited you`

/** Plays the link's voice note, unscrambled here in the browser. */
function LinkNote({ inv }: { inv: Invite }) {
  const view = usePlayer(sidePlayer)
  const key = 'link:' + inv.id
  const [url, setUrl] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)
  useEffect(() => () => { if (url) URL.revokeObjectURL(url) }, [url])
  useEffect(() => () => { if (sidePlayer.snapshot().key === key) sidePlayer.stop() }, [key])
  if (!inv.note) return null
  const current = view.key === key
  const playing = current && (view.state === 'playing' || view.state === 'loading')
  const play = async () => {
    if (current) return sidePlayer.toggle()
    let src = url
    if (!src) {
      setBusy(true)
      try { src = URL.createObjectURL(await loadInviteNote(inv)); setUrl(src) } catch { setFailed(true); return } finally { setBusy(false) }
    }
    sidePlayer.load(key, src)
  }
  if (failed) return <Note>This voice note couldn't be played. It may have expired. Ask for a new link.</Note>
  return (
    <div className="talkpill glass" style={{ width: '100%' }}>
      <button type="button" className="circle press" aria-label={playing ? 'Pause' : 'Play the voice note'} onClick={() => void play()}>
        {busy ? <Spinner /> : playing ? <Pause size={17} fill="currentColor" strokeWidth={0} /> : <Play size={17} fill="currentColor" strokeWidth={0} />}
      </button>
      <span className="grow num" style={{ fontWeight: 600, textAlign: 'left' }}>{current ? clock(view.time) : clock(inv.note.duration)}</span>
    </div>
  )
}

/** minipod.net/i/… for someone not signed in here: who it's from, their note, and one way in. */
export function LinkInvitePage({ link, onOpen }: { link: string; onOpen: () => void }) {
  const inv = useMemo(() => parseInvite(link), [link])
  const style = useApp(s => s.style)
  useThemeColor(style)
  return (
    <div className="mp" data-style={style}>
      <main className="scroll">
        <div className="col stack center" style={{ minHeight: '100%', maxWidth: 420, padding: 'calc(24px + var(--safe-t)) 24px calc(24px + var(--safe-b))', gap: 22 }}>
          <a href="/welcome" aria-label="MiniPod" style={{ margin: '0 auto' }}><Mark size={44} /></a>
          {inv ? <PageBody inv={inv} link={link} onOpen={onOpen} /> : <>
            <div style={{ flex: 1 }} />
            <Note>This invite link looks broken. Ask for a new one.</Note>
            <div style={{ flex: 1 }} />
            <a className="btn main press" href="/welcome">See MiniPod <ArrowRight size={19} /></a>
          </>}
        </div>
      </main>
    </div>
  )
}

function PageBody({ inv, link, onOpen }: { inv: Invite; link: string; onOpen: () => void }) {
  const { name: shown, avatar, profile } = usePerson(inv.from)
  // The whole link goes with the install, so MiniPod opens on it (Android passes it through Play).
  const play = `${PLAY_STORE}&referrer=${encodeURIComponent(`invite=${link}`)}`
  const toAppStore = async (e: MouseEvent) => {
    e.preventDefault()
    try { await navigator.clipboard.writeText(link) } catch { /* they can come back to this page */ }
    location.href = APP_STORE
  }
  const inBrowser = () => { keepPendingInvite(link); history.replaceState({}, '', '/app'); onOpen() }
  const reply = inv.group ? 'Get MiniPod to join' : 'Get MiniPod to reply'
  return <>
    <div style={{ flex: 1 }} />
    <div className="stack" style={{ alignItems: 'center', gap: 14, width: '100%' }}>
      <Avatar name={shown} src={avatar} size={92} />
      <h1 dir="auto" style={{ fontSize: 27, fontWeight: 700, lineHeight: 1.2, overflowWrap: 'anywhere' }}>{inviteTitle(profile?.name, inv)}</h1>
      <p className="dim" style={{ fontSize: 16 }}>{inv.group ? 'A private voice group. Only the people in it can hear it.' : 'Only you two can hear it.'}</p>
      <LinkNote inv={inv} />
    </div>
    <div style={{ flex: 1 }} />
    <div className="stack" style={{ gap: 12 }}>
      {APPLE ? <a className="btn main press" href={APP_STORE} onClick={toAppStore}>{reply}</a>
        : ANDROID ? <a className="btn main press" href={play}>{reply}</a>
          : <>
            <button type="button" className="btn main press" onClick={inBrowser}>{inv.group ? 'Join in this browser' : 'Reply in this browser'} <ArrowRight size={19} /></button>
            <div className="row" style={{ gap: 10 }}><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={APP_STORE}>App Store</a><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={play}>Google Play</a></div>
          </>}
      <p className="dim" style={{ fontSize: 13.5 }}>Free. No email, no phone number.{APPLE && <><br />This also copies the invite, so MiniPod can open it.</>}</p>
      {(APPLE || ANDROID) && <a className="btn plain press" href={link.replace(/^https:\/\/(www\.)?minipod\.net\//, 'minipod://')}>I have MiniPod. Open it</a>}
      {(APPLE || ANDROID) && <button type="button" className="btn plain press" onClick={inBrowser}>Use MiniPod in this browser</button>}
    </div>
  </>
}

/** Inside the app, signed in: the link's note, then Reply or Ask to join. */
export function LinkInviteSheet({ link }: { link: string }) {
  const inv = useMemo(() => parseInvite(link), [link])
  const close = useApp(s => s.close)
  const owner = useChats(s => s.owner)
  const asked = useChats(s => (inv?.group ? s.asked[inv.group.id] : undefined))
  const person = usePerson(inv?.from ?? '')
  const [busy, setBusy] = useState(false)
  // Opening it is enough: their note waits in your chat with them, and they aren't a stranger.
  useEffect(() => { if (inv) openInvite(inv) }, [inv, owner])
  if (!inv) return <Sheet auto title="Invite"><Note>This invite link looks broken. Ask for a new one.</Note></Sheet>
  if (inv.from === me()) return <Sheet auto title="Invite"><p className="dim center" style={{ padding: 16 }}>This is your own invite link. Send it to someone who isn't on MiniPod yet.</p></Sheet>
  const reply = () => { close(); useApp.getState().setTab('chats'); openChat('person', inv.from) }
  const join = async () => {
    setBusy(true)
    try { await askToJoin(inv); close(); toast(`Asked to join. You'll hear the group once ${person.profile?.name ? `${person.profile.name} adds` : 'they add'} you.`, 'success') }
    catch (e) { toast((e as Error).message || "Couldn't send. Try again", 'error') } finally { setBusy(false) }
  }
  return (
    <Sheet auto title="Invite" cancel="Not now">
      <div className="stack center" style={{ alignItems: 'center', gap: 14, padding: '8px 4px 26px' }}>
        <Avatar name={person.name} src={person.avatar} size={72} />
        <b dir="auto" style={{ fontSize: 20, lineHeight: 1.25, overflowWrap: 'anywhere' }}>{inviteTitle(person.profile?.name, inv)}</b>
        <LinkNote inv={inv} />
        {inv.group
          ? asked ? <p className="dim">You asked to join. You'll hear the group once they add you.</p>
            : <button type="button" className="btn main press" disabled={busy} onClick={() => void join()}>{busy ? <Spinner /> : 'Ask to join'}</button>
          : <button type="button" className="btn main press" onClick={reply}>{inv.note ? 'Reply with your voice' : 'Open the chat'}</button>}
        {inv.group && <p className="dim" style={{ fontSize: 13 }}>{person.profile?.name ? `${person.profile.name} gets your request and adds you.` : 'They get your request and add you.'}</p>}
      </div>
    </Sheet>
  )
}

/** For sheets that make a link and then share it: the share needs its own tap once the link is ready. */
export function ShareReady({ inv, onDone }: { inv: Invite; onDone: () => void }) {
  const text = inviteMessage(inv)
  return (
    <div className="stack" style={{ gap: 10 }}>
      <p className="dim" style={{ fontSize: 14 }}>Your link is ready. Anyone with it can {inv.note ? 'hear this note' : inv.group ? 'ask to join' : 'reach you'}, so send it only to who it's for. It works for 7 days.</p>
      <button type="button" className="btn main press" onClick={() => void shareText(text).then(ok => { if (ok) onDone() })}>Share link</button>
    </div>
  )
}

export const openLinkInvite = (link: string) => openSheet({ type: 'linkInvite', link })
