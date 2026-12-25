// Sign in. New people: one screen and one tap, nobody has to see a key to start. People already on
// Nostr: a signer app, a browser extension, or paste a key, backup or bunker link. Mirrors iOS MPSignInView.
import { useEffect, useRef, useState } from 'react'
import * as nip49 from 'nostr-tools/nip49'
import { bytesToHex } from '@noble/hashes/utils'
import { Copy, ExternalLink, KeyRound, Puzzle, QrCode } from 'lucide-react'
import { RemoteSigner } from '../core/nip46'
import { SIGNER_RELAYS } from '../core/relays'
import { save } from '../core/storage'
import { toast, useApp } from '../state/app'
import { createAccount, hasExtension, me, signInWithExtension, signInWithKey, signInWithSigner, useAuth } from '../state/auth'
import { npubOf, publishNewProfile, usePerson, useProfile } from '../state/people'
import { followOnJoin } from '../state/social'
import { tellInviter } from '../state/chats'
import { putInviterOnTop } from '../state/feed'
import { MINIPICKS_OWNER } from '../core/nostr'
import { copy, Mark, Spinner, Switch } from './kit'
import { Qr } from './Qr'
import { Sheet } from './Sheet'

type Step = 'start' | 'signIn' | 'signer'

// Chrome and other Chromium browsers can keep the key with the person's saved passwords.
type Vault = { new(d: { id: string; password: string; name?: string }): Credential }
const vault = () => (window as unknown as { PasswordCredential?: Vault }).PasswordCredential
const canKeep = () => !!vault() && !!navigator.credentials

async function keepInBrowser(nsec: string, npub: string, name: string): Promise<boolean> {
  const V = vault()
  if (!V) return false
  try { await navigator.credentials.store(new V({ id: name ? `${name} (${npub.slice(0, 12)}…)` : npub, password: nsec, name: name || 'MiniPod' })); return true } catch { return false }
}

