// One clip in a list. Mirrors iOS ListenCard and Android MPListenCard.
// The clip that's playing is a cassette: a header panel, the cassette window, keys (speed, play,
// Reply) with the actions, then the replies row. Every other clip is a slim row: who, title, a small
// dot waveform, length and play, with its actions underneath.
import { memo, useEffect, useState, type ReactNode } from 'react'
import { AudioLines, Check, ChevronDown, ChevronRight, ChevronUp, Globe, Lock, Mic, Reply, Users, VolumeX } from 'lucide-react'
import { age, clock, MINIPICKS_OWNER } from '../core/nostr'
import { feedPlayer, usePlayer, usePlaying, type Player } from '../core/player'
import { ONLY_ME, titleOf, type Clip } from '../core/posts'
import { useAuth } from '../state/auth'
import { needsAccount } from '../state/feed'
import { usePerson } from '../state/people'
import { loadReplies, useReplies } from '../state/replies'
import { toggleFollow, useSocial } from '../state/social'
import { CassetteScreen, Key, MiniDots } from './cassette'
import { openPerson } from './clipActions'
import { Actions, Avatar, cx, seedOf, type Action } from './kit'

/** Who can hear a clip: the badge on the playing card. */
export type Audience = { kind: 'public' } | { kind: 'private' } | { kind: 'me' } | { kind: 'group'; name: string } | { kind: 'friends'; count: number }
const PUBLIC: Audience = { kind: 'public' }

export const Card = memo(function Card({
  clip, current, isHeard, actions, player = feedPlayer, onPlay, onExpand, showFollow = true, footer,
  onReply, position, playerKey, audience = PUBLIC, onAudience, silent = false, quietName, stacked = 0,
}: {
  clip: Clip; current: boolean; isHeard: boolean; actions: Action[]; player?: Player
  onPlay: () => void; onExpand: () => void; showFollow?: boolean; footer?: ReactNode
  /** The Reply key on the cassette: record a voice reply. Leave out to hide it. */
  onReply?: () => void
  /** "01/07": where the playing clip sits in the list. */
  position?: string
  /** Which key the player must hold for this card to show progress (private notes use their own). */
  playerKey?: string
  audience?: Audience
  onAudience?: () => void
  silent?: boolean
  /** A name to show instead of the profile's (private notes show "You"). */
  quietName?: string
  /** On Home: drawn as a cassette case seen from the spine, stacked like on a shelf. */
  stacked?: number
}) {
  const person = usePerson(clip.pubkey, { name: clip.name, avatar: clip.avatar })
  const name = quietName ?? person.name
  const me = useAuth(s => s.pubkey)
  const follows = useSocial(s => s.following.has(clip.pubkey))
  const canFollow = showFollow && !!me && me !== clip.pubkey && clip.pubkey !== MINIPICKS_OWNER
  const openProfile = () => openPerson(clip.pubkey, person.name, person.avatar)
  const key = playerKey ?? clip.id
  if (!current) return <RestingCard clip={clip} name={name} avatar={person.avatar} isHeard={isHeard} silent={silent} actions={actions} onPlay={onPlay} onProfile={openProfile} footer={footer} stacked={stacked} />
  return (
    <div className="cassettecard" id={`clip-${clip.id}`}>
      <Header clip={clip} name={name} avatar={person.avatar} canFollow={canFollow} following={follows} onProfile={openProfile}
        onFollow={() => needsAccount(() => void toggleFollow(clip.pubkey))} audience={audience} onAudience={onAudience} onExpand={onExpand} />
      <div className="window"><Screen clip={clip} player={player} playerKey={key} onPlay={onPlay} position={position} silent={silent} /></div>
      <div className="panel2 keys">
        <PlayingKeys player={player} playerKey={key} onPlay={onPlay} onReply={onReply} />
        {actions.length > 0 && <><hr /><Actions items={actions} /></>}
        {audience.kind === 'friends' && onReply && <div className="dim center one" style={{ fontSize: 13, padding: '5px 0 2px' }}>Only {name.split(' ')[0]} hears your reply.</div>}
      </div>
      <RepliesRow clip={clip} actions={actions} onReply={onReply} />
      {footer}
    </div>
  )
}, (a, b) => a.clip === b.clip && a.current === b.current && a.isHeard === b.isHeard && a.footer === b.footer && a.actions === b.actions
  && a.showFollow === b.showFollow && a.position === b.position && a.silent === b.silent && a.audience === b.audience && a.quietName === b.quietName && a.stacked === b.stacked)

