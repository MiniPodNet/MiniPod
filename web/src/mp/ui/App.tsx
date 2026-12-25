// The app: Home, Chats, Ask and Profile, with everything that opens over them.
import { useEffect, useRef } from 'react'
import { Bell, House, MessagesSquare, Settings as Gear, Sparkles, User, X } from 'lucide-react'
import { feedPlayer } from '../core/player'
import { pubkeyFrom } from '../core/nostr'
import { dropPendingInvite, isInviteLink, keepPendingInvite, openInviteLink, peekPendingInvite, tidyInvites } from '../core/invite'
import { LinkError, openClipLink, openPersonLink, readShortLink } from '../core/links'
import { markNewPeopleSeen, openChat, startChats, useChats, useChatsUnheard } from '../state/chats'
import { AskPage } from './Ask'
import { ChatsPage } from './Chats'
import { openSheet, toast, useApp, type Tab } from '../state/app'
import { me, signedIn, useAuth } from '../state/auth'
import { loadFeed, openLinkClip, play, skip, startQuiet, useFeed } from '../state/feed'
import { nip19 } from 'nostr-tools'
import { startNotifications, useNotifications } from '../state/notifications'
import { FeedExpanded } from './Expanded'
import { BubblePaint, Circle, cx } from './kit'
import { Listen } from './Listen'
import { Toasts, useThemeColor } from './page'
import { VideoBar } from './VideoBar'
import { ProfileTab } from './ProfileTab'
import { Record } from './Record'
import { SearchView } from './SearchView'
import { Sheets } from './Sheets'

const TABS: { id: Tab; label: string; icon: typeof House }[] = [
  { id: 'listen', label: 'Home', icon: House }, { id: 'chats', label: 'Chats', icon: MessagesSquare },
  { id: 'talk', label: 'Ask', icon: Sparkles }, { id: 'profile', label: 'Profile', icon: User },
]

