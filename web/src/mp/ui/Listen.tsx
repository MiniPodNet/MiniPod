// The home screen: speech-bubble cards that play one after another. Mirrors iOS ListenView.
import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  ArrowUp, Ban, CircleCheck, Plus, EyeOff, Flag, Globe, Link2, Lock, Search, Share, SlidersHorizontal, Clapperboard, Sparkles, User, Users,
} from 'lucide-react'
import { isDefault, LANGUAGES, MORE_LANGUAGES, NEWS_DAYS, NO_FILTERS, RANGES, SORTS, TOPICS, topicsLabel, type Filters } from '../core/filters'
import { feedPlayer } from '../core/player'
import type { Clip } from '../core/posts'
import { openSheet, toast, useApp } from '../state/app'
import { signedIn, useAuth } from '../state/auth'
import { chooseFeeds, isVisible, loadFeed, loadMore, play, setFilters, setReplies, setSort, showNew, useFeed } from '../state/feed'
import { blocked, deleted, heard, hidden, reported, useList } from '../state/lists'
import { nameOf } from '../state/people'
import { FEEDS, type Feed } from '../state/source'
import { Card, LoadingCard, type Audience } from './Card'
import { replyToClip, useFriendActions } from './Chats'
import { expand, useClipActions } from './clipActions'
import { Circle, cx, Menu, Pill, Spinner, type MenuItem } from './kit'
import { Thread } from './Replies'
import { confirmBlock, copyLink, report, shareClip } from './share'
import { canMakeVideo, shareClipVideo } from './clipVideo'

const HEADER = 52, FILTERS = 60

