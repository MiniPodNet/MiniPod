// The people who hear the clips you send to Friends: who's on the list, invite someone new, or pick
// from people you already follow. Opened from Speak and from Profile. Mirrors iOS MPFriendsView.swift
// and Android MPFriends.kt.
import { useEffect, useState } from 'react'
import { Plus, Share, X } from 'lucide-react'
import { pubkeyFrom } from '../core/nostr'
import { openSheet, toast, useApp } from '../state/app'
import { useAuth } from '../state/auth'
import { conversations, useChats } from '../state/chats'
import { addFriends, FRIENDS_FULL, FRIENDS_LIMIT, removeFriend, useFriends } from '../state/friends'
import { blocked, useList } from '../state/lists'
import { nameOf, profileOf, searchPeople, usePerson, want, type Profile } from '../state/people'
import { useSocial } from '../state/social'
import { chatName, shareInvite } from './Chats'
import { Avatar, cx, Spinner } from './kit'
import { Sheet } from './Sheet'

function PersonText({ pubkey, name, note }: { pubkey: string; name: string; note?: string }) {
  const under = note ?? profileOf(pubkey)?.nip05
  return <span className="grow stack" style={{ textAlign: 'left', gap: 2, minWidth: 0 }}><b className="one" dir="auto">{name}</b>{under && <span className="dim one" style={{ fontSize: 13.5 }}>{under}</span>}</span>
}

export function FriendsSheet() {
  const { friends, saving } = useFriends()
  useList(blocked)
  useEffect(() => { want(friends) }, [friends])
  return (
    <Sheet title={friends.length ? `Friends · ${friends.length}` : 'Friends'} done="Done">
      <div className="stack" style={{ gap: 14, padding: '4px 2px 30px' }}>
        <p className="dim" style={{ fontSize: 15.5 }}>Only they hear the clips you send to Friends. Nobody is told when you add or remove them.</p>
        <button type="button" className="btn signal press" onClick={() => openSheet({ type: 'addFriends' })}><Plus size={18} strokeWidth={2.6} /> Add friends</button>
        <button type="button" className="btn glass press" onClick={() => void shareInvite()}><Share size={17} /> Invite someone new</button>
        {friends.length > 0 && <>
          <div className="panel" style={{ padding: '0 4px 0 14px' }}>
            {friends.map((pk, i) => <FriendRow key={pk} pubkey={pk} first={!i} saving={saving} />)}
          </div>
          <p className="dim" style={{ fontSize: 14 }}>If you remove someone, they get no new clips. Clips they already have stay with them.</p>
        </>}
      </div>
    </Sheet>
  )
}

function FriendRow({ pubkey, first, saving }: { pubkey: string; first: boolean; saving: boolean }) {
  const p = usePerson(pubkey)
  const name = chatName(p.name, pubkey)
  const [removing, setRemoving] = useState(false)
  const remove = async () => {
    setRemoving(true)
    try { await removeFriend(pubkey); toast(`${name} removed`) } catch (e) { toast((e as Error).message, 'error'); setRemoving(false) }
  }
  return (
    <div className="row" style={{ gap: 13, minHeight: 62, borderTop: first ? undefined : '1px solid var(--rim)' }}>
      <Avatar name={p.name} src={p.avatar} size={40} round />
      <PersonText pubkey={pubkey} name={name} note={blocked.has(pubkey) ? 'Blocked. Hears nothing from you' : undefined} />
      <button type="button" className="press dim" style={{ width: 44, height: 44, display: 'grid', placeItems: 'center', flex: 'none' }} disabled={saving} aria-label={`Remove ${name}`} onClick={() => void remove()}>
        {removing ? <Spinner /> : <X size={17} />}
      </button>
    </div>
  )
}

