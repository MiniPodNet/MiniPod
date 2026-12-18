import { useSocial } from '../state/social'
import { openSheet, useApp } from '../state/app'
import { bookmark, like, needsAccount, repost, useFeed } from '../state/feed'
import type { Clip } from '../core/posts'
import { ICONS, type Action } from './kit'
import { zap } from './share'

/** Like, replies, repost, zap, save, share: the same six everywhere. */
export function useClipActions(clip: Clip, onMore: (clip: Clip) => void, expanded = false): Action[] {
  const saved = useSocial(s => s.saved.has(clip.id))
  const threadOpen = useFeed(s => s.thread === clip.id)
  return [
    { id: 'like', icon: ICONS.like, label: `Like, ${clip.likes}`, count: clip.likes, on: clip.liked, fillOn: true, run: () => needsAccount(() => like(clip)) },
    {
      id: 'replies', icon: ICONS.replies, label: `Voice replies, ${clip.replies}`, count: clip.replies, on: !expanded && threadOpen, fillOn: true,
      run: () => expanded ? openSheet({ type: 'replies', clip }) : useFeed.setState({ thread: threadOpen ? '' : clip.id }),
    },
    { id: 'repost', icon: ICONS.repost, label: `Repost, ${clip.reposts}`, count: clip.reposts, on: clip.reposted, run: () => needsAccount(() => repost(clip)) },
    { id: 'zap', icon: ICONS.zap, label: `Zap, ${clip.zaps} sats`, count: clip.zaps, on: clip.zapped, fillOn: true, run: () => zap(clip) },
    { id: 'save', icon: ICONS.save, label: `${saved ? 'Saved' : 'Save'}, ${clip.saves}`, count: clip.saves, on: saved, fillOn: true, run: () => needsAccount(() => bookmark(clip)) },
    { id: 'more', icon: ICONS.share, label: 'Share and more', run: () => onMore(clip) },
  ]
}

export const openPerson = (pubkey: string, name?: string, avatar?: string) => openSheet({ type: 'person', pubkey, name, avatar })
export const expand = (clip: Clip) => useApp.setState({ expanded: clip })
