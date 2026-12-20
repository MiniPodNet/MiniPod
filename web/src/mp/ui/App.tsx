// The app: Home, Chats, Ask and Profile, with everything that opens over them.
import { useEffect, useRef } from 'react'
import { Bell, House, MessagesSquare, Settings as Gear, Sparkles, User, X } from 'lucide-react'
import { feedPlayer } from '../core/player'
import { pubkeyFrom } from '../core/nostr'
import { keepPendingInvite, parseInvite, peekPendingInvite, takePendingLink } from '../core/invite'
import { openChat, startChats, useChats, useChatsUnheard } from '../state/chats'
import { AskPage } from './Ask'
import { ChatsPage } from './Chats'
import { openSheet, useApp, type Tab } from '../state/app'
import { signedIn, useAuth } from '../state/auth'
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

/** An invite link (/u/npub…): who to open a chat with, once signed in. */
let pendingPerson: string | null = (() => {
  const m = /^\/u\/([^/?#]+)/.exec(location.pathname)
  if (!m) return null
  history.replaceState({}, '', '/app')
  try { return pubkeyFrom(decodeURIComponent(m[1])) } catch { return null }
})()

// An invite link with a note or a group (/i/npub…#…). It waits in this browser until there's an
// account, then opens. The address bar loses the private part straight away.
if (location.pathname.startsWith('/i/')) {
  if (parseInvite(location.href)) keepPendingInvite(location.href)
  history.replaceState({}, '', '/app')
}

/** A shared clip link (/app?clip=nevent…): it plays at the top of Home. */
const pendingClip: string | null = (() => {
  const q = new URLSearchParams(location.search).get('clip')
  if (!q) return null
  history.replaceState({}, '', '/app')
  try {
    const d = nip19.decode(q.replace(/^nostr:/, ''))
    return d.type === 'nevent' ? d.data.id : d.type === 'note' ? d.data : null
  } catch { return /^[0-9a-f]{64}$/i.test(q) ? q.toLowerCase() : null }
})()

let askedForInvite = false
let begun = false
function begin() {
  if (begun) return
  begun = true
  if (pendingPerson) startQuiet()
  void loadFeed()
  if (pendingClip) void openLinkClip(pendingClip)
  startNotifications()
  startChats()
}

export function MiniPodApp() {
  const { style, tab, search, expanded, barHidden, sheets, newClip } = useApp()
  const pubkey = useAuth(s => s.pubkey)
  const unread = useNotifications(s => s.unread)
  const chatsUnheard = useChatsUnheard()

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
    const inv = peekPendingInvite()
    if (!inv || signingIn) return
    // Asked once: someone who closes it can look around first, and the invite still waits.
    if (!pubkey) { if (!askedForInvite) { askedForInvite = true; openSheet({ type: 'signIn', invitedBy: inv.from }) } return }
    const link = takePendingLink()
    if (!link) return
    useApp.getState().setTab('chats')
    openSheet({ type: 'linkInvite', link })
  }, [pubkey, signingIn])
  // An invite link: sign in first, then open the chat with that person.
  useEffect(() => {
    if (!pendingPerson) return
    if (!pubkey) { openSheet({ type: 'signIn', invitedBy: pendingPerson }); return }
    const person = pendingPerson
    pendingPerson = null
    if (person === pubkey) return
    useApp.getState().setTab('chats')
    openChat('person', person)
  }, [pubkey])

  const go = (t: Tab) => {
    if (t === 'profile' && !signedIn()) return openSheet({ type: 'signIn' })
    if (t === tab && t === 'listen') document.querySelector('.mp .scroll')?.scrollTo({ top: 0, behavior: 'smooth' })
    useApp.getState().setTab(t)
  }
  const chatOpen = !!useChats(s => s.open)
  const off = !!expanded || search || newClip || (tab === 'chats' && chatOpen)
  return (
    <div className="mp" data-style={style}>
      <BubblePaint />
      <div style={{ position: 'absolute', inset: 0 }} aria-hidden={sheets.length > 0 || off || undefined}>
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
        <nav className={cx('bottom', (off || (barHidden && tab === 'listen')) && 'off')} aria-label="MiniPod">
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
  const pushed = useRef(0)
  const ignore = useRef(0)
  useEffect(() => {
    if (depth > pushed.current) { history.pushState({ mp: depth }, ''); pushed.current = depth }
    else if (depth < pushed.current) {
      const back = pushed.current - depth
      pushed.current = depth
      ignore.current++
      history.go(-back)
    }
  }, [depth])
  useEffect(() => {
    const pop = () => {
      if (ignore.current) { ignore.current--; return }
      const s = useApp.getState()
      const open = s.sheets.length + (s.expanded ? 1 : 0) + (s.search ? 1 : 0)
      if (!open) return
      pushed.current = open - 1
      if (s.sheets.length) s.close()
      else if (s.search) s.set({ search: false })
      else s.set({ expanded: null })
    }
    window.addEventListener('popstate', pop)
    return () => window.removeEventListener('popstate', pop)
  }, [])
}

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
