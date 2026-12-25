// Short links (docs/invites.md): the page someone sees when they open one without an account here,
// the sheet inside the app, and sharing one. A link invites; people listen once they're in. The key of
// a private link (after the #) never leaves the browser.
import { useEffect, useState, type MouseEvent, type ReactNode } from 'react'
import { ArrowRight, Copy, Lock, Pause, Play, Share } from 'lucide-react'
import { clock, npubOf } from '../core/nostr'
import { sidePlayer, usePlayer } from '../core/player'
import { keepPendingInvite, loadInviteNote, openInviteLink, type Invite } from '../core/invite'
import { LinkError, openClipLink, openPersonLink, personShortLink, readShortLink, shortURL, type ClipPointer, type ShortLink } from '../core/links'
import { openSheet, toast, useApp } from '../state/app'
import { me } from '../state/auth'
import { askToJoin, openChat, openInvite, useChats } from '../state/chats'
import { usePerson } from '../state/people'
import { ClipPage } from './ClipPage'
import { InvitePage } from './InvitePage'
import { Avatar, copy, Mark, Note, Spinner, Waiting } from './kit'
import { APP_STORE, PLAY_STORE, useThemeColor } from './page'
import { Qr } from './Qr'
import { Sheet } from './Sheet'

const agent = navigator.userAgent
export const ANDROID = /android/i.test(agent)
// iPads say they are Macs, but Macs have no touch screen.
export const APPLE = /iphone|ipad|ipod/i.test(agent) || (/macintosh/i.test(agent) && navigator.maxTouchPoints > 1)

/** Opens the share sheet (or copies, where there's none). Needs a fresh tap: call it from one.
 *  False when it was closed without sharing. */
export async function shareText(text: string): Promise<boolean> {
  try {
    if (navigator.share) { await navigator.share({ text }); return true }
  } catch (e) { if ((e as Error).name === 'AbortError') return false }
  if (await copy(text)) { toast('Link copied', 'success'); return true }
  toast("Couldn't copy the link", 'error')
  return false
}

const inviteTitle = (name: string | undefined, inv: Invite) =>
  inv.group ? `${name ?? 'Someone'} invited you to “${inv.group.name}”` : `${name ?? 'Someone'} sent you a voice note`

/** The way in, the same for every link: the store with the link sent along, or this browser. */
export function JoinButtons({ link, label, onBrowser }: { link: ShortLink; label: string; onBrowser: () => void }) {
  const url = shortURL(link)
  // The whole link goes with the install, so MiniPod opens on it (Android passes it through Play).
  const play = `${PLAY_STORE}&referrer=${encodeURIComponent(`invite=${url}`)}`
  const toAppStore = async (e: MouseEvent) => {
    e.preventDefault()
    try { await navigator.clipboard.writeText(url) } catch { /* they can come back to this page */ }
    location.href = APP_STORE
  }
  // Android: named by its package, so no other app that claims the name minipod:// can get the key.
  const app = ANDROID ? `intent://${link.kind}/${link.code}${link.key ? '/' + link.key : ''}${link.profile ? '?profile' : ''}#Intent;scheme=minipod;package=net.minipod.android;end` : url.replace('https://minipod.net/', 'minipod://')
  const phone = APPLE || ANDROID
  return (
    <div className="stack center" style={{ gap: 12 }}>
      {APPLE ? <a className="btn main press" href={APP_STORE} onClick={toAppStore}>{label}</a>
        : ANDROID ? <a className="btn main press" href={play}>{label}</a>
          : <>
            <button type="button" className="btn main press" onClick={onBrowser}>{label} <ArrowRight size={19} /></button>
            <div className="row" style={{ gap: 10 }}><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={APP_STORE}>App Store</a><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={play}>Google Play</a></div>
          </>}
      <p className="dim" style={{ fontSize: 13.5 }}>Free. No email, no phone number.{APPLE && <><br />This also copies the link, so MiniPod can open it.</>}</p>
      {phone && <a className="btn plain press" href={app}>I have MiniPod. Open it</a>}
      {phone && <button type="button" className="btn plain press" onClick={onBrowser}>Use MiniPod in this browser</button>}
    </div>
  )
}

