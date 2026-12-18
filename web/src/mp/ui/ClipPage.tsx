// A shared clip (/clip/<nevent>): plays without an account, and leads into MiniPod.
import { useEffect, useMemo, useState } from 'react'
import { nip19 } from 'nostr-tools'
import { ArrowRight } from 'lucide-react'
import { age, clock, isAllowedRelay, Kind } from '../core/nostr'
import { feedPlayer, usePlayer, usePlaying } from '../core/player'
import { clipFrom, titleOf, type Clip } from '../core/posts'
import { RelayPool } from '../core/pool'
import { pool } from '../core/relays'
import { useApp } from '../state/app'
import { fetchProfile, usePerson, want } from '../state/people'
import { Avatar, Bubble, BubblePaint, Mark, Note, PlayButton, seedOf, Waiting, Wave } from './kit'
import { APP_STORE, PLAY_STORE, Toasts, useThemeColor } from './page'

function parse(text: string): { id: string; relays: string[]; author?: string } | null {
  const t = text.trim().replace(/^nostr:/, '')
  if (/^[0-9a-f]{64}$/i.test(t)) return { id: t.toLowerCase(), relays: [] }
  try {
    const d = nip19.decode(t)
    if (d.type === 'nevent') return { id: d.data.id, relays: (d.data.relays ?? []).filter(isAllowedRelay).slice(0, 5), author: d.data.author }
    if (d.type === 'note') return { id: d.data, relays: [] }
  } catch { /* not a clip */ }
  return null
}

export function ClipPage({ identifier }: { identifier: string }) {
  const pointer = useMemo(() => parse(identifier), [identifier])
  const style = useApp(s => s.style)
  const [clip, setClip] = useState<Clip | null | undefined>(undefined)
  useThemeColor(style)

  useEffect(() => {
    if (!pointer) return
    let live = true
    const hints = pointer.relays.length ? new RelayPool(pointer.relays) : null
    const filter = [{ ids: [pointer.id] }]
    let found = false
    const ask = (p: RelayPool) => p.query(filter, { timeout: 7000, quorum: 1 }).then(e => { if (e[0] && live) { found = true; setClip(c => c ?? clipFrom(e[0])) } })
    if (pointer.author) want([pointer.author])
    const round = () => Promise.all([ask(pool), hints ? ask(hints) : null])
    // A relay can be slow to let us in, and it may be the only one holding the clip: ask twice.
    void round().then(async () => {
      if (!found && live) { await new Promise(r => setTimeout(r, 1500)); if (live) await round() }
      if (live) setClip(c => c ?? null)
      if (hints && pointer.author) void hints.query([{ kinds: [Kind.metadata], authors: [pointer.author], limit: 1 }], { timeout: 3000 }).finally(() => hints.close())
      else hints?.close()
    })
    return () => { live = false; hints?.close() }
  }, [pointer])
  useEffect(() => { if (clip) { document.title = `${titleOf(clip)} — MiniPod`; void fetchProfile(clip.pubkey) } }, [clip])

  return (
    <div className="mp" data-style={style}>
      <BubblePaint />
      <main className="scroll">
        <div className="col stack" style={{ minHeight: '100%', maxWidth: 520, padding: 'calc(24px + var(--safe-t)) 24px calc(24px + var(--safe-b))', gap: 22 }}>
          <a href="/" aria-label="MiniPod" style={{ margin: '0 auto' }}><Mark size={44} /></a>
          <div style={{ flex: 1 }} />
          {!pointer ? <Note>This clip link looks broken.</Note> : clip === undefined ? <Waiting /> : clip === null ? <Note>We couldn't find this clip on the relays we checked. It may have been deleted, or still be on its way. Try again in a moment.</Note> : <ClipCard clip={clip} />}
          <div style={{ flex: 1 }} />
          <div className="stack" style={{ gap: 10 }}>
            <a className="btn main press" href={pointer ? `/app?clip=${encodeURIComponent(identifier)}` : '/app'}>{clip ? 'Listen in MiniPod' : 'Open MiniPod'} <ArrowRight size={19} /></a>
            <div className="row" style={{ gap: 10 }}><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={APP_STORE}>App Store</a><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={PLAY_STORE}>Google Play</a></div>
            <p className="dim center" style={{ fontSize: 13.5 }}>Short voice clips from people, not algorithms. No account needed to listen.</p>
          </div>
        </div>
      </main>
      <Toasts />
    </div>
  )
}

function ClipCard({ clip }: { clip: Clip }) {
  const { name, avatar } = usePerson(clip.pubkey)
  const v = usePlayer(feedPlayer)
  const { current, playing } = usePlaying(feedPlayer, clip.id)
  const length = clip.duration || (current ? v.duration : 0)
  const toggle = () => (current ? feedPlayer.toggle() : feedPlayer.load(clip.id, clip.audioUrl))
  return (
    <Bubble playing style={{ padding: 18 }}>
      <div className="row" style={{ gap: 12 }}><Avatar name={name} src={avatar} size={44} /><div className="grow"><div className="one" style={{ fontWeight: 600 }}>{name}</div><div className="meta">{age(clip.timestamp)}</div></div></div>
      <h1 dir="auto" style={{ fontSize: 22, fontWeight: 600, lineHeight: 1.25, margin: '14px 0 6px', overflowWrap: 'anywhere' }}>{titleOf(clip)}</h1>
      {clip.description && <p className="dim two" dir="auto" style={{ fontSize: 15 }}>{clip.description}</p>}
      <div className="controls" style={{ marginTop: 12 }}>
        <PlayButton playing={playing} current onClick={toggle} />
        <Wave seed={seedOf(clip.id)} height={40} progress={current && v.duration ? v.time / v.duration : 0} onSeek={f => (current ? feedPlayer.seek(f) : toggle())} />
        <span className="time num">{length ? (current && v.duration ? `${clock(v.time)} / ${clock(length)}` : clock(length)) : ''}</span>
      </div>
    </Bubble>
  )
}