export function Listen() {
  const { clips, currentId, status, hasMore, caughtUp, newCount, filters, feeds } = useFeed()
  const barHidden = useApp(s => s.barHidden)
  const [menu, setMenu] = useState<'feed' | 'topics' | 'time' | null>(null)
  const [more, setMore] = useState<Clip | null>(null)
  const scroller = useRef<HTMLDivElement>(null)
  const lastTouch = useRef(0)
  const anchor = useRef(0)
  const [pull, setPull] = useState(0)
  useList(heard)
  useList(blocked)
  useList(deleted)
  useList(hidden)
  useList(reported)

  const visible = clips.filter(isVisible)
  const onlyPicks = feeds.length === 1 && feeds[0] === 'miniPicks'
  const onMore = useCallback((c: Clip) => { setMenu(null); setMore(m => (m?.id === c.id ? null : c)) }, [])

  // The playing clip settles at the top; heard ones stay above it, a scroll up away. A list being
  // scrolled right now is left alone.
  const settle = useCallback((id: string, smooth: boolean) => {
    const box = scroller.current, card = document.getElementById(`clip-${id}`)
    if (!box || !card) return
    useApp.setState({ barHidden: false })
    const top = card.getBoundingClientRect().top - box.getBoundingClientRect().top + box.scrollTop - (HEADER + FILTERS + 8)
    box.scrollTo({ top: Math.max(0, top), behavior: smooth ? 'smooth' : 'auto' })
  }, [])
  const firstSettle = useRef(true)
  useEffect(() => {
    if (!currentId || caughtUp && feedPlayer.current.state === 'idle') return
    if (Date.now() - lastTouch.current < 2500) return
    const smooth = !firstSettle.current
    firstSettle.current = false
    const a = setTimeout(() => { if (Date.now() - lastTouch.current > 2500) settle(currentId, smooth) }, 150)
    return () => clearTimeout(a)
  }, [currentId, caughtUp, settle, status === 'loading'])

  const onScroll = () => {
    const box = scroller.current
    if (!box) return
    const y = box.scrollTop
    if (Date.now() - lastTouch.current < 1200) {
      if (y < 40) { if (barHidden) useApp.setState({ barHidden: false }); anchor.current = y }
      else if (Math.abs(y - anchor.current) >= 24) {
        const hide = y > anchor.current
        if (hide !== barHidden) useApp.setState({ barHidden: hide })
        anchor.current = y
      }
    } else anchor.current = y
    if (box.scrollHeight - y - box.clientHeight < 900) void loadMore()
  }
  const touched = () => { lastTouch.current = Date.now() }
  const tap = useCallback((id: string) => { lastTouch.current = 0; play(id) }, [])

  // Pull down to check for new clips.
  const pullStart = useRef<number | null>(null)

  useEffect(() => {
    // Wheel events never reach React as non-passive; a capture listener is enough to note browsing.
    const box = scroller.current
    if (!box) return
    const note = () => { lastTouch.current = Date.now() }
    box.addEventListener('wheel', note, { passive: true })
    return () => box.removeEventListener('wheel', note)
  }, [])

  return (
    <>
      <div
        ref={scroller} className="scroll" onScroll={onScroll} tabIndex={-1}
        onTouchStart={e => { touched(); pullStart.current = scroller.current?.scrollTop === 0 ? e.touches[0].clientY : null }}
        onTouchMove={e => {
          touched()
          if (pullStart.current !== null && (scroller.current?.scrollTop ?? 1) <= 0) setPull(Math.max(0, Math.min(90, (e.touches[0].clientY - pullStart.current) * 0.4)))
        }}
        onTouchEnd={() => { touched(); if (pull > 55) refresh(); setPull(0); pullStart.current = null }}
        style={{ paddingTop: `calc(${HEADER + FILTERS + 8}px + var(--safe-t))` }}
      >
        <div className="col" style={{ paddingBottom: visible.length ? '58vh' : 130 }}>
          {pull > 8 && <div className="dim" style={{ display: 'grid', placeItems: 'center', height: pull, opacity: pull / 60 }}><Spinner /></div>}
          {!clips.length && status === 'loading' ? <div aria-label="Loading clips">{[0, 1, 2, 3].map(i => <LoadingCard key={i} seed={i} />)}</div>
            : !visible.length ? <Empty any={clips.length > 0} filters={filters} failed={status === 'failed'} feeds={feeds} />
              : <>
                {caughtUp && <CaughtUp picks={onlyPicks} />}
                {visible.map(c => <FeedCard key={c.id} clip={c} current={c.id === currentId} isHeard={(caughtUp || c.id !== currentId) && heard.has(c)} onMore={onMore} onPlay={tap} />)}
                {status === 'more' ? <div className="dim" style={{ display: 'grid', placeItems: 'center', padding: 18 }}><Spinner /></div>
                  : !hasMore && (
                    <div className="center" style={{ padding: '28px 32px' }}>
                      <CircleCheck size={28} style={{ margin: '0 auto 8px', color: 'var(--icon)' }} />
                      <div style={{ fontWeight: 500 }}>You're caught up</div>
                      <div className="meta">That's everything for now. Pull down to check for new clips.</div>
                    </div>
                  )}
              </>}
        </div>
      </div>

      <header className="top" style={{ transform: barHidden ? `translateY(-${HEADER}px)` : undefined }}>
        <div className="col" style={{ position: 'relative' }}>
          <div className="topbar" style={{ opacity: barHidden ? 0 : 1, transition: 'opacity .2s' }}>
            <div className="side"><Circle icon={Search} label="Search" onClick={() => useApp.setState({ search: true })} /></div>
            <div className="side">
              <button type="button" className="plusbtn press" aria-label="New clip" onClick={() => (signedIn() ? useApp.setState({ newClip: true }) : openSheet({ type: 'signIn' }))}><Plus size={24} strokeWidth={2.4} /></button>
            </div>
          </div>
          <FilterRow menu={menu} setMenu={m => { setMore(null); useApp.setState({ barHidden: false }); setMenu(m) }} />
          {newCount > 0 && <button type="button" className="newpill press" onClick={() => { lastTouch.current = 0; showNew() }}><ArrowUp size={15} strokeWidth={2.6} /> {newCount} new</button>}
        </div>
      </header>

      {(menu || more) && <div className="veil" onClick={() => { setMenu(null); setMore(null) }} />}
      {menu && (
        <div className="col" style={{ position: 'absolute', left: 0, right: 0, top: `calc(${HEADER + FILTERS}px + var(--safe-t))`, bottom: 0, zIndex: 21, pointerEvents: 'none' }}>
          <div style={{ pointerEvents: 'auto' }}>
            {menu === 'feed' && <FeedMenu close={() => setMenu(null)} />}
            {menu === 'topics' && <TopicsMenu />}
            {menu === 'time' && <TimeMenu />}
          </div>
        </div>
      )}
      {more && <ShareMenu clip={more} close={() => setMore(null)} />}
    </>
  )

  function refresh() { void loadFeed() }
}