function Frame({ children }: { children: ReactNode }) {
  const style = useApp(s => s.style)
  useThemeColor(style)
  return (
    <div className="mp" data-style={style}>
      <main className="scroll">
        <div className="col stack center" style={{ minHeight: '100%', maxWidth: 420, padding: 'calc(24px + var(--safe-t)) 24px calc(24px + var(--safe-b))', gap: 22 }}>
          <a href="/welcome" aria-label="MiniPod" style={{ margin: '0 auto' }}><Mark size={44} /></a>
          {children}
        </div>
      </main>
    </div>
  )
}

type Opened = { inv: Invite } | { person: string } | { clip: ClipPointer } | { trouble: LinkError }

/** minipod.net/c, /p, /n or /g for someone not signed in here. */
export function LinkPage({ href, onOpen }: { href: string; onOpen: () => void }) {
  const [link] = useState(() => readShortLink(href))
  const [opened, setOpened] = useState<Opened | null>(null)
  const [round, setRound] = useState(0)
  useEffect(() => {
    let live = true
    const open = async (): Promise<Opened> => {
      if (!link) return { trouble: new LinkError('broken') }
      try {
        if (link.kind === 'c') return { clip: await openClipLink(link.code) }
        if (link.kind === 'p') return { person: await openPersonLink(link.code) }
        return { inv: await openInviteLink(href) }
      } catch (e) { return { trouble: e instanceof LinkError ? e : new LinkError('offline') } }
    }
    void open().then(o => { if (live) setOpened(o) })
    return () => { live = false }
  }, [href, link, round])

  if (!opened || !link) return <Frame><div style={{ flex: 1 }} /><Waiting /><div style={{ flex: 1 }} /></Frame>
  if ('trouble' in opened) return (
    <Frame>
      <div style={{ flex: 1 }} />
      <Note>{opened.trouble.message}</Note>
      <div style={{ flex: 1 }} />
      {opened.trouble.why === 'offline' && <button type="button" className="btn main press" onClick={() => { setOpened(null); setRound(r => r + 1) }}>Try again</button>}
      <a className={opened.trouble.why === 'offline' ? 'btn plain press' : 'btn main press'} href="/welcome">See MiniPod <ArrowRight size={19} /></a>
    </Frame>
  )
  if ('clip' in opened) return <ClipPage pointer={{ id: opened.clip.id, author: opened.clip.author, relays: opened.clip.relays, eventKind: opened.clip.eventKind }} link={link} />
  if ('person' in opened) return <InvitePage pubkey={opened.person} link={link} onOpen={() => { history.replaceState({}, '', `/u/${npubOf(opened.person)}${link.profile ? '?profile' : ''}`); onOpen() }} />
  return <Frame><InviteBody inv={opened.inv} link={link} href={href} onOpen={onOpen} /></Frame>
}

function InviteBody({ inv, link, href, onOpen }: { inv: Invite; link: ShortLink; href: string; onOpen: () => void }) {
  const { name: shown, avatar, profile } = usePerson(inv.from)
  const inBrowser = () => { keepPendingInvite(href, inv); history.replaceState({}, '', '/app'); onOpen() }
  return <>
    <div style={{ flex: 1 }} />
    <div className="stack" style={{ alignItems: 'center', gap: 14, width: '100%' }}>
      <Avatar name={shown} src={avatar} size={92} />
      <h1 dir="auto" style={{ fontSize: 27, fontWeight: 700, lineHeight: 1.2, overflowWrap: 'anywhere' }}>{inviteTitle(profile?.name, inv)}</h1>
      <p className="dim" style={{ fontSize: 16 }}>{inv.group ? 'A private voice group. Only the people in it can hear it.' : 'It opens in MiniPod.'}</p>
      {inv.note && (
        <div className="talkpill glass" style={{ width: '100%' }} role="img" aria-label={`Locked voice note, ${clock(inv.note.duration)}`}>
          <span className="circle"><Lock size={17} /></span>
          <span className="grow num" style={{ fontWeight: 600, textAlign: 'left' }}>{clock(inv.note.duration)}</span>
        </div>
      )}
      {/* Copies of invite pages are how people get tricked into joining strangers. */}
      <p className="dim" style={{ fontSize: 13 }}>Only join if you know who sent you this.</p>
    </div>
    <div style={{ flex: 1 }} />
    <JoinButtons link={link} label={inv.group ? 'Join MiniPod to talk' : 'Join MiniPod to listen'} onBrowser={inBrowser} />
  </>
}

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
  if (failed) return <Note>This voice note couldn't be played. It may have ended. Ask for a new link.</Note>
  return (
    <div className="talkpill glass" style={{ width: '100%' }}>
      <button type="button" className="circle press" aria-label={playing ? 'Pause' : 'Play the voice note'} onClick={() => void play()}>
        {busy ? <Spinner /> : playing ? <Pause size={17} fill="currentColor" strokeWidth={0} /> : <Play size={17} fill="currentColor" strokeWidth={0} />}
      </button>
      <span className="grow num" style={{ fontWeight: 600, textAlign: 'left' }}>{current ? clock(view.time) : clock(inv.note.duration)}</span>
    </div>
  )
}

