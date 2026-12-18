// An invite (/u/<npub>) opened by someone who isn't signed in here: who it's from, and one way in.
// Phones go to the store; the invite goes along, so MiniPod opens on this person. On iPhone it goes
// by copy and paste (the app asks), on Android with the Play Store install itself. Nothing is tracked.
import { useMemo, type MouseEvent } from 'react'
import { ArrowRight } from 'lucide-react'
import { npubOf, pubkeyFrom } from '../core/nostr'
import { useApp } from '../state/app'
import { usePerson } from '../state/people'
import { Avatar, Mark, Note } from './kit'
import { APP_STORE, PLAY_STORE, useThemeColor } from './page'

const agent = navigator.userAgent
const ANDROID = /android/i.test(agent)
// iPads say they are Macs, but Macs have no touch screen.
const APPLE = /iphone|ipad|ipod/i.test(agent) || (/macintosh/i.test(agent) && navigator.maxTouchPoints > 1)

export function InvitePage({ identifier, onOpen }: { identifier: string; onOpen: () => void }) {
  const pubkey = useMemo(() => { try { return pubkeyFrom(identifier) } catch { return null } }, [identifier])
  const style = useApp(s => s.style)
  useThemeColor(style)
  return (
    <div className="mp" data-style={style}>
      <main className="scroll">
        <div className="col stack center" style={{ minHeight: '100%', maxWidth: 420, padding: 'calc(24px + var(--safe-t)) 24px calc(24px + var(--safe-b))', gap: 22 }}>
          <a href="/welcome" aria-label="MiniPod" style={{ margin: '0 auto' }}><Mark size={44} /></a>
          {pubkey ? <Invite pubkey={pubkey} onOpen={onOpen} /> : <>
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

function Invite({ pubkey, onOpen }: { pubkey: string; onOpen: () => void }) {
  const { name: shown, avatar, profile } = usePerson(pubkey)
  const name = profile?.name
  const npub = npubOf(pubkey)
  const play = `${PLAY_STORE}&referrer=${encodeURIComponent(`invite=${npub}`)}`
  const toAppStore = async (e: MouseEvent) => {
    e.preventDefault()
    try { await navigator.clipboard.writeText(`https://minipod.net/u/${npub}`) } catch { /* they can still come back to this page */ }
    location.href = APP_STORE
  }
  return <>
    <div style={{ flex: 1 }} />
    <div className="stack" style={{ alignItems: 'center', gap: 14 }}>
      <Avatar name={shown} src={avatar} size={92} />
      <h1 dir="auto" style={{ fontSize: 28, fontWeight: 700, lineHeight: 1.2, overflowWrap: 'anywhere' }}>{name ? `${name} invited you` : 'You’re invited'}</h1>
      <p className="dim" style={{ fontSize: 16.5 }}>Talk with your voice. Only you two hear it.</p>
    </div>
    <div style={{ flex: 1 }} />
    <div className="stack" style={{ gap: 12 }}>
      {APPLE ? <a className="btn main press" href={APP_STORE} onClick={toAppStore}>Get MiniPod to reply</a>
        : ANDROID ? <a className="btn main press" href={play}>Get MiniPod to reply</a>
          : <>
            <button type="button" className="btn main press" onClick={onOpen}>Talk in this browser <ArrowRight size={19} /></button>
            <div className="row" style={{ gap: 10 }}><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={APP_STORE}>App Store</a><a className="btn glass press" style={{ fontSize: 15, boxShadow: 'none' }} href={play}>Google Play</a></div>
          </>}
      <p className="dim" style={{ fontSize: 13.5 }}>Free. No email, no phone number.{APPLE && <><br />This also copies the invite, so MiniPod can open it.</>}</p>
      {(APPLE || ANDROID) && <a className="btn plain press" href={`minipod://u/${npub}`}>I have MiniPod. Open the chat</a>}
    </div>
  </>
}
