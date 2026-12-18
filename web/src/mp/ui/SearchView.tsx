// Search: people, topics, hashtags and clips. Mirrors iOS MPSearchView.
import { useEffect, useRef, useState } from 'react'
import { CircleX, Search as SearchIcon } from 'lucide-react'
import { NO_FILTERS, TOPICS } from '../core/filters'
import { age, pubkeyFrom, shortNpub } from '../core/nostr'
import { titleOf, type Clip } from '../core/posts'
import { toast, useApp } from '../state/app'
import { play, playClip, setFilters, useFeed } from '../state/feed'
import { isGone } from '../state/lists'
import { fetchProfile, nameOf, profileOf, resolveNip05, searchPeople, usePerson, want, type Profile } from '../state/people'
import { fetchCounts, withCounts } from '../state/social'
import { searchClips } from '../state/source'
import { openPerson } from './clipActions'
import { Avatar, CountsLine, Note, Spinner } from './kit'

export function SearchView() {
  const [query, setQuery] = useState('')
  const [people, setPeople] = useState<Profile[]>([])
  const [found, setFound] = useState<Clip[]>([])
  const [busy, setBusy] = useState(false)
  const [searched, setSearched] = useState(false)
  const loaded = useFeed(s => s.clips)
  const run = useRef(0)
  const input = useRef<HTMLInputElement>(null)
  const close = () => useApp.setState({ search: false })

  useEffect(() => {
    input.current?.focus()
    const ask = (e: Event) => setQuery((e as CustomEvent<string>).detail)
    window.addEventListener('mp-search', ask)
    return () => window.removeEventListener('mp-search', ask)
  }, [])

  useEffect(() => {
    const text = query.trim()
    const mine = ++run.current
    if (text.length < 2) { setPeople([]); setFound([]); setBusy(false); setSearched(false); return }
    const timer = setTimeout(async () => {
      setBusy(true); setSearched(true); setPeople([]); setFound([])
      const here = () => mine === run.current
      const key = pubkeyFrom(text) ?? (text.includes('@') ? await resolveNip05(text) : null)
      if (!here()) return
      if (key) {
        const p = await fetchProfile(key)
        if (here()) { setPeople([p ?? { pubkey: key, name: '', at: 0 }]); setBusy(false) }
        return
      }
      // People appear as soon as they're found; clips fill in after.
      if (!text.startsWith('#')) void searchPeople(text).then(p => { if (here()) setPeople(p) })
      const clips = await searchClips(text)
      if (!here()) return
      setFound(clips)
      setBusy(false)
      want(clips.map(c => c.pubkey))
      const counts = await fetchCounts(clips.slice(0, 24).map(c => c.id))
      if (here()) setFound(l => l.map(c => withCounts(c, counts.get(c.id))))
    }, 450)
    return () => clearTimeout(timer)
  }, [query])

  const word = query.trim().toLowerCase().replace(/^#+/, '')
  const once = (clips: Clip[]) => { const seen = new Set<string>(); return clips.filter(c => !seen.has(c.pubkey) && seen.add(c.pubkey)) }
  const topics = word ? TOPICS.flatMap(t => [t.name, ...t.subs]).filter(t => t.toLowerCase().includes(word)) : TOPICS.map(t => t.name)
  const local = word ? loaded.filter(c => !isGone(c) && `${c.title} ${nameOf(c.pubkey, c.name)} ${c.tags.join(' ')}`.toLowerCase().includes(word)) : []
  const localPeople = word ? once(loaded).filter(c => nameOf(c.pubkey, c.name).toLowerCase().includes(word)).slice(0, 4) : once(loaded).slice(0, 4)
  const remote = found.filter(c => !isGone(c) && !local.some(l => l.id === c.id))
  const others = people.filter(p => !localPeople.some(l => l.pubkey === p.pubkey)).slice(0, 6)

  const topic = (name: string) => {
    const parent = TOPICS.find(t => t.name === name || t.subs.includes(name))
    if (!parent) return
    setFilters({ ...NO_FILTERS, topics: [parent.name], subs: parent.name === name ? {} : { [parent.name]: [name] } })
    useApp.getState().setTab('listen')
    close()
    toast(`Showing ${name}`)
  }
  const open = (clip: Clip) => {
    close()
    // In the cassette at the top of Home, like a clip from the feed.
    useApp.getState().setTab('listen')
    if (loaded.some(c => c.id === clip.id)) play(clip.id); else playClip(clip)
  }
  const nothing = word && searched && !busy && !localPeople.length && !others.length && !topics.length && !local.length && !remote.length

  return (
    <div style={{ position: 'absolute', inset: 0, zIndex: 25, background: 'var(--bg)' }} role="dialog" aria-modal="true" aria-label="Search" onKeyDown={e => { if (e.key === 'Escape') close() }}>
      <div className="col stack" style={{ height: '100%', padding: 'calc(8px + var(--safe-t)) 16px 0' }}>
        <div className="row" style={{ gap: 10 }}>
          <div className="glass row grow" style={{ gap: 8, height: 46, borderRadius: 23, padding: '0 14px', boxShadow: 'none' }}>
            <SearchIcon size={18} className="dim" />
            <input ref={input} value={query} onChange={e => setQuery(e.target.value)} placeholder="Names, npub, #hashtags, topics" aria-label="Search people, topics and clips" autoCapitalize="none" autoCorrect="off" spellCheck={false} enterKeyHint="search" style={{ outline: 'none', height: 44 }} />
            {query && <button type="button" aria-label="Clear search" className="dim" style={{ width: 36, height: 44, display: 'grid', placeItems: 'center', marginRight: -8 }} onClick={() => { setQuery(''); input.current?.focus() }}><CircleX size={18} /></button>}
          </div>
          <button type="button" style={{ minHeight: 44 }} onClick={close}>Cancel</button>
        </div>
        <div className="grow" style={{ overflowY: 'auto', padding: '14px 0 40px', scrollbarWidth: 'none' }}>
          {!word && <><Head text="Topics" /><Topics names={topics} run={topic} /></>}
          {(localPeople.length > 0 || others.length > 0) && <Head text="People" />}
          {localPeople.map(c => <PersonRow key={c.pubkey} pubkey={c.pubkey} fallback={c.name} />)}
          {others.map(p => <PersonRow key={p.pubkey} pubkey={p.pubkey} fallback={p.name} />)}
          {word && (topics.length > 0 || (!/\s/.test(word) && !word.startsWith('npub'))) && <>
            <Head text="Topics and hashtags" />
            <div className="chips">
              {!/\s/.test(word) && !query.trim().startsWith('#') && <button type="button" className="chip on press" style={{ fontWeight: 600 }} onClick={() => setQuery('#' + word)}>#{word}</button>}
              {topics.map(t => <button key={t} type="button" className="chip press" onClick={() => topic(t)}>{t}</button>)}
            </div>
          </>}
          {(local.length > 0 || remote.length > 0) && <Head text="Clips" />}
          {[...local.slice(0, 8), ...remote.slice(0, 16)].map(c => <ClipRow key={c.id} clip={c} open={() => open(c)} />)}
          {busy && <div className="row meta" style={{ justifyContent: 'center', gap: 10, padding: 14 }}><Spinner /> Searching relays…</div>}
          {nothing && <Note>No results. Try another word.</Note>}
        </div>
      </div>
    </div>
  )
}

const Head = ({ text }: { text: string }) => <h2 className="cap" style={{ padding: '12px 2px 8px' }}>{text}</h2>
const Topics = ({ names, run }: { names: string[]; run: (n: string) => void }) => <div className="chips">{names.map(n => <button key={n} type="button" className="chip press" onClick={() => run(n)}>{n}</button>)}</div>

const rowStyle = { width: '100%', gap: 12, padding: '6px 12px', minHeight: 56, marginBottom: 6, borderRadius: 18 }
function PersonRow({ pubkey, fallback }: { pubkey: string; fallback?: string }) {
  const { name, avatar, profile } = usePerson(pubkey, { name: fallback })
  return (
    <button type="button" className="panel row press" style={rowStyle} onClick={() => openPerson(pubkey, name, avatar)}>
      <Avatar name={name} src={avatar} /><span className="grow"><span className="one" dir="auto" style={{ display: 'block', fontSize: 15.5, fontWeight: 500 }}>{name}</span><span className="meta one" style={{ display: 'block' }}>{profile?.nip05 || shortNpub(pubkey)}</span></span>
    </button>
  )
}
function ClipRow({ clip, open }: { clip: Clip; open: () => void }) {
  const { name, avatar } = usePerson(clip.pubkey, { name: profileOf(clip.pubkey)?.name })
  return (
    <button type="button" className="panel row press" style={rowStyle} onClick={open}>
      <Avatar name={name} src={avatar} /><span className="grow"><span className="one" dir="auto" style={{ display: 'block', fontSize: 15.5, fontWeight: 500 }}>{titleOf(clip)}</span><span className="meta one" style={{ display: 'block' }}>{name} · {age(clip.timestamp)}</span><CountsLine clip={clip} /></span>
    </button>
  )
}