interface FeedCardProps { clip: Clip; current: boolean; isHeard: boolean; onMore: (c: Clip) => void; onPlay: (id: string) => void }
const FeedCard = memo(function FeedCard(p: FeedCardProps) { return p.clip.friends === undefined ? <PublicCard {...p} /> : <FriendCard {...p} /> })

/** A clip for Friends: answered in your private chat, and never reposted or shared. */
function FriendCard({ clip, current, isHeard, onPlay }: FeedCardProps) {
  const mine = useAuth(s => s.pubkey) === clip.pubkey
  const actions = useFriendActions(clip.id)
  const audience = useMemo<Audience>(() => ({ kind: 'friends', count: clip.friends ?? 0 }), [clip.friends])
  return <Card clip={clip} current={current} isHeard={isHeard} actions={actions} showFollow={false} audience={audience} onAudience={mine ? () => openSheet({ type: 'friends' }) : undefined}
    onReply={mine ? undefined : () => replyToClip(clip.id)} onPlay={() => onPlay(clip.id)} onExpand={() => expand(clip)} />
}

function PublicCard({ clip, current, isHeard, onMore, onPlay }: FeedCardProps) {
  const actions = useClipActions(clip, onMore)
  const open = useFeed(s => s.thread === clip.id)
  return <Card clip={clip} current={current} isHeard={isHeard} actions={actions} onPlay={() => onPlay(clip.id)} onExpand={() => expand(clip)} footer={open ? <Thread clip={clip} /> : undefined} />
}

function CaughtUp({ picks }: { picks: boolean }) {
  return (
    <div className="panel row" style={{ gap: 12, margin: '0 16px 12px 20px', borderRadius: 18 }}>
      <CircleCheck size={24} style={{ color: 'var(--accent)' }} />
      <div>
        <div style={{ fontSize: 15, fontWeight: 600 }}>{picks ? "You've heard every MiniPick" : "You've heard these clips"}</div>
        <div className="meta">{picks ? 'Replay any below, or add Global from the feed menu.' : 'Replay any below, or pull down to check for new ones.'}</div>
      </div>
    </div>
  )
}

function Empty({ any, filters, failed, feeds }: { any: boolean; filters: Filters; failed: boolean; feeds: Feed[] }) {
  const plain = isDefault(filters)
  const title = any ? (plain ? 'Nothing new here.' : 'Nothing matches these filters.') : failed ? "Couldn't load the feed" : 'Nothing here yet'
  const text = any ? (plain ? `News older than ${NEWS_DAYS} days leaves the feeds.` : 'Only clips loaded so far are filtered. Clear the filters to hear more.')
    : failed ? "MiniPod couldn't reach any relay. Check your connection." : feeds.includes('following') ? 'Clips from people you follow show up here.' : ''
  return (
    <div className="center stack" style={{ alignItems: 'center', gap: 14, padding: '80px 32px' }}>
      <div style={{ fontSize: 16.5, fontWeight: 500 }}>{title}</div>
      {text && <div className="meta">{text}</div>}
      <button type="button" className="glass press" style={{ height: 42, padding: '0 18px', borderRadius: 21, fontSize: 15 }}
        onClick={() => { if (any && !plain) { setFilters(NO_FILTERS); setSort('newest') } else void loadFeed() }}>{any && !plain ? 'Clear filters' : 'Try again'}</button>
    </div>
  )
}

// MARK: Pills and menus

function FilterRow({ menu, setMenu }: { menu: string | null; setMenu: (m: 'feed' | 'topics' | 'time' | null) => void }) {
  const { feeds, filters, sort } = useFeed()
  const names = FEEDS.filter(f => feeds.includes(f.id)).map(f => f.title)
  const time = filters.range === 'any' ? SORTS.find(s => s.id === sort)!.label : RANGES.find(r => r.id === filters.range)!.short
  const topics = topicsLabel(filters)
  const t = (m: 'feed' | 'topics' | 'time') => setMenu(menu === m ? null : m)
  return (
    <div className="filters">
      <Pill label={names.length > 1 ? `${names[0]} +${names.length - 1}` : names[0]} title={`Feeds: ${names.join(', ')}`} on={menu === 'feed'} onClick={() => t('feed')} />
      <Pill label={topics} title={`Topics and language: ${topics}`} on={menu === 'topics' || topics !== 'Topics'} onClick={() => t('topics')} />
      <Pill label={time} title={`Time: ${time}`} on={menu === 'time' || sort !== 'newest' || filters.range !== 'any'} onClick={() => t('time')} />
    </div>
  )
}