/** Someone's page, shared with ?profile: it opens for anyone, signed in or not. */
let pendingProfile: string | null = null
/** An invite link (/u/npub…): who to open a chat with, once signed in. */
let pendingPerson: string | null = (() => {
  const m = /^\/u\/([^/?#]+)/.exec(location.pathname)
  if (!m) return null
  const profile = new URLSearchParams(location.search).has('profile')
  history.replaceState({}, '', '/app')
  try {
    const person = pubkeyFrom(decodeURIComponent(m[1]))
    if (!profile) return person
    pendingProfile = person
  } catch { /* not a person */ }
  return null
})()

// A short link. One with a note or a group waits in this browser until there's an account, then opens.
// The address bar (and the browser's history) loses the key straight away.
const pendingShort = readShortLink(location.href)
if (/^\/[cpng]\//.test(location.pathname)) {
  if (isInviteLink(location.href)) keepPendingInvite(location.href)
  history.replaceState({}, '', '/app')
}
const say = (e: unknown) => toast(e instanceof LinkError ? e.message : "Couldn't open the link. Try again", 'error')
/** A public short link: the clip plays, someone's page opens, or the chat with that person opens (after signing in). */
async function openPublicLink() {
  try {
    if (pendingShort?.kind === 'c') await openLinkClip((await openClipLink(pendingShort.code)).id)
    else if (pendingShort?.profile) pendingProfile = await openPersonLink(pendingShort.code)
    else if (pendingShort?.kind === 'p') { pendingPerson = await openPersonLink(pendingShort.code); openPendingPerson() }
    if (pendingProfile) openSheet({ type: 'person', pubkey: pendingProfile })
    pendingProfile = null
  } catch (e) { say(e) }
}

function openPendingPerson() {
  if (!pendingPerson) return
  if (!signedIn()) { openSheet({ type: 'signIn', invitedBy: pendingPerson }); return }
  const person = pendingPerson
  pendingPerson = null
  if (person === me()) return
  useApp.getState().setTab('chats')
  openChat('person', person)
}

/** A shared clip link (/app?clip=nevent…): it plays at the top of Home. */
let clipAuthor: string | undefined
/** They came from a clip's page: they join first, then hear all of it. */
const joinFirst = new URLSearchParams(location.search).has('join')
const pendingClip: string | null = (() => {
  const q = new URLSearchParams(location.search).get('clip')
  if (!q) return null
  history.replaceState({}, '', '/app')
  try {
    const d = nip19.decode(q.replace(/^nostr:/, ''))
    if (d.type === 'nevent') clipAuthor = d.data.author
    return d.type === 'nevent' ? d.data.id : d.type === 'note' ? d.data : null
  } catch { return /^[0-9a-f]{64}$/i.test(q) ? q.toLowerCase() : null }
})()

let askedForInvite = false
let clipWaits = !!pendingClip && joinFirst
let opening = false
let begun = false
function begin() {
  if (begun) return
  begun = true
  document.title = 'MiniPod'   // a link's page had its own
  if (pendingPerson || pendingProfile || pendingShort?.profile) startQuiet()
  void loadFeed()
  if (pendingClip && !clipWaits) void openLinkClip(pendingClip)
  void openPublicLink()
  startNotifications()
  startChats()
}

export function MiniPodApp() {
  const { style, tab, search, expanded, barHidden, sheets, newClip } = useApp()
  const pubkey = useAuth(s => s.pubkey)
  const unread = useNotifications(s => s.unread)
  const chatsUnheard = useChatsUnheard()
  // Seen on opening Chats, and on leaving it for what came meanwhile.
  useEffect(() => { if (tab !== 'chats') return; markNewPeopleSeen(); return markNewPeopleSeen }, [tab])

  useEffect(begin, [])
  useThemeColor(style)
  useBackButton()
  useKeys()

  // After signing out there's no profile to show.
  useEffect(() => { if (!pubkey && tab === 'profile') useApp.getState().setTab('listen') }, [pubkey, tab])
  // An invite link with a note or a group: make an account first, then it opens.
  // (It waits for the sign-in sheet to close, which happens just after the account is made.)
  const signingIn = useApp(s => s.sheets.some(x => x.type === 'signIn'))
  useEffect(() => {
    const waiting = peekPendingInvite()
    if (!waiting || signingIn || opening) return
    // Asked once: someone who closes it can look around first, and the invite still waits.
    if (!pubkey && askedForInvite) return
    opening = true
    void (async () => {
      try {
        const inv = waiting.inv ?? await openInviteLink(waiting.link)
        // Opened before asking them to join, so the page says who invited them.
        if (!me()) { keepPendingInvite(waiting.link, inv); askedForInvite = true; openSheet({ type: 'signIn', invitedBy: inv.from }); return }
        dropPendingInvite()
        useApp.getState().setTab('chats')
        openSheet({ type: 'linkInvite', inv })
      } catch (e) {
        // Offline: it's tried again next time MiniPod opens.
        if (!(e instanceof LinkError && e.why === 'offline')) dropPendingInvite()
        say(e)
      } finally { opening = false }
    })()
  }, [pubkey, signingIn])
  // From a clip's page: an account first, then the whole clip.
  const askedForClip = useRef(false)
  useEffect(() => {
    if (!clipWaits || signingIn || !pendingClip) return
    if (!pubkey) { if (!askedForClip.current) { askedForClip.current = true; openSheet({ type: 'signIn', linkAuthor: clipAuthor }) } return }
    clipWaits = false
    void openLinkClip(pendingClip)
  }, [pubkey, signingIn])
  // Links that ended while MiniPod was closed.
  useEffect(() => { if (pubkey) void tidyInvites(pubkey) }, [pubkey])
  // An invite link: sign in first, then open the chat with that person.
  useEffect(openPendingPerson, [pubkey])

  const go = (t: Tab) => {
    if (t === 'profile' && !signedIn()) return openSheet({ type: 'signIn' })
    if (t === tab && t === 'listen') document.querySelector('.mp .scroll')?.scrollTo({ top: 0, behavior: 'smooth' })
    useApp.getState().setTab(t)
  }
  const chatOpen = !!useChats(s => s.open)
  const covered = !!expanded || search || newClip
  // An open chat is part of the page, so only the bar below it goes away.
  const inChat = tab === 'chats' && chatOpen
  const off = covered || inChat
  return (
    <div className="mp" data-style={style}>
      <BubblePaint />
      <div style={{ position: 'absolute', inset: 0 }} aria-hidden={sheets.length > 0 || covered || undefined}>
        {/* Kept alive, so the feed is where it was when coming back. */}
        <main style={{ position: 'absolute', inset: 0, display: tab === 'listen' ? 'block' : 'none' }}><Listen /></main>
        {tab === 'chats' && (
          <main key="chats" className="scroll" style={{ paddingTop: chatOpen ? 'calc(8px + var(--safe-t))' : 'calc(56px + var(--safe-t))' }}><ChatsPage /></main>
        )}
        {tab === 'chats' && !chatOpen && (
          <header className="top"><div className="col topbar"><div className="side" /><h1 className="toptitle">Chats</h1><div className="side" /></div></header>
        )}
        {tab === 'talk' && <main style={{ position: 'absolute', inset: 0 }}><AskPage /></main>}
        {tab === 'profile' && (
          <main key={tab} className="scroll" style={{ paddingTop: 'calc(56px + var(--safe-t))' }}><ProfileTab key={pubkey} /></main>
        )}
        {tab === 'profile' && (
          <header className="top"><div className="col topbar">
            <div className="side" /><h1 className="toptitle">Profile</h1>
            <div className="side">
              <Circle icon={Bell} label="Notifications" dot={unread} onClick={() => openSheet({ type: 'notifications' })} />
              <Circle icon={Gear} label="Settings" onClick={() => openSheet({ type: 'settings' })} />
            </div>
          </div></header>
        )}
        <nav className={cx('bottom', (off || (barHidden && tab === 'listen')) && 'off')} aria-label="MiniPod" aria-hidden={inChat || undefined}>
          <div className="glass">
            {TABS.map(t => (
              <button key={t.id} type="button" className={cx('tab', tab === t.id && 'on')} aria-current={tab === t.id ? 'page' : undefined} onClick={() => go(t.id)}>
                <i><t.icon size={23} strokeWidth={1.8} />{t.id === 'profile' && unread && <span className="dot" style={{ top: -1, right: -4 }} role="img" aria-label="Unread notifications" />}{t.id === 'chats' && chatsUnheard > 0 && <span className="dot" style={{ top: -1, right: -4 }} role="img" aria-label="New voice notes" />}</i>{t.label}
              </button>
            ))}
          </div>
        </nav>
      </div>
      {newClip && (
        <div className="mp-over" role="dialog" aria-label="New clip">
          <main className="scroll" style={{ paddingTop: 'calc(56px + var(--safe-t))' }}><div style={{ minHeight: '100%', display: 'flex' }}><Record /></div></main>
          <header className="top"><div className="col topbar">
            <div className="side" /><h1 className="toptitle">New clip</h1>
            <div className="side"><Circle icon={X} label="Close" onClick={() => useApp.setState({ newClip: false })} /></div>
          </div></header>
        </div>
      )}
      {expanded && <FeedExpanded />}
      {search && <SearchView />}
      <Sheets />
      <VideoBar />
      <Toasts />
    </div>
  )
}

/** The phone's Back gesture closes whatever is open on top, instead of leaving MiniPod. */
function useBackButton() {
  const depth = useApp(s => s.sheets.length + (s.expanded ? 1 : 0) + (s.search ? 1 : 0))
  const moving = useRef(0)
  // Each entry says how much was open when it was added. Where the browser really is gets read every
  // time: a sheet that closes as another opens would throw a count off, and Back would leave MiniPod.
  const sync = useRef(() => {
    if (moving.current) return
    const at = Number((history.state as { mp?: number } | null)?.mp ?? 0), open = openCount()
    if (at < open) history.pushState({ mp: open }, '')
    else if (at > open) {
      moving.current = window.setTimeout(() => { moving.current = 0 }, 1000)
      history.back()
    }
  })
  useEffect(() => sync.current(), [depth])
  useEffect(() => {
    const pop = () => {
      if (moving.current) { clearTimeout(moving.current); moving.current = 0; sync.current(); return }
      const s = useApp.getState()
      if (s.sheets.length) s.close()
      else if (s.search) s.set({ search: false })
      else if (s.expanded) s.set({ expanded: null })
    }
    window.addEventListener('popstate', pop)
    return () => window.removeEventListener('popstate', pop)
  }, [])
}
const openCount = () => { const s = useApp.getState(); return s.sheets.length + (s.expanded ? 1 : 0) + (s.search ? 1 : 0) }

function useKeys() {
  useEffect(() => {
    const key = (e: KeyboardEvent) => {
      const s = useApp.getState()
      if (e.defaultPrevented || e.metaKey || e.ctrlKey || e.altKey || s.sheets.length || s.search || s.expanded || s.tab !== 'listen') return
      if ((e.target as HTMLElement).closest?.('input,textarea,select,button,[role="slider"],a')) return
      const id = useFeed.getState().currentId
      if (e.key === ' ') { e.preventDefault(); if (id) play(id) }
      else if (e.key === 'ArrowRight') feedPlayer.skip(10)
      else if (e.key === 'ArrowLeft') feedPlayer.skip(-10)
      else if (e.key === 'j') skip(1)
      else if (e.key === 'k') skip(-1)
    }
    window.addEventListener('keydown', key)
    return () => window.removeEventListener('keydown', key)
  }, [])
}
