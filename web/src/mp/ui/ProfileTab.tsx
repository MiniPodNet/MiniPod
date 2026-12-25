// Your profile: picture, name, counts, and Clips, Saved, Drafts and Groups. Mirrors iOS MPProfileView.
import { useCallback, useEffect, useState } from 'react'
import { useVerified } from '../core/nip05'
import { BadgeCheck, Copy, Ellipsis, MessageCircle, Mic, Trash2, ChevronDown } from 'lucide-react'
import { personShortLink } from '../core/links'
import { clock, npubOf, shortCount, shortNpub } from '../core/nostr'
import { sidePlayer, usePlaying } from '../core/player'
import type { Clip } from '../core/posts'
import type { Recording } from '../core/recorder'
import { openSheet, toast } from '../state/app'
import { useAuth } from '../state/auth'
import { deleteDraft, draftBlob, useMyDrafts, type Draft } from '../state/drafts'
import { useFriends } from '../state/friends'
import { deleted, isGone, useList } from '../state/lists'
import { fetchProfile, fetchStats, handleOf, useProfile, type Profile } from '../state/people'
import { clipsBy } from '../state/source'
import { deleteEvent, fetchCounts, savedClips, useSocial, withCounts } from '../state/social'
import { Card } from './Card'
import { FullClip } from './Expanded'
import { Avatar, copy, CountsLine, cx, Note, PlayButton, Waiting, type Action } from './kit'
import { PostPanel } from './Record'
import { copyLink, shareClip } from './share'

type Tab = 'Clips' | 'Saved' | 'Drafts'
const TABS: Tab[] = ['Clips', 'Saved', 'Drafts']