function FeedMenu({ close }: { close: () => void }) {
  const { feeds, replies } = useFeed()
  useAuth(s => s.pubkey)
  const icons = { miniPicks: Sparkles, following: User, global: Globe }
  const ask = (f: Feed) => { if (f === 'following' && !signedIn()) { close(); openSheet({ type: 'signIn' }); return true } return false }
  const soon = (what: string) => () => toast(`${what} coming soon`)
  const items: (MenuItem | null)[] = [
    ...FEEDS.map(({ id, title }): MenuItem => ({
      id, label: title, icon: icons[id], mix: feeds.includes(id),
      // The name switches to just that feed; the circle mixes feeds, and the menu stays open.
      run: () => { close(); if (!ask(id) && !(feeds.length === 1 && feeds[0] === id)) chooseFeeds([id]) },
      onMix: () => {
        if (ask(id)) return
        const next = feeds.includes(id) ? feeds.filter(f => f !== id) : [...feeds, id]
        if (!next.length) return toast('Keep at least one feed on')
        chooseFeeds(FEEDS.map(f => f.id).filter(f => next.includes(f)))
      },
    })),
    { id: 'private', label: 'Private', icon: Lock, soon: true, run: soon('Private voice notes are') },
    { id: 'groups', label: 'Groups', icon: Users, soon: true, run: soon('Groups are') },
    { id: 'custom', label: 'Custom', icon: SlidersHorizontal, soon: true, run: soon('Custom is') },
    null,
    { id: 'replies', label: 'Include replies', toggle: replies, run: () => setReplies(!replies) },
  ]
  return <Menu label="Feeds" items={items} style={{ left: 16, width: 270 }} />
}

function TopicsMenu() {
  const filters = useFeed(s => s.filters)
  const [open, setOpen] = useState('')
  const [all, setAll] = useState(false)
  const languages = [...LANGUAGES, ...(all || filters.languages.some(c => MORE_LANGUAGES.some(m => m.code === c)) ? MORE_LANGUAGES : [])]
  const topic = TOPICS.find(t => t.name === open)
  const tapTopic = (name: string) => {
    const on = filters.topics.includes(name)
    if (on && open === name) {
      const subs = { ...filters.subs }
      delete subs[name]
      setFilters({ ...filters, topics: filters.topics.filter(t => t !== name), subs })
      setOpen('')
    } else {
      if (!on) setFilters({ ...filters, topics: [...filters.topics, name] })
      setOpen(name)
    }
  }
  const tapSub = (sub: string) => {
    const now = filters.subs[open] ?? []
    setFilters({
      ...filters, topics: filters.topics.includes(open) ? filters.topics : [...filters.topics, open],
      subs: { ...filters.subs, [open]: now.includes(sub) ? now.filter(s => s !== sub) : [...now, sub] },
    })
  }
  return (
    <div className="menu glass stack" style={{ left: 16, right: 16, padding: 14, gap: 10 }} role="group" aria-label="Topics and language">
      <div className="row"><span className="cap grow">Topics</span>
        {filters.topics.length > 0 && <button type="button" className="textlink" style={{ fontSize: 13, fontWeight: 600 }} onClick={() => { setFilters({ ...filters, topics: [], subs: {} }); setOpen('') }}>Clear</button>}
      </div>
      <div className="chips" style={{ gap: 8 }}>
        {TOPICS.map(t => {
          const n = filters.subs[t.name]?.length ?? 0
          const on = filters.topics.includes(t.name)
          return <button key={t.name} type="button" className={cx('chip big press', on && 'on')} aria-pressed={on} aria-expanded={open === t.name} onClick={() => tapTopic(t.name)}>{n ? `${t.name} · ${n}` : t.name}</button>
        })}
      </div>
      {topic && (
        <div style={{ padding: 12, borderRadius: 16, background: 'var(--glass-on)' }}>
          <div className="meta" style={{ marginBottom: 8, fontWeight: 500 }}>In {open}</div>
          <div className="chips">{topic.subs.map(s => { const on = !!filters.subs[open]?.includes(s); return <button key={s} type="button" className={cx('chip press', on && 'on')} aria-pressed={on} onClick={() => tapSub(s)}>{s}</button> })}</div>
        </div>
      )}
      <hr style={{ margin: '2px 0' }} />
      <span className="cap">Language</span>
      <div className="chips">
        <button type="button" className={cx('chip press', !filters.languages.length && 'on')} aria-pressed={!filters.languages.length} onClick={() => setFilters({ ...filters, languages: [] })}>Any</button>
        {languages.map(l => {
          const on = filters.languages.includes(l.code)
          return <button key={l.code} type="button" lang={l.code} className={cx('chip press', on && 'on')} aria-pressed={on} onClick={() => setFilters({ ...filters, languages: on ? filters.languages.filter(c => c !== l.code) : [...filters.languages, l.code] })}>{l.name}</button>
        })}
        <button type="button" className="chip press" onClick={() => setAll(!all)}>{all ? 'Fewer' : 'More…'}</button>
      </div>
    </div>
  )
}

