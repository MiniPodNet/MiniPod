// Someone's profile: the same page as your own (ProfileTab), with Follow where yours has Edit.
// Mirrors iOS MPWhoView.
import { useEffect, useState } from 'react'
import { Ellipsis, Lock } from 'lucide-react'
import { sidePlayer } from '../core/player'
import { titleOf, type Clip } from '../core/posts'
import { openSheet, toast, useApp } from '../state/app'
import { useAuth } from '../state/auth'
import { needsAccount } from '../state/feed'
import { blocked, isGone, useList } from '../state/lists'
import { fetchProfile, fetchStats, followCount, isCurator, usePerson } from '../state/people'
import { followPrivately, toggleFollow, useSocial } from '../state/social'
import { clipsBy } from '../state/source'
import { Avatar, cx } from './kit'
import { List, ProfileCounts, ProfileHandle, useClips } from './ProfileTab'
import { confirmBlock, copyLink, report, shareClip } from './share'
import { Sheet } from './Sheet'

/** The three buttons on your own profile. */
const BUTTON = { minHeight: 44, borderRadius: 14, fontSize: 15, boxShadow: 'none', whiteSpace: 'nowrap', padding: '0 6px', flex: '1 1 auto' } as const

export function PersonSheet({ pubkey, name: fallback, avatar: fallbackAvatar }: { pubkey: string; name?: string; avatar?: string }) {
  const { name, avatar, profile } = usePerson(pubkey, { name: fallback, avatar: fallbackAvatar })
  const me = useAuth(s => s.pubkey)
  const follows = useSocial(s => s.following.has(pubkey))
  const privately = useSocial(s => s.privately.has(pubkey))
  const close = useApp(s => s.close)
  const [stats, setStats] = useState<{ followers: number; following: number } | null>(null)
  const [followingCount, setFollowingCount] = useState<number>()
  const [clips] = useClips(() => clipsBy([pubkey], 60), pubkey)
  useList(blocked)
  const curator = isCurator(pubkey), isBlocked = blocked.has(pubkey)
  const canFollow = me !== pubkey && !curator
  const bio = profile?.bio || (curator ? 'Short audio stories from online discussions' : '')
  const shown = clips && clips.filter(c => !isGone(c))
  const more = (clip: Clip) => openSheet({
    type: 'actions', title: titleOf(clip), actions: [{ label: 'Share', run: () => void shareClip(clip) }, { label: 'Copy link', run: () => void copyLink(clip) }],
  })

  useEffect(() => {
    void fetchProfile(pubkey)
    void fetchStats(pubkey).then(setStats)
    void followCount(pubkey).then(setFollowingCount)
    return () => sidePlayer.pause()
  }, [pubkey])

  const menu = () => openSheet({
    type: 'actions', title: name, actions: [
      isBlocked ? { label: 'Unblock', run: () => { blocked.remove(pubkey); toast(`Unblocked ${name}`) } }
        : { label: 'Block', destructive: true, run: () => confirmBlock(pubkey, name, () => { sidePlayer.pause(); close() }) },
      { label: 'Report', destructive: true, run: () => report(pubkey, name, undefined, () => { sidePlayer.pause(); close() }) },
    ],
  })
  return (
    <Sheet title="" done="Done" left={me !== pubkey ? <button type="button" aria-label="Block or report" onClick={menu}><Ellipsis size={22} /></button> : undefined}>
      <div className="stack" style={{ gap: 14 }}>
        <div className="row" style={{ gap: 14 }}>
          <Avatar name={name} src={avatar} size={76} />
          <div className="grow">
            <div className="one" dir="auto" style={{ fontSize: 21, fontWeight: 700, lineHeight: 1.3 }}>{name}</div>
            <ProfileHandle pubkey={pubkey} profile={profile} />
          </div>
        </div>
        {bio && <p className="sel" dir="auto" style={{ fontSize: 15, whiteSpace: 'pre-line', overflowWrap: 'anywhere', display: '-webkit-box', WebkitLineClamp: 4, WebkitBoxOrient: 'vertical', overflow: 'hidden' }}>{bio}</p>}
        <div className="row" style={{ gap: 8 }}>
          {canFollow && (
            <button type="button" className={cx('btn press', follows ? 'glass' : 'main')} style={BUTTON} aria-pressed={follows} onClick={() => needsAccount(() => void toggleFollow(pubkey))}>
              {privately && <Lock size={14} strokeWidth={2.4} style={{ marginRight: 5, verticalAlign: -2 }} />}{follows ? 'Following' : 'Follow'}
            </button>
          )}
          <button type="button" className="btn glass press" style={BUTTON} onClick={() => openSheet(me === pubkey ? { type: 'shareMe' } : { type: 'qr', pubkey, name })}>Share</button>
          {canFollow && me && !follows && (
            <button type="button" className="btn glass press" style={BUTTON} aria-label={`Follow ${name} privately. Only you can see it`}
              onClick={() => void followPrivately(pubkey).then(ok => ok && toast(`Following ${name} privately. Only you can see it`))}>
              <Lock size={14} strokeWidth={2.4} style={{ marginRight: 5, verticalAlign: -2 }} />Private
            </button>
          )}
        </div>
        <ProfileCounts clips={shown?.length ?? 0} followers={stats?.followers || undefined} following={stats?.following || followingCount} />
        <List clips={shown} empty="No clips yet." onOpen={() => { /* it plays in its cassette card here */ }} onMore={more} />
      </div>
    </Sheet>
  )
}