/** Inside the app, signed in: the link's note, then Reply or Ask to join. */
export function LinkInviteSheet({ inv }: { inv: Invite }) {
  const close = useApp(s => s.close)
  const owner = useChats(s => s.owner)
  const asked = useChats(s => (inv.group ? s.asked[inv.group.id] : undefined))
  const person = usePerson(inv.from)
  const [busy, setBusy] = useState(false)
  // Opening it is enough: their note waits in your chat with them, and they aren't a stranger.
  useEffect(() => { openInvite(inv) }, [inv, owner])
  if (inv.from === me()) return <Sheet auto title="Invite"><p className="dim center" style={{ padding: 16 }}>This is your own link. Send it to someone who isn't on MiniPod yet.</p></Sheet>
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
          : <button type="button" className="btn main press" onClick={reply}>Reply with your voice</button>}
        {inv.group && <p className="dim" style={{ fontSize: 13 }}>{person.profile?.name ? `${person.profile.name} gets your request and adds you.` : 'They get your request and add you.'}</p>}
      </div>
    </Sheet>
  )
}

/** What a link says, for the message it goes in. */
export const noteMessage = (url: string) => `I sent you a voice note on MiniPod: ${url}`
export const groupMessage = (name: string, url: string) => `Join my group “${name}” on MiniPod: ${url}`

/** For sheets that make a link and then share it: the share needs its own tap once the link is ready. */
export function ShareReady({ text, group, onDone }: { text: string; group?: boolean; onDone: () => void }) {
  return (
    <div className="stack" style={{ gap: 10 }}>
      <p className="dim" style={{ fontSize: 14 }}>{group
        ? 'Anyone with this link can ask to join. You choose who gets in. It works until you switch it off.'
        : 'Anyone with this link can listen until they reply, so send it only to who it’s for. It ends after 7 days.'}</p>
      <button type="button" className="btn main press" onClick={() => void shareText(text).then(ok => { if (ok) onDone() })}>Share link</button>
    </div>
  )
}

/** "Share with family": your own link, ready to send or show as a code to someone next to you. */
export function ShareMeSheet() {
  const mine = me()
  const [url, setUrl] = useState<string | null>(null)
  useEffect(() => { let live = true; void personShortLink(mine).then(u => { if (live) setUrl(u) }); return () => { live = false } }, [mine])
  return (
    <Sheet auto title="Share with family and friends" cancel="Done">
      <div className="stack center" style={{ gap: 14, padding: '4px 4px 26px' }}>
        <p className="dim" style={{ fontSize: 15 }}>They tap your link, join MiniPod, and land in a chat with you.</p>
        {url ? <Qr text={url} label="A code that opens your MiniPod link" /> : <Waiting />}
        {url && <b className="num" style={{ fontSize: 15, overflowWrap: 'anywhere' }}>{url.replace('https://', '')}</b>}
        <button type="button" className="btn main press" disabled={!url} onClick={() => void shareText(`I'm on MiniPod. Come and hear my voice: ${url}`)}><Share size={17} /> Share link</button>
        <button type="button" className="btn glass press" disabled={!url} onClick={() => void copy(url!).then(ok => toast(ok ? 'Link copied' : "Couldn't copy the link", ok ? 'success' : 'error'))}><Copy size={16} /> Copy link</button>
        <p className="dim" style={{ fontSize: 13 }}>This link is public, like your profile. Your chats and groups stay private.</p>
      </div>
    </Sheet>
  )
}

export function ShareMeButton({ big = false }: { big?: boolean }) {
  return <button type="button" className={big ? 'btn main press' : 'btn glass press'} style={{ width: 'auto', padding: '0 22px', margin: '0 auto' }} onClick={() => openSheet({ type: 'shareMe' })}><Share size={17} /> Share with family</button>
}