function TimeMenu() {
  const { sort, filters } = useFeed()
  // Under its own pill, wherever that is on this screen.
  const [left] = useState(() => {
    const row = document.querySelector('.mp .filters'), pill = row?.lastElementChild
    return row && pill ? Math.max(16, pill.getBoundingClientRect().left - row.getBoundingClientRect().left) : 16
  })
  return (
    <div className="menu glass" style={{ left: `min(${left}px, calc(100% - 246px))`, width: 230 }} role="menu" aria-label="Time">
      <div className="cap in">Sort</div>
      {SORTS.map(s => <TimeItem key={s.id} label={s.label} on={sort === s.id} run={() => setSort(s.id)} />)}
      <hr />
      <div className="cap in">From</div>
      {RANGES.map(r => <TimeItem key={r.id} label={r.label} on={filters.range === r.id} run={() => setFilters({ ...filters, range: r.id })} />)}
    </div>
  )
}
function TimeItem({ label, on, run }: { label: string; on: boolean; run: () => void }) {
  return <button type="button" role="menuitemradio" aria-checked={on} className="item hov" onClick={run}><span className="grow">{label}</span>{on && <CircleCheck size={18} />}</button>
}

export function ShareMenu({ clip, close, above = 96 }: { clip: Clip; close: () => void; above?: number }) {
  const me = useAuth(s => s.pubkey)
  const name = nameOf(clip.pubkey, clip.name)
  const then = (f: () => void) => () => { close(); f() }
  const items: MenuItem[] = [
    { id: 'share', label: 'Share', icon: Share, run: then(() => void shareClip(clip)) },
    { id: 'copy', label: 'Copy link', icon: Link2, run: then(() => void copyLink(clip)) },
    // A video plays inside chat apps and stories, where a link shows only a picture. Not for Friends clips: their sound is private.
    ...(clip.friends === undefined && canMakeVideo() ? [{ id: 'video', label: 'Share as video', icon: Clapperboard, run: then(() => void shareClipVideo(clip)) }] : []),
    { id: 'hide', label: 'Not interested', icon: EyeOff, run: then(() => { hidden.add(clip.id); useApp.setState({ expanded: null }); toast("Hidden. You'll see less like this") }) },
  ]
  if (clip.pubkey !== me) items.push(
    { id: 'block', label: `Block ${name}`, icon: Ban, bad: true, run: then(() => confirmBlock(clip.pubkey, name, () => useApp.setState({ expanded: null }))) },
    { id: 'report', label: 'Report', icon: Flag, bad: true, run: then(() => report(clip.pubkey, name, clip.id, () => useApp.setState({ expanded: null }))) },
  )
  return (
    <div className="col" style={{ position: 'absolute', left: 0, right: 0, bottom: 0, zIndex: 35, height: 0 }}>
      <div style={{ position: 'relative' }}><Menu label="Share and more" items={items} style={{ right: 16, width: 250, bottom: `calc(${above}px + var(--safe-b))`, maxHeight: 'none' }} /></div>
    </div>
  )
}

