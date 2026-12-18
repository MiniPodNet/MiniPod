// Voice replies: the short thread inside a card, the full list, and the reply recorder.
import { useEffect, useState } from 'react'
import { Check, Heart, Mic, Pause, Play, Trash2 } from 'lucide-react'
import { age, clock } from '../core/nostr'
import { sidePlayer, usePlayer, usePlaying } from '../core/player'
import { titleOf, type Clip } from '../core/posts'
import { openSheet, useApp } from '../state/app'
import { useAuth } from '../state/auth'
import { feedPlayer } from '../core/player'
import { needsAccount, setHold } from '../state/feed'
import { usePerson } from '../state/people'
import { postReply } from '../state/post'
import { addReply, deleteReply, likeReply, loadReplies, useReplies } from '../state/replies'
import { Avatar, Bubble, cx, Note, seedOf, Waiting, Wave } from './kit'
import { Sheet } from './Sheet'
import { MicButton, useRecorder, PreviewButton } from './mic'

const replyTo = (clip: Clip) => needsAccount(() => openSheet({ type: 'reply', clip }))

export function ReplyRow({ parent, reply, compact = true }: { parent: Clip; reply: Clip; compact?: boolean }) {
  const { name, avatar } = usePerson(reply.pubkey)
  const { current, playing } = usePlaying(sidePlayer, reply.id)
  const me = useAuth(s => s.pubkey)
  const toggle = () => (current ? sidePlayer.toggle() : sidePlayer.load(reply.id, reply.audioUrl))
  return (
    <div className="reply">
      <Avatar name={name} src={avatar} size={compact ? 26 : 36} />
      <div className="grow">
        <div className="one" style={{ fontSize: 13.5 }}><b style={{ fontWeight: 500 }}>{name}</b><span className="dim"> · {age(reply.timestamp)}</span></div>
        <div className="line">
          <button type="button" className="rplay press" aria-label={`${playing ? 'Pause' : 'Play'} ${name}'s reply`} onClick={toggle}>
            {playing ? <Pause size={14} fill="currentColor" strokeWidth={0} /> : <Play size={14} fill="currentColor" strokeWidth={0} />}
          </button>
          <ReplyWave id={reply.id} current={current} />
          {reply.duration > 0 && <span className="num dim" style={{ fontSize: 12.5 }}>{clock(reply.duration)}</span>}
        </div>
      </div>
      <button type="button" className={cx('act press', reply.liked && 'on fill')} style={{ justifyContent: 'center', minWidth: 44 }} aria-pressed={reply.liked} aria-label={`Like reply, ${reply.likes}`}
        onClick={() => needsAccount(() => likeReply(parent.id, reply))}>
        <Heart size={17} strokeWidth={1.8} />{reply.likes > 0 && <span className="num">{reply.likes}</span>}
      </button>
      {!compact && reply.pubkey === me && (
        <button type="button" className="press dim" style={{ width: 40, height: 40, display: 'grid', placeItems: 'center' }} aria-label="Delete your reply"
          onClick={() => openSheet({
            type: 'actions', title: 'Delete your reply?', message: 'MiniPod asks every relay to remove it. Most do, but some may keep a copy.',
            actions: [{ label: 'Delete', destructive: true, run: () => { if (current) sidePlayer.stop(); void deleteReply(parent.id, reply) } }],
          })}><Trash2 size={17} /></button>
      )}
    </div>
  )
}

function ReplyWave({ id, current }: { id: string; current: boolean }) {
  const v = usePlayer(sidePlayer)
  return <Wave seed={seedOf(id)} height={20} gap={2.5} progress={current && v.duration ? v.time / v.duration : 0} />
}

export function Thread({ clip }: { clip: Clip }) {
  const list = useReplies(s => s.lists[clip.id])
  useEffect(() => { void loadReplies(clip.id) }, [clip.id])
  const items = list?.items ?? []
  return (
    <div className="thread">
      {!items.length && (!list || list.loading ? <Waiting pad={10} /> : <p className="dim" style={{ fontSize: 13.5, padding: '8px 0' }}>No replies yet. Be the first.</p>)}
      {items.slice(0, 3).map(r => <ReplyRow key={r.id} parent={clip} reply={r} />)}
      {items.length > 3 && <button type="button" className="dim" style={{ fontSize: 13.5, minHeight: 36 }} onClick={() => openSheet({ type: 'replies', clip })}>View all {items.length} replies</button>}
      <button type="button" className="glass press row" style={{ gap: 7, height: 38, borderRadius: 19, padding: '0 13px', fontSize: 14, fontWeight: 500, marginTop: 4, boxShadow: 'none' }} onClick={() => replyTo(clip)}>
        <Mic size={16} /> Reply with your voice
      </button>
    </div>
  )
}

