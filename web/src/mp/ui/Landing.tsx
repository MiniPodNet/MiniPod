// minipod.net for someone new: what MiniPod is, and three ways in. One page, no scrolling.
import { ArrowRight } from 'lucide-react'
import { useApp } from '../state/app'
import { APP_STORE, PLAY_STORE, useThemeColor } from './page'
import { seedOf, Wordmark } from './kit'
import './landing.css'

export function Landing({ onOpen }: { onOpen: () => void }) {
  const style = useApp(s => s.style)
  useThemeColor(style)
  return (
    <div className="mp land" data-style={style}>
      <Art />
      <main>
        <h1><Wordmark /></h1>
        <p className="lead"><span>Your voice.</span> <span>Your people.</span> <span>Your account.</span></p>
        <p className="about">Short voice clips from people, not algorithms. Listen hands-free, reply with your voice, and keep your own account. No ads, no tracking.</p>
        <div className="ways">
          <button type="button" className="way open press" onClick={onOpen}>Open MiniPod <ArrowRight size={20} /></button>
          <a className="way press" href={APP_STORE} target="_blank" rel="noreferrer"><Apple /> App Store</a>
          <a className="way press" href={PLAY_STORE} target="_blank" rel="noreferrer"><PlayLogo /> Google Play</a>
        </div>
      </main>
      <footer><a href="/terms">Terms</a><a href="/privacy">Privacy</a><a href="/community">Community</a></footer>
    </div>
  )
}

/** Three speech bubbles, each a voice: MiniPod's own picture. */
function Art() {
  return (
    <div className="art" aria-hidden="true">
      <Bubble className="b1" id="minipod-one" played={0.42} play />
      <Bubble className="b2" id="second-voice" played={0} />
      <Bubble className="b3" id="third-reply" played={0.7} />
    </div>
  )
}
function Bubble({ className, id, played, play }: { className: string; id: string; played: number; play?: boolean }) {
  const seed = seedOf(id), n = 44
  return (
    <svg className={className} viewBox="-12 -2 344 124" fill="none">
      <path d="M32 0H288a32 32 0 0 1 32 32V86a32 32 0 0 1-32 32H18L-9 118Q-1 114 0 96V32A32 32 0 0 1 32 0Z" className="skin" />
      <circle cx="54" cy="59" r="26" className={play ? 'dot main' : 'dot'} />
      {play ? <path d="M47 47.5v23l20-11.5z" className="tri" /> : <path d="M47 47.5v23l20-11.5z" className="tri quiet" />}
      {Array.from({ length: n }, (_, i) => {
        const w = Math.abs(Math.sin((i + 3) * ((seed % 97) * 0.13 + 2.4) * 0.61))
        const h = 56 * ((i * 7 + seed * 3) % 11 === 0 ? 0.62 + w * 0.3 : 0.18 + w * 0.34)
        return <rect key={i} x={98 + i * 4.6} y={59 - h / 2} width="2.4" height={h} rx="1.2" className={i / n < played ? 'bar on' : 'bar'} style={{ animationDelay: `${(i % 9) * 0.13}s` }} />
      })}
    </svg>
  )
}

const Apple = () => <svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M16.4 12.7c0-2.5 2-3.7 2.1-3.8-1.1-1.7-2.9-1.9-3.5-1.9-1.5-.2-2.9.9-3.7.9-.8 0-1.9-.9-3.2-.8-1.6 0-3.1.9-4 2.4-1.700 3-.4 7.300 1.200 9.700.8 1.200 1.800 2.500 3 2.400 1.200 0 1.700-.8 3.200-.8s1.900.8 3.200.8c1.300 0 2.200-1.200 3-2.400.9-1.400 1.300-2.700 1.300-2.800-.1 0-2.600-1-2.600-3.700zM14 5.500c.7-.8 1.100-1.900 1-3-1 0-2.100.7-2.800 1.500-.6.700-1.200 1.800-1 2.900 1.100.1 2.200-.6 2.800-1.400z" /></svg>
const PlayLogo = () => <svg width="20" height="22" viewBox="0 0 20 22" aria-hidden="true"><path fill="#00c3ff" d="M.6.5C.2.800 0 1.300 0 2v18c0 .7.200 1.200.6 1.500L10.500 11z" /><path fill="#00e676" d="M.6.500 10.500 11l3.300-3.400L2.300.700C1.600.300 1 .200.600.500z" /><path fill="#ff3a44" d="M.6 21.500 10.500 11l3.300 3.400-11.500 6.900c-.7.400-1.300.5-1.700.200z" /><path fill="#ffd400" d="M18.900 9.900 13.800 7.600 10.500 11l3.300 3.400 5.100-2.300c1.400-.7 1.400-1.600 0-2.200z" /></svg>
