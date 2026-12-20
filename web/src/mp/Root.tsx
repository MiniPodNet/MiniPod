// Which page to show. Someone new at minipod.net sees the front page; everyone else, the installed
// app and /app go straight to listening. Shared clips and the legal pages have their own addresses.
import { Component, lazy, Suspense, useEffect, useState, type ReactNode } from 'react'
import { load, save } from './core/storage'
import { feedPlayer } from './core/player'
import { useApp } from './state/app'
import { Landing } from './ui/Landing'
import './ui/mp.css'

const MiniPodApp = lazy(() => import('./ui/App').then(m => ({ default: m.MiniPodApp })))
const ClipPage = lazy(() => import('./ui/ClipPage').then(m => ({ default: m.ClipPage })))
const InvitePage = lazy(() => import('./ui/InvitePage').then(m => ({ default: m.InvitePage })))
const LinkInvitePage = lazy(() => import('./ui/LinkInvite').then(m => ({ default: m.LinkInvitePage })))
const LegalPage = lazy(() => import('./ui/LegalPage').then(m => ({ default: m.LegalPage })))

const OPENED = 'mp.opened'
const installed = () => matchMedia('(display-mode: standalone)').matches || (navigator as { standalone?: boolean }).standalone === true
const signedIn = () => load<unknown[]>('nostr_logins', []).length > 0
/** Opened the web app before, in this version or an earlier one. */
const knownVisitor = () => load(OPENED, false) || signedIn() || load<unknown[]>('minipod.minipicks.listened.ids.v1', []).length > 0

type Page = { kind: 'landing' | 'app' } | { kind: 'clip' | 'invite' | 'link'; id: string } | { kind: 'legal'; page: 'terms' | 'privacy' | 'community' }
function pageFor(path: string): Page {
  const clean = path.replace(/\/+$/, '') || '/'
  if (clean.startsWith('/clip/')) { try { return { kind: 'clip', id: decodeURIComponent(clean.slice(6)) } } catch { return { kind: 'clip', id: '' } } }
  if (clean === '/terms' || clean === '/privacy' || clean === '/community') return { kind: 'legal', page: clean.slice(1) as 'terms' }
  if (clean === '/welcome') return { kind: 'landing' }
  // An invite (/u/npub…): someone signed in here goes straight to a chat with that person (App.tsx
  // reads the address). Anyone else first sees who invited them.
  if (clean.startsWith('/u/') && !installed() && !signedIn()) { try { return { kind: 'invite', id: decodeURIComponent(clean.slice(3)) } } catch { return { kind: 'invite', id: '' } } }
  // An invite link with a note or a group (/i/npub…#…): the same, but the whole address matters.
  if (clean.startsWith('/i/') && !installed() && !signedIn()) return { kind: 'link', id: location.href }
  if (clean === '/app' || clean.startsWith('/u/') || clean.startsWith('/i/') || installed() || knownVisitor()) return { kind: 'app' }
  return { kind: 'landing' }
}

/** If a screen breaks, say so and offer a way back, instead of a blank page. */
class Safe extends Component<{ children: ReactNode }, { broken: boolean }> {
  state = { broken: false }
  static getDerivedStateFromError() { return { broken: true } }
  render() {
    if (!this.state.broken) return this.props.children
    return (
      <div className="mp" data-style={useApp.getState().style}>
        <div className="stack center" style={{ height: '100%', alignItems: 'center', justifyContent: 'center', gap: 14, padding: 32 }}>
          <div style={{ fontSize: 18, fontWeight: 600 }}>Something went wrong</div>
          <p className="dim">Your account and drafts are safe in this browser.</p>
          <button type="button" className="btn main press" style={{ width: 'auto', padding: '0 28px' }} onClick={() => location.reload()}>Reload MiniPod</button>
        </div>
      </div>
    )
  }
}

const Blank = () => <div className="mp" data-style={useApp.getState().style} />

export function Root() {
  const [page, setPage] = useState<Page>(() => pageFor(location.pathname))
  useEffect(() => {
    // Back from the app to the front page it was opened from.
    const pop = () => {
      const s = useApp.getState()
      if (!s.sheets.length && !s.expanded && !s.search && location.pathname === '/welcome') { feedPlayer.pause(); setPage({ kind: 'landing' }) }
      else if (location.pathname === '/app') setPage(p => (p.kind === 'landing' ? { kind: 'app' } : p))
    }
    addEventListener('popstate', pop)
    return () => removeEventListener('popstate', pop)
  }, [])
  useEffect(() => { if (page.kind === 'app') save(OPENED, true) }, [page.kind])
  useEffect(() => {
    // Fetched ahead, so "Open MiniPod" opens at once and may start playing: it was a tap.
    if (page.kind === 'landing') void import('./ui/App')
  }, [page.kind])

  return (
    <Safe><Suspense fallback={<Blank />}>
      {page.kind === 'landing' ? <Landing onOpen={() => {
        if (location.pathname !== '/welcome') history.replaceState({}, '', '/welcome')
        history.pushState({}, '', '/app')
        setPage({ kind: 'app' })
      }} />
        : page.kind === 'link' ? <LinkInvitePage link={page.id} onOpen={() => setPage({ kind: 'app' })} />
        : page.kind === 'invite' ? <InvitePage identifier={page.id} onOpen={() => setPage({ kind: 'app' })} />
        : page.kind === 'clip' ? <ClipPage identifier={page.id} /> : page.kind === 'legal' ? <LegalPage page={page.page} /> : <MiniPodApp />}
    </Suspense></Safe>
  )
}
