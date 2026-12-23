// Speak → Record, one step at a time: the big mic first, then who can hear it: everyone, or only your
// friends, or nobody but you. Mirrors iOS MPRecordView.swift and Android MPRecord.kt.
import { useEffect, useRef, useState, type ReactNode } from 'react'
import { ChevronDown, Globe, Lock, Mic, Trash2, Upload, User, type LucideIcon } from 'lucide-react'
import { hashtagsIn, isNews, languageName, MAX_HASHTAGS, NEWS_DAYS, parseHashtags, setSpokenLanguage, spokenChoices, spokenLanguage, TOPICS } from '../core/filters'
import { clock } from '../core/nostr'
import { FriendsClip, SendError } from '../core/private'
import { sidePlayer, usePlaying } from '../core/player'
import type { Recording } from '../core/recorder'
import { load, save } from '../core/storage'
import { haptic, openSheet, toast, useApp } from '../state/app'
import { me, useAuth } from '../state/auth'
import { firstName, shareWithFriends } from '../state/chats'
import { saveDraft } from '../state/drafts'
import { useFriends } from '../state/friends'
import { blocked, useList } from '../state/lists'
import { usePerson } from '../state/people'
import { postClip } from '../state/post'
import { cx, PlayButton } from './kit'
import { Bars, MicButton, useRecorder } from './mic'

export function Record() {
  const signedIn = !!useAuth(s => s.pubkey)
  const rec = useRecorder()
  const file = useRef<HTMLInputElement>(null)
  const hasClip = !!rec.clip && !rec.recording
  const seconds = rec.recording ? rec.seconds : rec.clip?.duration ?? 0

  if (!signedIn) return (
    <div className="col" style={{ padding: '12px 16px' }}>
      <div className="panel center stack" style={{ alignItems: 'center', gap: 14, padding: 20 }}>
        <Mic size={36} style={{ color: 'var(--icon)' }} />
        <div style={{ fontSize: 22, fontWeight: 700 }}>Share your voice</div>
        <p className="dim">Talk to everyone, or only to your friends.</p>
        <button type="button" className="btn main press" onClick={() => openSheet({ type: 'signIn' })}>Get started</button>
      </div>
    </div>
  )
  return (
    <div className="col stack" style={{ padding: '4px 16px 120px', minHeight: '100%', gap: 12 }}>
      {!hasClip && (
        <div className="center" style={{ paddingTop: 8 }}>
          <h1 style={{ fontSize: 24, fontWeight: 700, display: 'flex', gap: 8, alignItems: 'center', justifyContent: 'center' }}>
            {rec.recording ? <><span className="skel" style={{ width: 10, height: 10, borderRadius: 5, background: 'var(--rec)' }} /> Recording</> : 'Share your voice'}
          </h1>
          <p className="dim" style={{ marginTop: 6 }}>{rec.recording ? 'Speak naturally. Up to 2 minutes.' : 'Record first. You choose who hears it after.'}</p>
        </div>
      )}
      {!hasClip && <div style={{ flex: 1, minHeight: 12 }} />}
      <div className="stack center" style={{ alignItems: 'center', gap: 14 }}>
        {/* A small meter and clock, so the mic stays the main thing on the screen. */}
        {!hasClip && (
          <div className="stack" style={{ alignItems: 'center', gap: 6, paddingTop: 8 }} role="timer" aria-label={rec.recording ? `Recording, ${clock(seconds)} of 2 minutes` : 'Up to 2 minutes'}>
            <div style={{ width: 180, height: 30, overflow: 'hidden' }}><Bars rec={rec} /></div>
            <div className="row num" style={{ gap: 6, fontSize: 14, fontWeight: 500, fontFamily: 'ui-monospace, monospace', color: rec.recording ? 'var(--text)' : 'var(--dim)' }}>
              {rec.recording && <span style={{ width: 7, height: 7, borderRadius: 4, background: 'var(--rec)' }} />}{clock(seconds)} / 2:00
            </div>
          </div>
        )}
        <MicButton rec={rec} size={hasClip ? 92 : window.innerHeight < 520 ? 84 : 130} label="Record" bold />
        {hasClip ? <>
          <div className="num" style={{ fontSize: 34, fontWeight: 700 }}>{clock(seconds)}</div>
          <p className="dim">Listen back, then send</p>
        </> : <p className="dim" style={{ fontSize: 15, marginTop: 2 }}>{rec.recording ? (rec.holding ? 'Let go to finish' : 'Tap the button to stop') : 'Hold to talk, or tap to start'}</p>}
        {rec.error && <p role="alert" style={{ color: 'var(--danger)', fontSize: 14, maxWidth: 360 }}>{rec.error}</p>}
        {!hasClip && (
          // Upload: a quiet link under the mic. Kept in place while recording, so the mic doesn't move.
          <button type="button" className="row press" style={{ gap: 6, minHeight: 44, color: 'var(--signal)', fontSize: 15, fontWeight: 600, visibility: rec.recording ? 'hidden' : undefined }}
            aria-label="Upload an audio file. MP3, M4A, WAV or AAC" onClick={() => file.current?.click()}><Upload size={16} /> Upload an audio file</button>
        )}
        <input ref={file} type="file" accept="audio/*,.mp3,.m4a,.wav,.aac,.flac,.ogg,.opus,.aif,.aiff,.caf,.amr" hidden onChange={e => { const f = e.target.files?.[0]; e.target.value = ''; if (f) void rec.pick(f) }} />
      </div>
      {!hasClip && <div style={{ flex: 1, minHeight: 12 }} />}
      {hasClip && rec.clip && <PostPanel key={rec.clip.url} recording={rec.clip} onDone={rec.reset} onError={rec.setError} failed={!!rec.error} />}
    </div>
  )
}