export function useClips(load: () => Promise<Clip[]>, key: string) {
  const [clips, setClips] = useState<Clip[] | null>(null)
  useEffect(() => {
    let live = true
    setClips(null)
    void load().catch(() => [] as Clip[]).then(async list => {
      if (!live) return
      setClips(list)
      const counts = await fetchCounts(list.slice(0, 48).map(c => c.id))
      if (live) setClips(l => l && l.map(c => withCounts(c, counts.get(c.id))))
    })
    return () => { live = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key])
  return [clips, setClips] as const
}

export function ProfileTab() {
  const pubkey = useAuth(s => s.pubkey)
  const profile = useProfile(pubkey)
  const [tab, setTab] = useState<Tab>('Clips')
  const [clips, setClips] = useClips(() => clipsBy([pubkey], 60), pubkey)
  const savedSize = useSocial(s => s.saved.size)
  const [saved] = useClips(savedClips, `${pubkey}${tab === 'Saved' ? savedSize : ''}`)
  const [stats, setStats] = useState<{ followers: number; following: number } | null>(null)
  const following = useSocial(s => s.following.size)
  const friends = useFriends(s => s.friends.length)
  const [full, setFull] = useState<Clip | null>(null)
  useList(deleted)

  useEffect(() => {
    if (!pubkey) return
    void fetchProfile(pubkey)
    void fetchStats(pubkey).then(setStats)
  }, [pubkey])
  useEffect(() => () => { sidePlayer.pause() }, [])

  const name = profile?.name || shortNpub(pubkey)
  const mine = (clips ?? []).filter(c => !isGone(c))

  const remove = useCallback((clip: Clip) => openSheet({
    type: 'actions', title: 'Delete this clip?', message: 'MiniPod asks every relay to remove it. Most do, but some may keep a copy.',
    actions: [{
      label: 'Delete', destructive: true, run: () => void deleteEvent(clip.id, clip.event.kind).then(ok => {
        if (ok === null) return toast("Couldn't delete this clip. Try again", 'error')
        if (sidePlayer.current.key === clip.id) sidePlayer.stop()
        setFull(null)
        setClips(l => l && l.filter(c => c.id !== clip.id))
        toast(ok ? 'Clip deleted' : 'Deleted here. Some relays may keep a copy', ok ? 'success' : 'info')
      }),
    }],
  }), [setClips])
  const more = (clip: Clip) => openSheet({
    type: 'actions', title: clip.title || 'Voice note',
    actions: [
      { label: 'Share', run: () => void shareClip(clip) }, { label: 'Copy link', run: () => void copyLink(clip) },
      ...(clip.pubkey === pubkey ? [{ label: 'Delete clip', destructive: true, run: () => remove(clip) }] : []),
    ],
  })

  return (
    <div className="col stack" style={{ padding: '4px 16px 120px', gap: 14 }}>
      <div className="row" style={{ gap: 14 }}>
        <Avatar name={name} src={profile?.avatar} size={76} />
        <div className="grow">
          {/* Like other social apps: the name opens your accounts, to switch or add one. */}
          <div className="row" style={{ gap: 2, minWidth: 0 }}>
            {profile?.name ? <button type="button" className="one press" style={{ fontSize: 21, fontWeight: 700, minWidth: 0 }} dir="auto" aria-label={`${name}. Switch or add account`} onClick={() => openSheet({ type: 'accounts' })}>{name}</button>
              // No name yet: say so instead of showing the key as a name.
              : <button type="button" className="one press dim" style={{ fontSize: 21, fontWeight: 700, minWidth: 0 }} onClick={() => openSheet({ type: 'editProfile' })}>Add your name</button>}
            <button type="button" className="press" style={{ width: 36, height: 36, display: 'grid', placeItems: 'center', flex: 'none' }} aria-label="Switch or add account" onClick={() => openSheet({ type: 'accounts' })}><ChevronDown size={20} strokeWidth={2.6} /></button>
          </div>
          <ProfileHandle pubkey={pubkey} profile={profile} />
        </div>
      </div>
      {profile?.bio && <p className="sel" dir="auto" style={{ fontSize: 15, whiteSpace: 'pre-line', overflowWrap: 'anywhere', display: '-webkit-box', WebkitLineClamp: 4, WebkitBoxOrient: 'vertical', overflow: 'hidden' }}>{profile.bio}</p>}
      <div className="row" style={{ gap: 8 }}>
        <button type="button" className="btn glass press" style={{ minHeight: 44, borderRadius: 14, fontSize: 15, boxShadow: 'none', whiteSpace: 'nowrap', padding: '0 6px', flex: '1 1 auto' }} onClick={() => openSheet({ type: 'editProfile' })}>Edit profile</button>
        <button type="button" className="btn glass press" style={{ minHeight: 44, borderRadius: 14, fontSize: 15, boxShadow: 'none', whiteSpace: 'nowrap', padding: '0 6px', flex: '1 1 auto' }} onClick={() => openSheet({ type: 'shareMe' })}>Share</button>
        <button type="button" className="btn glass press" style={{ minHeight: 44, borderRadius: 14, fontSize: 15, boxShadow: 'none', whiteSpace: 'nowrap', padding: '0 6px', flex: '1 1 auto' }} onClick={() => openSheet({ type: 'friends' })}>{friends ? `Friends · ${friends}` : 'Friends'}</button>
      </div>
      <ProfileCounts clips={mine.length} followers={stats?.followers ?? 0} following={stats?.following || following} />
      <div className="tabs" role="tablist">{TABS.map(t => <button key={t} type="button" role="tab" aria-selected={tab === t} className={cx(tab === t && 'on')} onClick={() => setTab(t)}>{t}</button>)}</div>

      {tab === 'Clips' && <List clips={clips && mine} empty="No clips yet. Tap + on Home to record your first one." onOpen={setFull} onMore={more} />}
      {tab === 'Saved' && <List clips={saved && saved.filter(c => !isGone(c))} empty="Nothing saved yet. Tap the bookmark on any clip." onOpen={setFull} onMore={more} />}
      {tab === 'Drafts' && <Drafts />}

      {full && <div style={{ position: 'fixed', inset: 0, zIndex: 30 }}><FullClip clip={full} dir="" player={sidePlayer} actions={clipActions(full, more, true)} onClose={() => setFull(null)} onPlay={() => toggle(full)} onMore={more} /></div>}
    </div>
  )
}

// Shared with other people's profiles (Person.tsx), so the two pages always look the same.

/** The @name or short key under the name. A tap copies the public key, or on your own page the link
 *  that invites people to talk with you (your key is in Settings). */
export function ProfileHandle({ pubkey, profile }: { pubkey: string; profile?: Profile }) {
  const verified = useVerified(profile?.nip05, pubkey)
  const mine = useAuth(s => s.pubkey) === pubkey
  const tap = async () => {
    if (!mine) { toast(await copy(npubOf(pubkey)) ? 'Public key copied' : "Couldn't copy the key", 'success'); return }
    // Some browsers only copy right after a tap: the page with the link and a Copy button then.
    if (await copy(await personShortLink(pubkey))) toast('Invite link copied', 'success')
    else openSheet({ type: 'shareMe' })
  }
  return (
    <button type="button" className="row meta press" style={{ gap: 5, minHeight: 32, maxWidth: '100%' }} aria-label={`${handleOf(profile, pubkey)}. Copy ${mine ? 'your invite link' : 'public key'}`} onClick={() => void tap()}>
      {verified && <BadgeCheck size={14} />}<span className="one">{handleOf(profile, pubkey)}</span><Copy size={12} />
    </button>
  )
}

/** A count that couldn't be found shows as a dash, never as a wrong 0. */
export function ProfileCounts({ clips, followers, following }: { clips: number; followers?: number; following?: number }) {
  return (
    <div className="row center" style={{ padding: '4px 0' }}>
      {([[clips, 'Clips'], [followers, 'Followers'], [following, 'Following']] as const).map(([n, label], i) => (
        <div key={label} className="grow" style={i ? { borderLeft: '1px solid var(--rim)' } : undefined}>
          <div className="num" style={{ fontSize: 17, fontWeight: 700 }}>{n === undefined ? '–' : shortCount(n)}</div><div className="dim" style={{ fontSize: 13 }}>{label}</div>
        </div>
      ))}
    </div>
  )
}

const toggle = (c: Clip) => (sidePlayer.current.key === c.id ? sidePlayer.toggle() : sidePlayer.load(c.id, c.audioUrl))

/** Replies, a voice reply and More. The full view has its own big reply button. */
function clipActions(clip: Clip, more: (c: Clip) => void, full = false): Action[] {
  return [
    { id: 'replies', icon: MessageCircle, label: `Voice replies, ${clip.replies}`, count: clip.replies, run: () => openSheet({ type: 'replies', clip }) },
    ...(full ? [] : [{ id: 'reply', icon: Mic, label: 'Reply with your voice', run: () => openSheet({ type: 'reply', clip }) }]),
    { id: 'more', icon: Ellipsis, label: 'Share and more', run: () => more(clip) },
  ]
}

export function List({ clips, empty, onOpen, onMore }: { clips: Clip[] | null; empty: string; onOpen: (c: Clip) => void; onMore: (c: Clip) => void }) {
  if (!clips) return <Waiting />
  if (!clips.length) return <Note>{empty}</Note>
  return <div style={{ margin: '0 -16px 0 -12px' }}>{clips.map(c => <ClipCard key={c.id} clip={c} onOpen={onOpen} onMore={onMore} />)}</div>
}
function ClipCard({ clip, onOpen, onMore }: { clip: Clip; onOpen: (c: Clip) => void; onMore: (c: Clip) => void }) {
  const { current } = usePlaying(sidePlayer, clip.id)
  return (
    <Card clip={clip} current={current} isHeard={false} player={sidePlayer} showFollow={false} actions={clipActions(clip, onMore)} onPlay={() => toggle(clip)}
      onExpand={() => { if (!current) sidePlayer.load(clip.id, clip.audioUrl); onOpen(clip) }}
      footer={clip.likes + clip.replies + clip.reposts + clip.zaps + clip.saves > 0 ? <div style={{ padding: '3px 0 10px' }}><CountsLine clip={clip} /></div> : undefined} />
  )
}

function Drafts() {
  const drafts = useMyDrafts()
  const [open, setOpen] = useState<{ draft: Draft; recording: Recording } | null>(null)
  const [error, setError] = useState('')
  // Another account took over: the draft that was open isn't theirs.
  const me = useAuth(s => s.pubkey)
  useEffect(() => { if (open && open.draft.owner !== me) { sidePlayer.pause(); URL.revokeObjectURL(open.recording.url); setOpen(null); setError('') } }, [me, open])
  if (open) return (
    <>
      <PostPanel recording={open.recording} initial={open.draft} failed={!!error} onError={setError} isDraft
        onDone={() => { URL.revokeObjectURL(open.recording.url); void deleteDraft(open.draft.id).then(gone => { if (!gone) toast("Posted. The draft couldn't be deleted, so it's still in your drafts", 'error') }); setError(''); setOpen(null) }} />
      {error && <div className="error" role="alert">{error}</div>}
      <button type="button" className="btn plain press" onClick={() => { sidePlayer.pause(); setError(''); setOpen(null) }}>Back to drafts</button>
    </>
  )
  if (!drafts.length) return <Note>No drafts. If a clip can't be posted, you can save it here.</Note>
  return <div className="stack" style={{ gap: 10 }}>{drafts.map(d => <DraftRow key={d.id} draft={d} onPost={r => { setError(''); setOpen({ draft: d, recording: r }) }} />)}</div>
}
function DraftRow({ draft, onPost }: { draft: Draft; onPost: (r: Recording) => void }) {
  const key = 'draft:' + draft.id
  const { current, playing } = usePlaying(sidePlayer, key)
  const get = async () => {
    const blob = await draftBlob(draft.id)
    if (!blob) toast("This draft's audio is missing", 'error')
    return blob
  }
  return (
    <div className="panel row" style={{ gap: 12, padding: 12, borderRadius: 22 }}>
      <PlayButton playing={playing} current={current} onClick={() => { if (current) sidePlayer.toggle(); else void get().then(b => b && sidePlayer.load(key, URL.createObjectURL(b))) }} />
      <div className="grow"><div className="one" style={{ fontWeight: 500 }}>{draft.title || 'Untitled draft'}</div>
        <div className="meta">{clock(draft.duration)} · {new Date(draft.createdAt).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })}</div></div>
      <button type="button" className="press" style={{ height: 36, padding: '0 14px', borderRadius: 18, background: 'var(--accent)', color: 'var(--on-accent)', fontSize: 14, fontWeight: 600 }}
        onClick={() => void get().then(b => { if (b) { sidePlayer.pause(); onPost({ blob: b, duration: draft.duration, url: URL.createObjectURL(b), name: draft.title || 'Draft' }) } })}>Post</button>
      <button type="button" className="press dim" aria-label="Delete draft" style={{ width: 40, height: 40, display: 'grid', placeItems: 'center' }}
        onClick={() => openSheet({ type: 'actions', title: 'Delete this draft?', actions: [{ label: 'Delete', destructive: true, run: () => void deleteDraft(draft.id).then(gone => gone ? toast('Draft deleted') : toast("The draft couldn't be deleted. Try again", 'error')) }] })}><Trash2 size={17} /></button>
    </div>
  )
}