/** Tick people to add: the ones you follow or chat with first, or anyone by name or address. */
export function AddFriendsSheet() {
  const close = useApp(s => s.close)
  const mine = useAuth(s => s.pubkey)
  const following = useSocial(s => s.following)
  const { friends, saving } = useFriends()
  const chats = useChats()
  const [query, setQuery] = useState('')
  const [found, setFound] = useState<Profile[]>([])
  const [searching, setSearching] = useState(false)
  const [picked, setPicked] = useState<string[]>([])
  const [problem, setProblem] = useState('')
  useEffect(() => { want([...following].slice(0, 300)) }, [following])
  useEffect(() => {
    const q = query.trim()
    setFound([])
    setSearching(false)
    if (q.length < 2 || pubkeyFrom(q)) return
    let live = true
    const t = setTimeout(() => {
      setSearching(true)
      void searchPeople(q).then(people => { if (live) setFound(people) }).finally(() => { if (live) setSearching(false) })
    }, 350)
    return () => { live = false; clearTimeout(t) }
  }, [query])

  const q = query.trim().toLowerCase(), pasted = pubkeyFrom(query.trim())
  const allowed = (pk: string) => pk !== mine && !blocked.has(pk) && !friends.includes(pk)
  const name = (pk: string) => chatName(nameOf(pk), pk)
  const known = [...new Set([...picked, ...following, ...conversations(chats).filter(c => chats.accepted.has(c.peer) || c.messages.some(m => m.sender === mine)).map(c => c.peer)])]
    .filter(allowed).map(pk => ({ pk, name: name(pk) })).sort((a, b) => a.name.localeCompare(b.name))
    .filter(p => !q || p.name.toLowerCase().includes(q) || profileOf(p.pk)?.nip05?.toLowerCase().includes(q)).map(p => p.pk)
  const people = pasted ? [pasted].filter(allowed) : [...known.slice(0, 300), ...found.map(p => p.pubkey).filter(pk => allowed(pk) && !known.includes(pk))]

  const toggle = (pk: string) => {
    setProblem('')
    if (picked.includes(pk)) setPicked(picked.filter(x => x !== pk))
    else if (friends.length + picked.length < FRIENDS_LIMIT) setPicked([...picked, pk])
    else setProblem(FRIENDS_FULL)
  }
  const add = async () => {
    try { await addFriends(picked); close() } catch (e) { setProblem((e as Error).message) }
  }
  return (
    <Sheet title="Add friends" cancel="Cancel">
      <div className="stack" style={{ gap: 10, padding: '4px 2px 0' }}>
        <div className="field"><input value={query} placeholder="Name, or paste a Nostr address" aria-label="Find people" autoCapitalize="none" autoCorrect="off" spellCheck={false} onChange={e => setQuery(e.target.value)} /></div>
        {searching && <div className="center"><Spinner /></div>}
        {!people.length && !searching && <p className="dim" style={{ fontSize: 15, padding: '4px 2px' }}>{q ? 'Nobody found yet.' : 'Search a name, or go back and invite someone new.'}</p>}
        {people.map(pk => <PickRow key={pk} pubkey={pk} on={picked.includes(pk)} onClick={() => toggle(pk)} />)}
        <div className="stickyend">
          {problem && <p role="alert" className="center" style={{ color: 'var(--danger)', fontSize: 14, marginBottom: 8 }}>{problem}</p>}
          <button type="button" className="btn signal press" disabled={!picked.length || saving} onClick={() => void add()}>{saving && <Spinner />}{picked.length ? `Add ${picked.length}` : 'Pick people to add'}</button>
        </div>
      </div>
    </Sheet>
  )
}

function PickRow({ pubkey, on, onClick }: { pubkey: string; on: boolean; onClick: () => void }) {
  const p = usePerson(pubkey)
  return (
    <button type="button" className="chatrow press" style={{ minHeight: 60 }} aria-pressed={on} onClick={onClick}>
      <Avatar name={p.name} src={p.avatar} size={40} round />
      <PersonText pubkey={pubkey} name={chatName(p.name, pubkey)} />
      <span className={cx('checkcircle', on && 'on')} aria-hidden="true" />
    </button>
  )
}