/** Who, when, Follow and who can listen on the right, then the title and one line of description. */
function Header({ clip, name, avatar, canFollow, following, onProfile, onFollow, audience, onAudience, onExpand }: {
  clip: Clip; name: string; avatar?: string; canFollow: boolean; following: boolean; onProfile: () => void; onFollow: () => void
  audience: Audience; onAudience?: () => void; onExpand: () => void
}) {
  const [more, setMore] = useState(false)
  useEffect(() => setMore(false), [clip.id])
  const description = (clip.tags.length ? clip.description.replace(/(^|\s)#[\p{L}\p{N}_]+/gu, '') : clip.description).trim()
  const AudienceIcon = audience.kind === 'public' ? Globe : audience.kind === 'group' ? Users : Lock
  const audienceTitle = audience.kind === 'public' ? 'Public' : audience.kind === 'private' ? 'Private' : audience.kind === 'me' ? 'Only me'
    : audience.kind === 'friends' ? (audience.count ? `Friends · ${audience.count}` : 'Friends') : audience.name
  return (
    <div className="panel2 header">
      <div className="row" style={{ alignItems: 'flex-start', gap: 8 }}>
        <div className="grow stack" style={{ gap: 5 }}>
          {clip.replyTo && <span className="row dim" style={{ gap: 4, fontSize: 12.5 }}><Reply size={14} /> Reply</span>}
          <div className="row" style={{ gap: 7 }}>
            <button type="button" className="press" aria-label={`${name}'s profile`} onClick={onProfile}><Avatar name={name} src={avatar} size={26} round /></button>
            <button type="button" className="one" style={{ fontSize: 14, fontWeight: 600 }} onClick={onProfile}>{name}</button>
            <span className="dim" style={{ fontSize: 14, flex: 'none' }}>· {age(clip.timestamp)}</span>
          </div>
          <h2 className="ptitle two" dir="auto"><button type="button" onClick={onExpand}>{titleOf(clip)}</button></h2>
        </div>
        <div className="stack" style={{ alignItems: 'flex-end', gap: 5 }}>
          {canFollow && (
            <button type="button" className={cx('cfollow press', following && 'on')} onClick={onFollow}>
              {following && <Check size={13} strokeWidth={2.6} />}{following ? 'Following' : 'Follow'}
            </button>
          )}
          {onAudience ? (
            <button type="button" className={cx('audience', audience.kind !== 'public' && 'closed')} aria-label={`${audienceTitle}. Opens ${audience.kind === 'friends' ? 'your friends' : "the group's people and settings"}`} onClick={onAudience}>
              <AudienceIcon size={13} />{audienceTitle}
            </button>
          ) : <span className={cx('audience', audience.kind !== 'public' && 'closed')}><AudienceIcon size={13} />{audienceTitle}</span>}
        </div>
      </div>
      {description && (more ? (
        <div className="stack" style={{ gap: 8 }}>
          <p className="dim sel" dir="auto" style={{ fontSize: 14.5, lineHeight: '19px', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{description}</p>
          {clip.tags.length > 0 && <div className="chips">{clip.tags.slice(0, 8).map(t => <span key={t} className="chip" style={{ minHeight: 30, fontSize: 13, fontWeight: 600 }}>#{t}</span>)}</div>}
          <button type="button" style={{ fontSize: 13.5, fontWeight: 600, alignSelf: 'flex-start' }} onClick={() => setMore(false)}>Less</button>
        </div>
      ) : (
        <div className="row" style={{ gap: 6 }}>
          <span className="dim one grow" dir="auto" style={{ fontSize: 14 }}>{description}</span>
          <button type="button" className="row more" onClick={() => setMore(true)}>More<ChevronDown size={14} /></button>
        </div>
      ))}
    </div>
  )
}

/** The cassette, following the player. Only this and the keys follow it, so the list stays still. */
function Screen({ clip, player, playerKey, onPlay, position, silent }: { clip: Clip; player: Player; playerKey: string; onPlay: () => void; position?: string; silent: boolean }) {
  const v = usePlayer(player)
  const loaded = v.key === playerKey
  const length = clip.duration || (loaded ? Math.round(v.duration) : 0)
  return (
    <CassetteScreen
      seed={seedOf(clip.id)} progress={loaded && v.duration ? v.time / v.duration : 0} playing={loaded && v.state === 'playing'}
      elapsed={loaded ? Math.floor(v.time) : 0} length={length} rate={v.rate} loading={loaded && v.state === 'loading'} silent={silent}
      counter={position} onSeek={f => (loaded ? player.seek(f) : onPlay())}
    />
  )
}

/** The cassette's keys: speed, a wide play/pause in the signal colour, and Reply with your voice. */
function PlayingKeys({ player, playerKey, onPlay, onReply }: { player: Player; playerKey: string; onPlay: () => void; onReply?: () => void }) {
  const v = usePlayer(player)
  const { playing } = usePlaying(player, playerKey)
  const Icon = playing ? PauseIcon : PlayIcon
  return (
    <div className="row" style={{ gap: 10 }}>
      <Key label={`Playback speed ${v.rate}x`} style={{ width: 84 }} onClick={() => player.cycleRate()}><span className="num" style={{ fontSize: 15.5, fontWeight: 600 }}>{v.rate.toFixed(1)}×</span></Key>
      <Key label={playing ? 'Pause' : 'Play'} glow className="grow" onClick={onPlay}><Icon /></Key>
      {onReply && <Key label="Reply with your voice" style={{ width: 108 }} onClick={onReply}><span className="row" style={{ gap: 7, fontSize: 16, fontWeight: 600 }}><Mic size={18} />Reply</span></Key>}
    </div>
  )
}
const PlayIcon = () => <svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 4.5v15l12.5-7.5z" fill="var(--signal)" /></svg>
const PauseIcon = () => <svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><rect x="5.5" y="4" width="4.6" height="16" rx="1.2" fill="var(--signal)" /><rect x="13.9" y="4" width="4.6" height="16" rx="1.2" fill="var(--signal)" /></svg>

/** One face per person, newest first. */
export const uniqueRepliers = (replies: Clip[]) => { const seen = new Set<string>(); return replies.filter(r => !seen.has(r.pubkey) && !!seen.add(r.pubkey)) }

/** "6 voice replies ›" under the actions; opens the same thread as the replies button. */
function RepliesRow({ clip, actions, onReply }: { clip: Clip; actions: Action[]; onReply?: () => void }) {
  const replyAction = actions.find(a => a.id === 'replies')
  const list = useReplies(s => s.lists[clip.id])
  const has = clip.replies > 0
  useEffect(() => { if (has && !useReplies.getState().lists[clip.id]) void loadReplies(clip.id) }, [clip.id, has])
  if (!replyAction) return null
  const people = uniqueRepliers(list?.items ?? [])
  const label = !has ? 'Reply with your voice' : replyAction.on ? 'Hide voice replies' : `Show ${clip.replies} voice replies`
  const names = people.slice(0, 2).map(r => r.name)
  return (
    <button type="button" className="repliesrow press" aria-label={label} onClick={() => (!has && onReply ? onReply() : replyAction.run())}>
      {has && people.length ? <span className="faces">{people.slice(0, 3).map(r => <Face key={r.id} clip={r} />)}</span>
        : <span className="facehole"><AudioLines size={13} /></span>}
      <span className="grow one" aria-hidden="true">
        {!has ? <span className="dim" style={{ fontSize: 11.5, fontWeight: 500 }}>Be the first to reply with your voice</span> : <>
          <b style={{ fontSize: 12, fontWeight: 600 }}>{clip.replies === 1 ? '1 voice reply' : `${clip.replies} voice replies`}</b>
          {names.length > 0 && <span className="dim" style={{ fontSize: 11.5 }}> · {names.join(', ')}{clip.replies > names.length ? ' and others' : ''}</span>}
        </>}
      </span>
      {replyAction.on ? <ChevronUp size={16} className="dim" /> : <ChevronRight size={16} className="dim" />}
    </button>
  )
}
function Face({ clip }: { clip: Clip }) {
  const { name, avatar } = usePerson(clip.pubkey, { name: clip.name, avatar: clip.avatar })
  return <Avatar name={name} src={avatar} size={20} round />
}

function RestingCard({ clip, name, avatar, isHeard, silent, actions, onPlay, onProfile, footer, stacked = 0 }: {
  clip: Clip; name: string; avatar?: string; isHeard: boolean; silent: boolean; actions: Action[]; onPlay: () => void; onProfile: () => void; footer?: ReactNode; stacked?: number
}) {
  const title = titleOf(clip)
  return (
    <div className={cx('rest', isHeard && 'heard', stacked > 0 && 'spinecase')} id={`clip-${clip.id}`}>
      <Label on={stacked > 0}>
      <div className="row" style={{ gap: 10 }}>
        <button type="button" className="press" aria-label={`${name}'s profile`} onClick={onProfile}><Avatar name={name} src={avatar} size={36} round ring /></button>
        <button type="button" className="grow stack" style={{ gap: 3 }} onClick={onPlay}>
          <span className="rtitle one" dir="auto">{title}</span>
          <span className="row dim" style={{ gap: 5, fontSize: 12.5, minWidth: 0, width: '100%' }}>
            {clip.replyTo && <span style={{ flex: 'none' }}>Reply ·</span>}
            {clip.friends !== undefined && <Lock size={11} strokeWidth={2.6} style={{ flex: 'none', color: 'var(--signal)' }} aria-label={clip.friends === ONLY_ME ? 'Only me' : 'Friends only'} />}
            <span className="one">{name}</span><span style={{ flex: 'none' }}>· {age(clip.timestamp)}</span>
            {/* Heard clips are skipped when the one playing ends, so they say so. */}
            {silent ? <span className="tag"><VolumeX size={11} />NO AUDIO</span> : isHeard && <span className="tag"><Check size={11} />HEARD</span>}
          </span>
        </button>
        <MiniDots seed={seedOf(clip.id)} columns={stacked ? 9 : 14} />
        {clip.duration > 0 && <span className="readout">{clock(clip.duration)}</span>}
        <button type="button" className="smallplay press" aria-label={`Play ${title}`} onClick={onPlay}><PlayGlyph /></button>
      </div>
      {/* On a cassette case the row spans the label, as on the playing cassette. */}
      <div className={stacked ? 'caseacts' : undefined} style={stacked ? undefined : { paddingLeft: 40, paddingTop: 2 }}><Actions items={actions} quiet={!stacked} /></div>
      {footer}
      </Label>
    </div>
  )
}
/** The printed label inside a cassette case: the same card, colours and all, behind clear plastic. */
const Label = ({ on, children }: { on: boolean; children: ReactNode }) => on ? <div className="spinelabel">{children}</div> : <>{children}</>
const PlayGlyph = () => <svg width="15" height="15" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 4.5v15l12.5-7.5z" fill="currentColor" /></svg>

export function LoadingCard({ seed }: { seed: number }) {
  return (
    <div className="rest">
      <div className="skel" style={{ padding: '4px 0 12px', animationDelay: `${seed * 0.12}s` }}>
        <div className="row" style={{ gap: 11 }}>
          <b style={{ width: 36, height: 36, borderRadius: 18 }} />
          <div className="grow"><b style={{ width: 150 + (seed * 37) % 80, height: 11, marginBottom: 7 }} /><b style={{ width: 90, height: 9 }} /></div>
          <MiniDots seed={seed * 13 + 5} columns={14} />
        </div>
      </div>
    </div>
  )
}
