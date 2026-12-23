// The open clip fills the screen. Swipe up for the next, down for the one before; when a clip ends
// it moves on by itself. Mirrors iOS MPExpandedView.
import { useCallback, useEffect, useRef, useState } from 'react'
import { ChevronDown, Globe, Lock, Mic, Pause, Play } from 'lucide-react'
import { age, clock } from '../core/nostr'
import { feedPlayer, usePlayer, usePlaying, type Player } from '../core/player'
import { ONLY_ME, titleOf, type Clip } from '../core/posts'
import { openSheet, useApp } from '../state/app'
import { useAuth } from '../state/auth'
import { isVisible, needsAccount, play, skip, useFeed } from '../state/feed'
import { usePerson } from '../state/people'
import { replyToClip, useFriendActions } from './Chats'
import { openPerson, useClipActions } from './clipActions'
import { ActionButton, Avatar, Circle, seedOf, Wave, type Action } from './kit'
import { ShareMenu } from './Listen'

/** The full view over the feed: follows playback and pages between clips. */
export function FeedExpanded() {
  const open = useApp(s => s.expanded)
  const currentId = useFeed(s => s.currentId)
  const live = useFeed(s => s.clips.find(c => c.id === open?.id))
  const last = useRef(currentId)
  const [dir, setDir] = useState<'' | 'up' | 'down'>('')
  const [more, setMore] = useState<Clip | null>(null)
  const clip = live ?? open
  const privately = useFriendActions(open?.friends === undefined ? '' : open.id)
  const mine = useAuth(s => s.pubkey) === clip?.pubkey

  useEffect(() => {
    // The clip on show was the playing one, and playback moved on.
    if (open && open.id === last.current && currentId !== open.id) {
      const next = useFeed.getState().clips.find(c => c.id === currentId)
      if (next) { setDir('up'); useApp.setState({ expanded: next }) }
    }
    last.current = currentId
  }, [currentId, open])

  const page = useCallback((step: 1 | -1) => {
    const now = useApp.getState().expanded
    if (!now) return
    const list = useFeed.getState().clips.filter(isVisible)
    const at = list.findIndex(c => c.id === now.id)
    if (at < 0) return
    if (useFeed.getState().currentId !== now.id) useFeed.setState({ currentId: now.id })
    const next = skip(step)
    if (!next) return
    setDir(step > 0 ? 'up' : 'down')
    last.current = next.id
    useApp.setState({ expanded: next })
  }, [])

  if (!clip) return null
  return (
    <FullClip
      key={clip.id} clip={clip} dir={dir} player={feedPlayer} onPage={page}
      onClose={() => { setDir(''); useApp.setState({ expanded: null }) }}
      onPlay={() => (live ? play(clip.id) : feedPlayer.current.key === clip.id ? feedPlayer.toggle() : feedPlayer.load(clip.id, clip.audioUrl))}
      onMore={setMore} {...(clip.friends === undefined ? {} : { actions: privately, onReply: mine ? null : () => replyToClip(clip.id) })}
    >
      {more && <><div className="veil" onClick={() => setMore(null)} /><ShareMenu clip={more} close={() => setMore(null)} above={110} /></>}
    </FullClip>
  )
}

