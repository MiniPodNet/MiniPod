// Someone's own link (/p/<code>, or the long /u/<npub>) opened by someone who isn't signed in here:
// who they are, the start of their latest public clip, and one way in. Phones go to the store and the
// link goes along: on iPhone by copy and paste (the app asks), on Android with the install itself.
// Nothing is tracked.
import { useEffect, useMemo, useState } from 'react'
import { ArrowRight } from 'lucide-react'
import { npubOf, pubkeyFrom } from '../core/nostr'
import { clipFrom, type Clip } from '../core/posts'
import { pool } from '../core/relays'
import type { ShortLink } from '../core/links'
import { useApp } from '../state/app'
import { usePerson } from '../state/people'
import { ClipCard } from './ClipPage'
import { Avatar, BubblePaint, Mark, Note } from './kit'
import { APPLE, ANDROID, JoinButtons } from './LinkInvite'
import { APP_STORE, PLAY_STORE, useThemeColor } from './page'

export function InvitePage({ identifier = '', pubkey: known, link, onOpen }: { identifier?: string; pubkey?: string; link?: ShortLink; onOpen: () => void }) {
  const pubkey = useMemo(() => { if (known) return known; try { return pubkeyFrom(identifier) } catch { return null } }, [identifier, known])
  // Someone's page shared by anyone: it doesn't say that they invited you.
  const [profile] = useState(() => link ? !!link.profile : new URLSearchParams(location.search).has('profile'))
  const style = useApp(s => s.style)
  useThemeColor(style)
  return (
    <div className="mp" data-style={style}>
      <BubblePaint />
      <main className="scroll">
        <div className="col stack center" style={{ minHeight: '100%', maxWidth: 420, padding: 'calc(24px + var(--safe-t)) 24px calc(24px + var(--safe-b))', gap: 22 }}>
          <a href="/welcome" aria-label="MiniPod" style={{ margin: '0 auto' }}><Mark size={44} /></a>
          {pubkey ? <Person pubkey={pubkey} shared={profile} link={link} onOpen={onOpen} /> : <>
            <div style={{ flex: 1 }} />
            <Note>This invite link looks broken. Ask for a new one.</Note>
            <div style={{ flex: 1 }} />
            <a className="btn main press" href="/welcome">See MiniPod <ArrowRight size={19} /></a>
          </>}
        </div>
      </main>
    </div>
  )
}

function Person({ pubkey, shared, link, onOpen }: { pubkey: string; shared: boolean; link?: ShortLink; onOpen: () => void }) {
  const { name: shown, avatar, profile } = usePerson(pubkey)
  const [clips, setClips] = useState<Clip[]>([])
  useEffect(() => {
    let live = true
    void pool.query([{ authors: [pubkey], kinds: [1222], limit: 6 }], { timeout: 6000, quorum: 0.6 }).then(events => {
      const found = events.filter(e => e.pubkey === pubkey).sort((a, b) => b.created_at - a.created_at).map(clipFrom).filter((c): c is Clip => !!c)
      if (live) setClips(found.slice(0, 1))
    }, () => {})
    return () => { live = false }
  }, [pubkey])
  return <>
    <div style={{ flex: 1 }} />
    <div className="stack" style={{ alignItems: 'center', gap: 14 }}>
      <Avatar name={shown} src={avatar} size={92} />
      <h1 dir="auto" style={{ fontSize: 28, fontWeight: 700, lineHeight: 1.2, overflowWrap: 'anywhere' }}>{shared ? profile?.name ?? 'Someone on MiniPod' : profile?.name ? `${profile.name} invited you` : 'You’re invited'}</h1>
      <p className="dim" style={{ fontSize: 16.5 }}>{shared ? 'Hear their voice on MiniPod.' : 'Hear their voice, and talk with them. Only you two hear your chat.'}</p>
    </div>
    {clips.map(c => <div key={c.id} style={{ textAlign: 'left' }}><ClipCard clip={c} small /></div>)}
    <div style={{ flex: 1 }} />
    {link ? <JoinButtons link={link} label="Join MiniPod" onBrowser={onOpen} /> : <LongLinkButtons npub={npubOf(pubkey)} shared={shared} onOpen={onOpen} />}
  </>
}

/** The same way in for the long links shared before there were short ones. */
function LongLinkButtons({ npub, shared, onOpen }: { npub: string; shared: boolean; onOpen: () => void }) {
  const play = shared ? PLAY_STORE : `${PLAY_STORE}&referrer=${encodeURIComponent(`invite=${npub}`)}`
  return (
    <div className="stack" style={{ gap: 12 }}>
      {APPLE ? <a className="btn main press" href={APP_STORE} onClick={async e => {
        e.preventDefault()
        try { await navigator.clipboard.writeText(`https://minipod.net/u/${npub}${shared ? '?profile' : ''}`) } catch { /* they can still come back to this page */ }
        location.href = APP_STORE
      }}>Join MiniPod</a>
        : ANDROID ? <a className="btn main press" href={play}>Join MiniPod</a>
          : <>
            <button type="button" className="btn main press" onClick={onOpen}>Join MiniPod <ArrowRight size={19} /></button>
            <div className="row" style={{ gap: 10 }}><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={APP_STORE}>App Store</a><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={play}>Google Play</a></div>
          </>}
      <p className="dim" style={{ fontSize: 13.5 }}>Free. No email, no phone number.{APPLE && <><br />This also copies the {shared ? 'link' : 'invite'}, so MiniPod can open it.</>}</p>
      {(APPLE || ANDROID) && <a className="btn plain press" href={`minipod://u/${npub}${shared ? '?profile' : ''}`}>I have MiniPod. Open {shared ? 'their page' : 'the chat'}</a>}
    </div>
  )
}