const AUDIENCE_KEY = 'mp2.speakAudience'
type Audience = '' | 'everyone' | 'friends' | 'me'

/** Everything needed to send the clip, in one place. Also used for drafts. */
export function PostPanel({ recording, onDone, onError, failed, initial, isDraft }: {
  recording: Recording; onDone: () => void; onError: (e: string) => void; failed: boolean; initial?: { title: string; tags: string[]; language?: string }; isDraft?: boolean
}) {
  const [title, setTitle] = useState(initial?.title ?? '')
  const [tags, setTags] = useState<string[]>(initial?.tags ?? [])
  const [typed, setTyped] = useState('')
  const [open, setOpen] = useState(false)
  const [language, setLanguage] = useState(initial?.language ?? spokenLanguage())
  const [progress, setProgress] = useState(-1)
  const { current, playing } = usePlaying(sidePlayer, recording.url)
  // The last choice, or none until the first one, so a first clip is never public by accident.
  // Drafts were written for everyone.
  const [audience, setAudience] = useState<Audience>(() => (isDraft ? 'everyone' : load<Audience>(AUDIENCE_KEY, '')))
  const choose = (a: Audience) => { haptic(); if (a !== audience) setProblem(''); setAudience(a); save(AUDIENCE_KEY, a) }
  const list = useFriends(s => s.friends)
  useList(blocked)
  // Someone blocked hears nothing, also when still on the list.
  const friends = list.filter(p => !blocked.has(p))
  usePerson(friends[0] ?? '') // the name on the button
  const signerApp = useAuth(s => s.login?.type === 'bunker')
  /** The clip on its way to Friends, kept while someone hasn't got it yet. */
  const clip = useRef<FriendsClip | null>(null)
  const [sending, setSending] = useState(false)
  const [reached, setReached] = useState(0)
  const [problem, setProblem] = useState('')
  // Part of it is already with friends: finish or delete it, don't switch.
  const partly = !sending && reached > 0
  const busy = progress >= 0 || sending
  // A new recording may have started while this one was on its way; it must not be thrown away.
  const here = useRef(true)
  useEffect(() => { here.current = true; return () => { here.current = false } }, [])
  const done = () => { if (here.current) onDone() }

  const toFriends = async () => {
    if (!friends.length || busy) return
    sidePlayer.pause()
    setProblem('')
    setSending(true)
    try {
      const kept = clip.current
      // Trying again after some people got it: the same clip, only to the others.
      const c = kept?.delivered.size && !kept.onlyMe && kept.sender === me() ? kept : new FriendsClip(title.trim(), recording.blob, recording.duration, me(), friends)
      c.keepOnly(friends)
      clip.current = c
      setReached(c.delivered.size)
      if (c.waiting.length) await shareWithFriends(c, setReached)
      const missed = c.waiting
      if (!missed.length) {
        haptic(15)
        toast(c.delivered.size === 1 ? 'Sent to 1 friend' : `Sent to ${c.delivered.size} friends`, 'success')
        done()
        return
      }
      const names = missed.slice(0, 3).map(firstName).join(', ')
      setProblem(`${c.delivered.size} of ${c.friends.length} got it. Not yet: ${names}${missed.length > 3 ? ` and ${missed.length - 3} more` : ''}.`)
    } catch (e) { setProblem(e instanceof SendError ? e.message : "Couldn't send it. Try again.") }
    setSending(false)
  }

  const forMe = async () => {
    if (busy) return
    sidePlayer.pause()
    setProblem('')
    setSending(true)
    try {
      const kept = clip.current
      // Trying again: the same clip, so its audio isn't uploaded twice.
      const c = kept?.onlyMe && kept.sender === me() ? kept : new FriendsClip('', recording.blob, recording.duration, me(), [], true)
      c.title = title.trim()
      clip.current = c
      await shareWithFriends(c, () => {})
      haptic(15)
      toast("Saved for you. It's on Home, under Follow.", 'success')
      done()
      return
    } catch (e) { setProblem(e instanceof SendError ? e.message : "Couldn't save it. Try again.") }
    setSending(false)
  }

  const add = (more: string[], to = tags) => {
    const next = [...to]
    for (const t of more) {
      if (next.includes(t)) continue
      if (next.length >= MAX_HASHTAGS) { toast(`Up to ${MAX_HASHTAGS} hashtags`); break }
      next.push(t)
    }
    setTags(next)
    return next
  }
  const choices: string[] = []
  for (const t of TOPICS) {
    const name = t.name.toLowerCase(), subs = t.subs.map(s => s.toLowerCase())
    choices.push(name)
    if (tags.includes(name) || subs.some(s => tags.includes(s))) choices.push(...subs)
  }
  const shown = [...tags.filter(t => !choices.includes(t)), ...new Set(choices)]

  const post = async () => {
    const all = add(parseHashtags(typed))
    setTyped('')
    sidePlayer.pause()
    setProgress(0)
    onError('')
    try {
      await postClip(recording, { title, tags: all, language }, setProgress)
      toast('Posted', 'success')
      // A new person's first clip: nobody follows them yet, so the next step is to send it to family.
      if (load('mp.firstClip', '') === me()) { save('mp.firstClip', ''); openSheet({ type: 'shareMe' }) }
      done()
      useApp.setState({ newClip: false })
      useApp.getState().setTab('listen')
    } catch (e) { onError((e as Error).message) }
    setProgress(-1)
  }
  return (
    <div className="panel stack" style={{ gap: 12 }}>
      <div className="row" style={{ gap: 10 }}>
        <PlayButton playing={playing} current onClick={() => (current ? sidePlayer.toggle() : sidePlayer.load(recording.url, recording.url))} />
        <div className="grow"><div className="one" style={{ fontWeight: 600 }}>{recording.name ?? 'Your recording'}</div><div className="meta num">{clock(recording.duration)}</div></div>
        {!isDraft && <button type="button" className="press dim" aria-label="Discard clip" style={{ width: 44, height: 44, display: 'grid', placeItems: 'center' }} disabled={busy} onClick={() => { if (current) sidePlayer.stop(); onDone() }}><Trash2 size={19} /></button>}
      </div>
      <div className="field"><input value={title} maxLength={140} onChange={e => setTitle(e.target.value)} placeholder="Add a title (optional)" aria-label="Title (optional)" dir="auto" /></div>

      {!isDraft && (
        <div className="stack" role="radiogroup" aria-labelledby="who-hears" style={{ gap: 10 }}>
          <h2 id="who-hears" style={{ fontSize: 20, fontWeight: 700, color: 'var(--hi)', marginTop: 4 }}>Who can hear this?</h2>
          <Choice on={audience === 'everyone'} icon={Globe} title="Everyone" disabled={busy || partly} onClick={() => choose('everyone')}>On Listen. Anyone can play and share it.</Choice>
          <Choice on={audience === 'friends'} icon={Lock} title="Friends" disabled={busy} onClick={() => { choose('friends'); if (!friends.length) openSheet({ type: 'friends' }) }}>
            {!friends.length ? 'Only people you pick. You have none yet.' : friends.length === 1 ? `Only ${firstName(friends[0])}.` : `Only the ${friends.length} people you picked.`}
          </Choice>
          <Choice on={audience === 'me'} icon={User} title="Only me" disabled={busy || partly} onClick={() => choose('me')}>On your Home, under Follow. Nobody else can hear it.</Choice>
        </div>
      )}
      {audience === 'everyone' && <>
      <button type="button" className="row" style={{ gap: 8, minHeight: 40 }} aria-expanded={open} onClick={() => setOpen(!open)}>
        <span className="dim" style={{ fontSize: 15 }}>Hashtags</span><span className="grow" />
        <span className={cx('one', !tags.length && 'dim')} style={{ fontSize: 15, fontWeight: 600 }}>{tags.length ? tags.map(t => '#' + t).join(' ') : 'Help people find it'}</span>
        <ChevronDown size={14} strokeWidth={2.4} style={{ transform: open ? 'rotate(180deg)' : undefined, transition: 'transform .2s' }} />
      </button>
      {isNews([...tags, ...hashtagsIn(title)]) && <div className="meta">News leaves the feeds after {NEWS_DAYS} days. It stays on your profile.</div>}
      {open && <>
        <div className="chips" style={{ gap: 7 }}>
          {shown.map(t => { const on = tags.includes(t); return <button key={t} type="button" className={cx('chip press', on && 'on')} style={{ fontWeight: 600 }} aria-pressed={on} onClick={() => (on ? setTags(tags.filter(x => x !== t)) : add([t]))}>#{t}</button> })}
        </div>
        <div className="field"><span className="dim" style={{ fontWeight: 600 }}>#</span>
          <input value={typed} placeholder="Add your own" aria-label="Add your own hashtag" autoCapitalize="none" autoCorrect="off" spellCheck={false}
            onChange={e => { const v = e.target.value; if (/[ ,]$/.test(v)) { add(parseHashtags(v)); setTyped('') } else setTyped(v) }}
            onKeyDown={e => { if (e.key === 'Enter') { add(parseHashtags(typed)); setTyped('') } }} />
        </div>
      </>}

      <label className="row" style={{ gap: 8, minHeight: 40 }}><span className="dim grow" style={{ fontSize: 15 }}>Spoken in</span>
        <span className="glass row" style={{ position: 'relative', gap: 6, height: 38, borderRadius: 19, padding: '0 14px', fontSize: 15, fontWeight: 600, boxShadow: 'none' }}>
          {languageName(language)} <ChevronDown size={13} strokeWidth={2.4} />
          <select value={language} onChange={e => { setLanguage(e.target.value); setSpokenLanguage(e.target.value) }} aria-label="Spoken in" style={{ position: 'absolute', inset: 0, opacity: 0, width: '100%', fontSize: 16, color: '#000' }}>
            {spokenChoices().map(l => <option key={l.code} value={l.code}>{l.name}</option>)}
          </select>
        </span>
      </label>
      </>}
      {audience === 'friends' && <>
        {friends.length > 0 && <button type="button" className="btn plain press" style={{ minHeight: 40 }} onClick={() => openSheet({ type: 'friends' })}>Change friends</button>}
        {problem ? <p role="alert" className="center" style={{ color: 'var(--danger)', fontSize: 14 }}>{problem}</p>
          : signerApp && friends.length > 1 && <p className="dim center" style={{ fontSize: 14 }}>Your signer app may ask you once for each friend.</p>}
      </>}
      {audience === 'me' && problem && <p role="alert" className="center" style={{ color: 'var(--danger)', fontSize: 14 }}>{problem}</p>}
      {audience === 'me' ? (
        <button type="button" className="btn signal press" disabled={busy} onClick={() => void forMe()}>
          {sending ? <><span className="spin" /> Saving…</> : <><Lock size={17} strokeWidth={2.4} /> {problem ? 'Try again' : 'Save for only me'}</>}
        </button>
      ) : audience === 'friends' ? (
        <button type="button" className="btn signal press" disabled={busy} onClick={() => (friends.length ? void toFriends() : openSheet({ type: 'friends' }))}>
          {sending ? <><span className="spin" /> {reached ? `Sent to ${reached} of ${clip.current?.friends.length ?? friends.length}` : 'Sending…'}</>
            : !friends.length ? 'Choose friends' : <><Lock size={17} strokeWidth={2.4} /> {partly ? 'Try again' : friends.length === 1 ? `Send to ${firstName(friends[0])}` : `Send to ${friends.length} friends`}</>}
        </button>
      ) : (
        <button type="button" className="btn signal press" disabled={busy || !audience} onClick={() => void post()}>
          {progress >= 0 ? <><span className="spin" /> {progress > 0 && progress < 1 ? `Uploading ${Math.round(progress * 100)}%` : 'Posting…'}</> : audience ? 'Post for everyone' : 'Choose who can hear it'}
        </button>
      )}
      {failed && !busy && !isDraft && audience === 'everyone' && (
        <button type="button" className="btn plain press" onClick={() => void saveDraft(recording, { title, tags, language }).then(() => { toast('Saved to drafts', 'success'); onDone() }, () => toast("Couldn't save the draft", 'error'))}>Save as draft instead</button>
      )}
    </div>
  )
}

/** One of the answers to "Who can hear this?". */
function Choice({ on, icon: Icon, title, disabled, onClick, children }: { on: boolean; icon: LucideIcon; title: string; disabled: boolean; onClick: () => void; children: ReactNode }) {
  return (
    <button type="button" role="radio" aria-checked={on} className={cx('choice press', on && 'on')} disabled={disabled} onClick={onClick}>
      <Icon size={24} style={{ flex: 'none', color: on ? 'var(--signal)' : undefined }} />
      <span className="stack grow" style={{ gap: 2, textAlign: 'left' }}><b>{title}</b><span className="dim" style={{ fontSize: 14 }}>{children}</span></span>
      <span className={cx('checkcircle', on && 'on')} aria-hidden="true" />
    </button>
  )
}