export function FullClip({ clip, dir, player, actions, onReply = () => needsAccount(() => openSheet({ type: 'reply', clip })), onPage, onClose, onPlay, onMore, children }: {
  clip: Clip; dir: string; player: Player; actions?: Action[]; /** Null hides the mic. */ onReply?: (() => void) | null; onPage?: (step: 1 | -1) => void
  onClose: () => void; onPlay: () => void; onMore: (c: Clip) => void; children?: React.ReactNode
}) {
  const { name, avatar } = usePerson(clip.pubkey, { name: clip.name, avatar: clip.avatar })
  const all = useClipActions(clip, onMore, true)
  const box = useRef<HTMLDivElement>(null)
  const from = useRef<{ x: number; y: number; inText: boolean } | null>(null)
  const [drag, setDrag] = useState(0)
  const wheelLock = useRef(0)

  useEffect(() => {
    const before = document.activeElement as HTMLElement | null
    box.current?.focus({ preventScroll: true })
    return () => before?.focus?.({ preventScroll: true })
  }, [])

  const description = clip.tags.length ? clip.description.replace(/(^|\s)#[\p{L}\p{N}_]+/gu, '').trim() : clip.description
  const end = (y: number) => {
    const f = from.current
    from.current = null
    setDrag(0)
    if (!f || !onPage) return
    if (y < -80) onPage(1)
    else if (y > 80) onPage(-1)
  }
  return (
    <div
      ref={box} className="full" style={dir ? { animation: 'none' } : undefined} role="dialog" aria-modal="true" aria-label={titleOf(clip)} tabIndex={-1}
      onKeyDown={e => {
        if (e.key === 'Escape') onClose()
        else if (e.key === 'ArrowDown') { e.preventDefault(); onPage?.(1) }
        else if (e.key === 'ArrowUp') { e.preventDefault(); onPage?.(-1) }
        else if (e.key === ' ' && e.target === box.current) { e.preventDefault(); onPlay() }
      }}
      onPointerDown={e => { if (!(e.target as HTMLElement).closest('.menu')) from.current = { x: e.clientX, y: e.clientY, inText: !!(e.target as HTMLElement).closest('[data-text]') } }}
      onPointerMove={e => {
        const f = from.current
        if (!f || !onPage || !e.buttons) return
        const dy = e.clientY - f.y
        // Long text scrolls first; the page moves once there's nothing left to scroll.
        if (f.inText) { const t = box.current?.querySelector<HTMLElement>('[data-text]'); if (t && t.scrollHeight > t.clientHeight + 4) return }
        if (Math.abs(dy) > Math.abs(e.clientX - f.x)) setDrag(dy * 0.45)
      }}
      onPointerUp={e => end(drag ? e.clientY - (from.current?.y ?? e.clientY) : 0)}
      onPointerCancel={() => end(0)}
      onWheel={e => {
        if (!onPage || Date.now() < wheelLock.current || Math.abs(e.deltaY) < 24) return
        const t = (e.target as HTMLElement).closest<HTMLElement>('[data-text]')
        if (t && t.scrollHeight > t.clientHeight + 4) return
        wheelLock.current = Date.now() + 700
        onPage(e.deltaY > 0 ? 1 : -1)
      }}
    >
      <div key={clip.id} className={`fullpage ${dir}`} style={drag ? { transform: `translateY(${drag}px)`, animation: 'none' } : undefined}>
        <div className="row" style={{ justifyContent: 'space-between', minHeight: 56 }}>
          <Circle icon={ChevronDown} label="Close" size={46} onClick={onClose} />
          <span className="row meta" style={{ gap: 4 }}>{clip.friends === undefined ? <><Globe size={14} /> Public</> : <><Lock size={14} style={{ color: 'var(--signal)' }} /> {clip.friends === ONLY_ME ? 'Only me' : clip.friends ? `Friends · ${clip.friends}` : 'Friends'}</>}</span>
        </div>
        <BigWave clip={clip} player={player} onPlay={onPlay} />
        <div className="row fullmid" style={{ flex: 1, minHeight: 0, alignItems: 'flex-end', gap: 8 }}>
          <div className="grow sel" data-text style={{ alignSelf: 'flex-start', width: '100%', maxHeight: '100%', overflowY: 'auto', scrollbarWidth: 'none', touchAction: 'pan-y' }}>
            <h1 dir="auto" style={{ fontSize: 26, fontWeight: 600, lineHeight: 1.2 }}>{titleOf(clip)}</h1>
            {description && <p className="dim" dir="auto" style={{ marginTop: 10, lineHeight: 1.45, overflowWrap: 'anywhere' }}>{description}</p>}
            {clip.tags.length > 0 && (
              <div className="chips" style={{ marginTop: 12 }}>
                {clip.tags.slice(0, 8).map(t => <button key={t} type="button" className="chip press" style={{ fontWeight: 600 }} onClick={() => { onClose(); useApp.setState({ search: true }); window.dispatchEvent(new CustomEvent('mp-search', { detail: '#' + t })) }}>#{t}</button>)}
              </div>
            )}
          </div>
          <div className="rail">{(actions ?? all).map(a => <ActionButton key={a.id} a={a} size={23} />)}</div>
        </div>
        <div className="row" style={{ gap: 12, paddingTop: 14 }}>
          <button type="button" className="press" aria-label={`${name}'s profile`} onClick={() => openPerson(clip.pubkey, name, avatar)}><Avatar name={name} src={avatar} /></button>
          <div className="grow"><div className="one" style={{ fontSize: 17, fontWeight: 600 }}>{name}</div><TimeText clip={clip} player={player} /></div>
          <BigPlay clip={clip} player={player} onPlay={onPlay} />
          {onReply && <button type="button" className="circle glass press" style={{ width: 62, height: 62 }} aria-label="Reply with your voice" onClick={onReply}><Mic size={26} strokeWidth={1.9} /></button>}
        </div>
      </div>
      {children}
    </div>
  )
}

function BigWave({ clip, player, onPlay }: { clip: Clip; player: Player; onPlay: () => void }) {
  const v = usePlayer(player)
  const on = v.key === clip.id
  return <div style={{ padding: '8px 0' }}><Wave seed={seedOf(clip.id)} bar={2.4} gap={3} height={Math.min(190, window.innerHeight * (window.innerHeight < 520 ? 0.16 : 0.24))} progress={on && v.duration ? v.time / v.duration : 0} onSeek={f => (on ? player.seek(f) : onPlay())} /></div>
}
function TimeText({ clip, player }: { clip: Clip; player: Player }) {
  const v = usePlayer(player)
  const on = v.key === clip.id
  const length = clip.duration || (on ? v.duration : 0)
  return <div className="meta num">{!length ? age(clip.timestamp) : on && v.duration ? `${clock(v.time)} / ${clock(length)}` : `${clock(length)} · ${age(clip.timestamp)}`}</div>
}
function BigPlay({ clip, player, onPlay }: { clip: Clip; player: Player; onPlay: () => void }) {
  const { playing } = usePlaying(player, clip.id)
  return <button type="button" className="bigplay press" aria-label={playing ? 'Pause' : 'Play'} onClick={onPlay}>{playing ? <Pause size={27} fill="currentColor" strokeWidth={0} /> : <Play size={27} fill="currentColor" strokeWidth={0} style={{ marginLeft: 3 }} />}</button>
}
