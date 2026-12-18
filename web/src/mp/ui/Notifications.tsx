import { useEffect } from 'react'
import { Bell, Heart, Mic, Repeat2, Zap } from 'lucide-react'
import { age } from '../core/nostr'
import { usePerson } from '../state/people'
import { markRead, refreshNotifications, useNotifications, type Item } from '../state/notifications'
import { openPerson } from './clipActions'
import { Avatar, Waiting } from './kit'
import { Sheet } from './Sheet'

const ICON = { like: Heart, repost: Repeat2, zap: Zap, reply: Mic }

export function NotificationsSheet() {
  const { items, loading } = useNotifications()
  useEffect(() => { void refreshNotifications() }, [])
  useEffect(() => { markRead() }, [items])
  return (
    <Sheet title="Notifications" done="Done">
      {items.length ? <div className="stack" style={{ gap: 8 }}>{items.map(i => <Row key={i.id} item={i} />)}</div> : loading ? <Waiting pad={60} /> : (
        <div className="center" style={{ padding: '70px 30px' }}>
          <Bell size={32} style={{ margin: '0 auto 10px', color: 'var(--icon)' }} /><div style={{ fontWeight: 500 }}>Nothing yet</div>
          <div className="meta" style={{ marginTop: 6 }}>Likes, reposts, zaps and voice replies on your clips show up here.</div>
        </div>
      )}
    </Sheet>
  )
}
function Row({ item }: { item: Item }) {
  const { name, avatar } = usePerson(item.actor)
  const Icon = ICON[item.icon]
  return (
    <button type="button" className="panel row press" style={{ gap: 12, padding: '8px 12px', minHeight: 60, borderRadius: 18, width: '100%' }} onClick={() => openPerson(item.actor, name, avatar)}>
      <span style={{ position: 'relative' }}><Avatar name={name} src={avatar} />
        <span style={{ position: 'absolute', right: -5, bottom: -5, width: 20, height: 20, borderRadius: 10, background: 'var(--accent)', color: 'var(--on-accent)', display: 'grid', placeItems: 'center' }}><Icon size={11} fill={item.icon === 'reply' || item.icon === 'repost' ? 'none' : 'currentColor'} strokeWidth={2.6} /></span></span>
      <span className="grow two" style={{ fontSize: 15 }}><b style={{ fontWeight: 600 }}>{name}</b> {item.text}</span>
      <span className="meta">{age(item.at)}</span>
    </button>
  )
}