/** invitedBy: who sent the invite link that brought them here. linkAuthor: whose clip link it was. */
export function SignInSheet({ invitedBy, linkAuthor }: { invitedBy?: string; linkAuthor?: string }) {
  const inviter = useProfile(invitedBy ?? '')?.name
  const close = useApp(s => s.close)
  const [step, setStep] = useState<Step>('start')
  const [name, setName] = useState('')
  // A copy with the saved passwords is the person's choice, so it starts off.
  const [keep, setKeep] = useState(false)
  // Off on a shared computer: the account is kept only by this tab and goes when it closes.
  const [stay, setStay] = useState(true)
  const stayRef = useRef(stay)
  useEffect(() => { stayRef.current = stay }, [stay])
  // Suggested at sign-up and shown ticked; only the ones still ticked are followed, when they tap Create.
  const joinPeople = [...new Set([MINIPICKS_OWNER, invitedBy, linkAuthor].filter((p): p is string => !!p))]
  const [notFollowing, setNotFollowing] = useState<ReadonlySet<string>>(new Set())
  const [pasted, setPasted] = useState('')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [invite, setInvite] = useState<{ signer: RemoteSigner; secret: string } | null>(null)
  const [showQr, setShowQr] = useState(false)
  const [authUrl, setAuthUrl] = useState('')
  const open = useRef<RemoteSigner | null>(null)

  useEffect(() => () => { open.current?.close() }, [])
  const go = (s: Step) => { setError(''); setStep(s) }
  const done = (text: string) => { open.current = null; toast(text, 'success'); close() }

  const text = pasted.trim().replace(/^nostr:/i, '')
  const kind = /^ncryptsec1/i.test(text) ? 'backup' : /^bunker:\/\//i.test(text) ? 'bunker' : 'key'

  const create = async () => {
    setError('')
    try {
      const nsec = createAccount()
      save('mp.firstClip', me())
      const newName = name.trim()
      if (newName) void publishNewProfile(newName)
      // Only who they left ticked: following is public on Nostr, so nothing is published unseen.
      void followOnJoin(joinPeople.filter(p => !notFollowing.has(p)))
      if (invitedBy) { void tellInviter(invitedBy); void putInviterOnTop(invitedBy) }
      // The browser doesn't say whether the person agreed to keep it, so Settings still offers a backup.
      const offered = keep && canKeep() && await keepInBrowser(nsec, npubOf(me()), newName)
      done(offered ? 'Welcome to MiniPod' : 'Welcome. Back up your key in Settings')
    } catch { setError("Couldn't save your key in this browser. Please try again.") }
  }
  const fromSaved = async () => {
    setError('')
    try {
      const c = await navigator.credentials.get({ password: true, mediation: 'required' } as CredentialRequestOptions) as (Credential & { password?: string }) | null
      if (!c?.password) return
      signInWithKey(c.password, stayRef.current)
      done('Welcome back')
    } catch (e) { setError((e as Error).message) }
  }
  const submit = async () => {
    setError('')
    setBusy(true)
    try {
      if (kind === 'backup') {
        await new Promise(r => setTimeout(r, 40))   // lets the spinner show: opening a backup is slow on purpose
        let key: Uint8Array
        try { key = nip49.decrypt(text.toLowerCase(), password) } catch (e) {
          throw new Error(/memory|invalid ncryptsec|checksum|bech32/i.test((e as Error).message) ? "That isn't a complete encrypted backup. It should start with ncryptsec1." : 'Wrong password for this backup.')
        }
        signInWithKey(bytesToHex(key), stayRef.current)
        useAuth.getState().markBackedUp()
      } else if (kind === 'bunker') {
        const b = RemoteSigner.parse(text)
        if (!b) throw new Error("That bunker link isn't complete.")
        const signer = new RemoteSigner(b)
        open.current = signer
        signer.onAuthUrl = setAuthUrl
        signInWithSigner(signer, await signer.connect(b.secret), stayRef.current)
      } else signInWithKey(text, stayRef.current)
      done('Signed in')
    } catch (e) { setError((e as Error).message) }
    setBusy(false)
  }
  const invitation = () => {
    open.current?.close()
    const signer = new RemoteSigner({ remote: '', relays: SIGNER_RELAYS })
    const secret = bytesToHex(crypto.getRandomValues(new Uint8Array(12)))
    open.current = signer
    signer.onAuthUrl = setAuthUrl
    setInvite({ signer, secret })
    setError('')
    // Listens from the moment the screen opens, so it doesn't matter how the signer gets the link.
    signer.waitForSigner(secret).then(pubkey => { signInWithSigner(signer, pubkey, stayRef.current); done('Signed in') }, (e: Error) => {
      if (open.current !== signer) return
      setInvite(null)
      setError(e.message)
    })
    return signer.invitationUri(secret)
  }
  const back = () => {
    if (step === 'signer') { open.current?.close(); open.current = null; setInvite(null); setShowQr(false); go('signIn') } else { setPasted(''); setPassword(''); go('start') }
  }
  const phone = matchMedia('(pointer: coarse)').matches

  return (
    <Sheet title="" cancel={step === 'start' ? 'Cancel' : undefined} onBack={step === 'start' ? undefined : back} locked={busy} onCancel={close}>
      <div className="stack" style={{ gap: 14, maxWidth: 420, margin: '0 auto' }}>
        {step === 'start' && <>
          <div style={{ display: 'grid', placeItems: 'center', paddingTop: 12 }}><Mark size={64} /></div>
          <div className="center" style={{ marginBottom: 10 }}>
            <h1 dir="auto" style={{ fontSize: 26, fontWeight: 700, overflowWrap: 'anywhere' }}>{!invitedBy ? 'Welcome to MiniPod' : inviter ? `${inviter} invited you` : 'You’re invited'}</h1>
            <p className="dim" style={{ fontSize: 15, marginTop: 6 }}>{invitedBy ? 'Join to start talking. No email, no phone number.' : 'Reply with your voice, follow people and post your own clips. No email, no phone number.'}</p>
          </div>
          <form className="stack" style={{ gap: 14 }} onSubmit={e => { e.preventDefault(); if (!invitedBy || name.trim()) void create() }}>
            <div className="field"><input value={name} maxLength={40} onChange={e => setName(e.target.value)} placeholder={invitedBy ? 'Your name' : 'Your name (optional)'} aria-label={invitedBy ? 'Your name' : 'Your name, optional'} autoComplete="nickname" /></div>
            {invitedBy && <p className="dim" dir="auto" style={{ fontSize: 13, padding: '0 4px' }}>So {inviter ?? 'they'} can see it’s you. Your name is public.</p>}
            {canKeep() ? <Switch on={keep} onChange={setKeep} title="Keep a copy with my saved passwords" detail="Brings your account back on your other devices. Your browser keeps it, not MiniPod." />
              : <p className="dim" style={{ fontSize: 13, padding: '0 4px' }}>Your account is kept in this browser. Make a backup in Settings, so clearing the browser can't lose it.</p>}
            {joinPeople.map(p => <JoinFollow key={p} pubkey={p} invited={p === invitedBy} on={!notFollowing.has(p)}
              onChange={on => setNotFollowing(s => { const n = new Set(s); if (on) n.delete(p); else n.add(p); return n })} />)}
            <button type="submit" className="btn main press" disabled={!!invitedBy && !name.trim()}>{invitedBy ? 'Start talking' : 'Create account'}</button>
            {invitedBy && !name.trim() && <button type="button" className="btn plain press" onClick={() => void create()}>Skip, join without a name</button>}
          </form>
          <button type="button" className="btn glass press" style={{ minHeight: 46, fontSize: 15 }} onClick={() => go('signIn')}><KeyRound size={17} /> I already use Nostr</button>
          <p className="dim center" style={{ fontSize: 12.5, marginTop: 6 }}>{invitedBy && `${inviter ?? 'The person who invited you'} will see that you joined. `}By continuing you agree to the Terms. Clips you post for everyone are public on Nostr. Friends clips, groups and chats are end-to-end encrypted.</p>
          <p className="center" style={{ fontSize: 13, fontWeight: 500, display: 'flex', gap: 18, justifyContent: 'center' }}><a className="textlink" href="/terms" target="_blank" rel="noreferrer">Terms</a><a className="textlink" href="/privacy" target="_blank" rel="noreferrer">Privacy</a></p>
        </>}
        {step === 'signIn' && <>
          <Title text="Sign in with Nostr" detail="A signer app is the safest way: your key never reaches MiniPod." />
          {/* An installed extension comes first: like a signer app, it keeps the key away from MiniPod. */}
          {hasExtension() && <button type="button" className="btn main press" onClick={() => void signInWithExtension(stayRef.current).then(() => done('Signed in'), (e: Error) => setError(e.message))}><Puzzle size={18} /> Use my browser extension</button>}
          <button type="button" className={hasExtension() ? 'btn glass press' : 'btn main press'} style={hasExtension() ? { minHeight: 48, fontSize: 15 } : undefined} onClick={() => { const uri = invitation(); go('signer'); if (phone) window.location.href = uri; else setShowQr(true) }}>{phone ? 'Open my signer app' : 'Use my signer app'}</button>
          <p className="dim center" style={{ fontSize: 13 }}>Primal, Clave, Amber or another signer</p>
          {canKeep() && <button type="button" className="btn glass press" style={{ minHeight: 48, fontSize: 15 }} onClick={() => void fromSaved()}><KeyRound size={17} /> Use a saved password</button>}
          <div className="row dim" style={{ gap: 12, fontSize: 13 }}><span style={{ flex: 1, height: 1, background: 'var(--rim)' }} /> or paste <span style={{ flex: 1, height: 1, background: 'var(--rim)' }} /></div>
          <form className="stack" style={{ gap: 14 }} onSubmit={e => { e.preventDefault(); if (text && !busy) void submit() }}>
            <div className="field"><input type="password" value={pasted} onChange={e => { setPasted(e.target.value); setError('') }} placeholder="nsec, backup or bunker link" aria-label="Private key, encrypted backup or bunker link" autoComplete="off" autoCapitalize="none" spellCheck={false} data-1p-ignore /></div>
            {kind === 'backup' && <div className="field"><input type="password" value={password} onChange={e => setPassword(e.target.value)} placeholder="Password of this backup" aria-label="Password of this backup" autoComplete="off" /></div>}
            <button type="submit" className="btn glass press" disabled={!text || busy || (kind === 'backup' && !password)} style={!text ? { color: 'var(--dim)' } : undefined}>
              {busy ? <><Spinner /> {kind === 'backup' ? 'Opening backup…' : kind === 'bunker' ? 'Waiting for your signer…' : 'Signing in…'}</> : 'Sign in'}
            </button>
          </form>
          <p className="dim center" style={{ fontSize: 13 }}>A pasted key is kept only in this browser.</p>
          <Switch on={stay} onChange={setStay} title="Stay signed in on this browser"
            detail={stay ? 'Turn this off on a shared computer.' : "You'll be signed out when this tab closes, and what MiniPod kept for this account here is deleted."} />
        </>}
        {step === 'signer' && <>
          <Title text="Approve in your signer" detail="Approve MiniPod there, then come back here." />
          {invite ? <>
            <a className="btn glass press" style={{ minHeight: 46, fontSize: 15 }} href={invite.signer.invitationUri(invite.secret)}><ExternalLink size={17} /> Open my signer app</a>
            <div className="row dim" style={{ justifyContent: 'center', gap: 10, fontSize: 15 }}><Spinner /> Waiting for your signer…</div>
            <button type="button" className="btn glass press" style={{ minHeight: 46, fontSize: 15 }} aria-expanded={showQr} onClick={() => setShowQr(!showQr)}><QrCode size={17} /> {showQr ? 'Hide code' : 'Signer on another device'}</button>
            {showQr && <>
              <Qr text={invite.signer.invitationUri(invite.secret, false)} label="Sign-in code for your signer app" />
              <button type="button" className="btn glass press" style={{ minHeight: 46, fontSize: 15 }} onClick={() => void copy(invite.signer.invitationUri(invite.secret)).then(() => toast('Link copied. Paste it in your signer', 'success'))}><Copy size={16} /> Copy link</button>
            </>}
          </> : <button type="button" className="btn main press" onClick={invitation}>Try again</button>}
        </>}
        {authUrl && <a className="btn main press" href={authUrl} target="_blank" rel="noreferrer noopener" onClick={() => setAuthUrl('')}>Approve in the browser</a>}
        {error && <div className="error" role="alert">{error}</div>}
      </div>
    </Sheet>
  )
}

const Title = ({ text, detail }: { text: string; detail: string }) => <div className="center" style={{ paddingTop: 8 }}><h1 style={{ fontSize: 24, fontWeight: 700 }}>{text}</h1><p className="dim" style={{ fontSize: 15, marginTop: 6 }}>{detail}</p></div>

/** One person suggested at sign-up, as a switch that starts on. */
function JoinFollow({ pubkey, invited, on, onChange }: { pubkey: string; invited: boolean; on: boolean; onChange: (on: boolean) => void }) {
  const { name, profile } = usePerson(pubkey)
  const shown = pubkey === MINIPICKS_OWNER ? 'MiniPicks' : profile?.name || (invited ? 'the person who invited you' : name)
  return <Switch on={on} onChange={onChange} title={`Follow ${shown}`} detail="Your follows are public on Nostr." />
}