export function RepliesSheet({ clip }: { clip: Clip }) {
  const list = useReplies(s => s.lists[clip.id])
  const close = useApp(s => s.close)
  useEffect(() => { void loadReplies(clip.id); return () => sidePlayer.pause() }, [clip.id])
  const items = list?.items ?? []
  return (
    <Sheet title={items.length === 0 ? 'Voice replies' : items.length === 1 ? '1 voice reply' : `${items.length} voice replies`} done="Done">
      <p className="dim two" dir="auto" style={{ fontSize: 15, marginBottom: 10 }}>On: {titleOf(clip)}</p>
      <button type="button" className="btn main press" style={{ marginBottom: 14 }} onClick={() => { close(); replyTo(clip) }}><Mic size={19} /> Reply with your voice</button>
      {!items.length && (!list || list.loading ? <Waiting /> : <Note>No replies yet. Be the first.</Note>)}
      <div className="stack" style={{ gap: 10 }}>
        {items.map(r => <Bubble key={r.id} style={{ padding: '4px 12px' }} radius={22}><ReplyRow parent={clip} reply={r} compact={false} /></Bubble>)}
      </div>
    </Sheet>
  )
}

export function ReplySheet({ clip }: { clip: Clip }) {
  const close = useApp(s => s.close)
  const { name, avatar } = usePerson(clip.pubkey)
  const rec = useRecorder()
  const [sending, setSending] = useState(false)
  const [sent, setSent] = useState(false)
  const [progress, setProgress] = useState(0)

  useEffect(() => {
    // The feed waits while a reply is recorded.
    setHold(true)
    feedPlayer.pause()
    sidePlayer.pause()
    return () => setHold(false)
  }, [])

  const send = async () => {
    if (!rec.clip) return
    sidePlayer.pause()
    setSending(true)
    rec.setError('')
    try {
      const reply = await postReply(rec.clip, clip, setProgress)
      if (reply) addReply(clip.id, reply)
      setSent(true)
    } catch (e) {
      rec.setError((e as Error).message)
    }
    setSending(false)
  }

  if (sent) return (
    <Sheet>
      <div className="stack center" style={{ height: '100%', alignItems: 'center', justifyContent: 'center', gap: 14 }}>
        <span style={{ width: 84, height: 84, borderRadius: 42, background: 'var(--accent)', color: 'var(--on-accent)', display: 'grid', placeItems: 'center' }}><Check size={40} strokeWidth={3} /></span>
        <h2 style={{ fontSize: 26 }}>Reply sent</h2>
        <p className="dim" style={{ fontSize: 15 }}>{name} and other listeners can hear it under the clip.</p>
        <button type="button" className="btn main press" style={{ marginTop: 20 }} onClick={close}>Back to listening</button>
      </div>
    </Sheet>
  )
  return (
    <Sheet title="Your voice reply" cancel="Cancel" locked={rec.recording || sending} onCancel={() => { rec.reset(); close() }}>
      <div className="stack center" style={{ minHeight: '100%', alignItems: 'center', gap: 16 }}>
        <Bubble style={{ width: '100%', padding: 12, textAlign: 'left' }} radius={22}>
          <div className="row" style={{ gap: 10 }}>
            <Avatar name={name} src={avatar} />
            <div className="grow"><div className="meta one">Replying to {name}</div><div className="two" dir="auto" style={{ fontWeight: 600 }}>{titleOf(clip)}</div></div>
          </div>
        </Bubble>
        <div style={{ flex: 1 }} />
        <MicButton rec={rec} size={120} label="Record your reply" />
        <div className="num" style={{ fontSize: 30, fontWeight: 700, marginTop: 8 }}>{clock(rec.recording ? rec.seconds : rec.clip?.duration ?? 0)}</div>
        <p className="dim" style={{ fontSize: 15 }}>
          {rec.recording ? (rec.holding ? 'Let go to finish' : 'Tap to stop · up to 2 minutes') : rec.clip ? 'Listen back, then send. Hold the mic to record again.' : 'Hold to talk, or tap to start'}
        </p>
        {rec.error && <p style={{ color: 'var(--danger)', fontSize: 14 }}>{rec.error}</p>}
        <div style={{ flex: 1 }} />
        {rec.clip && !rec.recording && (
          <div className="stack" style={{ gap: 10, width: '100%' }}>
            <div className="row" style={{ gap: 10 }}>
              <PreviewButton recording={rec.clip} />
              <button type="button" className="circle glass press" style={{ width: 52, height: 52 }} aria-label="Discard and record again" onClick={() => { sidePlayer.stop(); rec.reset() }}><Trash2 size={19} /></button>
            </div>
            <button type="button" className="btn main press" disabled={sending} onClick={() => void send()}>
              {sending ? <><span className="spin" /> {progress > 0 && progress < 1 ? `Uploading ${Math.round(progress * 100)}%` : 'Sending…'}</> : 'Send reply'}
            </button>
          </div>
        )}
      </div>
    </Sheet>
  )
}
