// Settings, keys and backup, wallet, relays, blocked people, about and legal. Mirrors iOS MPSettingsView.
import { useEffect, useState, type ReactNode } from 'react'
import * as nip49 from 'nostr-tools/nip49'
import { AudioLines, Ban, ChevronRight, CircleMinus, Code, Copy, Download, EyeOff, Eye, FileText, Hand, Info, KeyRound, LogOut, RadioTower, Shield, Trash2, X, Zap, type LucideIcon } from 'lucide-react'
import { isAllowedRelay, normalizeRelay, shortNpub } from '../core/nostr'
import { DEFAULT_RELAYS, getRelays, pool, setRelays } from '../core/relays'
import { IdStore } from '../core/storage'
import { getLightningAddress, getWallet, parseWallet, setLightningAddress, setWallet } from '../core/zap'
import { feedPlayer, sidePlayer } from '../core/player'
import { openSheet, STYLES, toast, useApp } from '../state/app'
import { myNsec, mySecret, useAuth } from '../state/auth'
import { clearDrafts } from '../state/drafts'
import { blocked, useList } from '../state/lists'
import { npubOf, updateProfile, usePerson } from '../state/people'
import { clearArchive } from '../state/source'
import { Avatar, copy, cx, Mark, Note, Spinner, Switch } from './kit'
import { loadMemory, saveMemory, syncMemory } from '../core/ask'
import { wipeMarmot } from '../core/marmot'
import { forgetAccount, forgetMessages } from '../state/chats'
import { leavePush, PUSH_TEXT, turnOffPush, turnOnPush, usePush } from '../core/push'
import { LEGAL, type LegalPage } from './legal'
import { Legal } from './LegalPage'
import { Sheet } from './Sheet'

type Page = '' | 'ask' | 'keys' | 'backup' | 'wallet' | 'relays' | 'blocked' | 'about' | LegalPage
const TITLES: Record<Page, string> = { '': 'Settings', ask: 'Ask', keys: 'Account key', backup: 'Encrypted backup', wallet: 'Wallet', relays: 'Servers', blocked: 'Blocked people', about: 'About', terms: LEGAL.terms.title, privacy: LEGAL.privacy.title, community: LEGAL.community.title }

export function SettingsSheet({ page: first = '' }: { page?: string }) {
  const [page, setPage] = useState<Page>(first as Page)
  const back = page === 'backup' ? () => setPage('keys') : page ? () => setPage('') : undefined
  return (
    <Sheet title={TITLES[page]} done="Done" onBack={back}>
      {page === '' ? <Main go={setPage} /> : page === 'ask' ? <AskMemory /> : page === 'keys' ? <Keys go={setPage} /> : page === 'backup' ? <Backup /> : page === 'wallet' ? <Wallet />
        : page === 'relays' ? <Relays /> : page === 'blocked' ? <Blocked /> : page === 'about' ? <About /> : <Legal page={page} />}
    </Sheet>
  )
}

const Group = ({ title, children }: { title: string; children: ReactNode }) => <section style={{ marginTop: 18 }}><h2 className="cap" style={{ padding: '0 6px 6px' }}>{title}</h2><div className="group">{children}</div></section>
function Line({ icon: Icon, text, value, run, bad, nav = true }: { icon: LucideIcon; text: string; value?: string; run: () => void; bad?: boolean; nav?: boolean }) {
  return (
    <button type="button" className={cx('line hov', bad && 'bad')} onClick={run}>
      <Icon size={18} style={{ color: bad ? undefined : 'var(--icon)', width: 26 }} /><span className="grow" style={{ flexShrink: 0 }}>{text}</span>
      {value && <span className="dim one" style={{ fontSize: 14, maxWidth: '45%', minWidth: 0 }}>{value}</span>}{nav && <ChevronRight size={16} className="dim" />}
    </button>
  )
}
const Box = ({ title, detail, children }: { title: string; detail: string; children: ReactNode }) => (
  <div className="panel stack" style={{ gap: 12, borderRadius: 22, marginBottom: 14 }}><div><div style={{ fontSize: 17, fontWeight: 700 }}>{title}</div><div className="dim" style={{ fontSize: 14, marginTop: 3 }}>{detail}</div></div>{children}</div>
)

const ACCENT = { dark: '#f2f2f7', light: '#111113', ember: '#f0a36f', forest: '#8fd3a8' }

function useConnected() {
  const [n, set] = useState(0)
  useEffect(() => pool.onChange(() => set(v => v + 1)), [])
  void n
  return getRelays()
}

function Main({ go }: { go: (p: Page) => void }) {
  const { style, setStyle } = useApp()
  const { pubkey, login, backedUp, signOut } = useAuth()
  const relays = useConnected()
  useList(blocked)
  const wallet = getWallet(pubkey) ? 'Connected' : getLightningAddress(pubkey) || 'Not connected'

  const leave = async (forget: boolean) => {
    if (usePush.getState().on) await leavePush(pubkey)
    const result = await signOut()
    const gone = forget ? await forgetAccount(pubkey) : (forgetMessages(pubkey), true)
    if (result !== 'failed' && !gone) toast("Signed out, but some of this account's chats or drafts couldn't be deleted. Close other MiniPod tabs, then use Delete everything in Settings to remove them.", 'error')
    else if (result === 'failed') toast("Signed out of this window, but this browser wouldn't save the change, so the account would open again next time. Close other MiniPod tabs or free some space, then sign out again.", 'error')
    else toast(result === 'another' ? 'Signed out. Switched to your other account' : 'Signed out')
    useApp.getState().closeAll(); useApp.getState().setTab('listen')
  }
  const askSignOut = () => openSheet({
    type: 'actions', title: 'Sign out?',
    message: (login?.type === 'bunker' ? 'You can sign back in with your remote signer.' : login?.type === 'extension' ? 'You can sign back in with your browser extension.'
      : !backedUp ? "You haven't backed up your key. It will be removed from this browser, and without a copy this account is lost for good. Open Account key first."
        : "Your private key will be removed from this browser. Make sure you still have your copy, or you won't be able to sign back in.")
      + ' Your drafts and group chats stay in this browser unless you delete them too; direct chats load again from relays when you sign back in. Some group chats are only kept here and can\'t come back once deleted.',
    actions: [
      { label: 'Sign out', run: () => void leave(false) },
      { label: 'Sign out and delete chats', destructive: true, run: () => void leave(true) },
    ],
  })
  const askDelete = () => openSheet({
    type: 'actions', title: 'Delete account from this device?',
    message: 'This permanently removes your keys and everything MiniPod keeps in this browser. Your Nostr profile on public relays is not affected.',
    actions: [{ label: 'Delete all data and sign out', destructive: true, run: () => void eraseAll() }],
  })
  return (
    <>
      <Group title="Theme">
        <div className="row" style={{ gap: 8, padding: 8 }}>
          {STYLES.map(s => (
            <button key={s} type="button" aria-pressed={style === s} className="grow stack press" style={{ alignItems: 'center', justifyContent: 'center', gap: 6, minHeight: 70, borderRadius: 16, fontSize: 13, fontWeight: 500, textTransform: 'capitalize', background: style === s ? 'var(--glass-on)' : 'none', boxShadow: style === s ? 'inset 0 0 0 1px var(--play-rim)' : 'none' }} onClick={() => setStyle(s)}>
              <span style={{ width: 26, height: 26, borderRadius: 13, background: ACCENT[s], border: `5px solid ${s === 'light' ? '#f2f2f4' : '#000'}`, boxShadow: '0 0 0 1px var(--rim)' }} />{s}
            </button>
          ))}
        </div>
      </Group>
      {pubkey ? <Group title="Account">
        <Line icon={KeyRound} text="Account key" value={backedUp ? shortNpub(pubkey) : 'Not backed up'} run={() => go('keys')} />
        <Line icon={Zap} text="Wallet" value={wallet} run={() => go('wallet')} />
        <Line icon={LogOut} text="Sign out" nav={false} run={askSignOut} />
        <Line icon={Trash2} text="Delete account from this device" bad nav={false} run={askDelete} />
      </Group> : <button type="button" className="btn main press" style={{ marginTop: 18 }} onClick={() => openSheet({ type: 'signIn' })}>Sign in</button>}
      {pubkey && <Notifications />}
      {pubkey && <Group title="Ask"><Line icon={AudioLines} text="Memory and instructions" run={() => go('ask')} /></Group>}
      {blocked.size > 0 && <Group title="Safety"><Line icon={Ban} text="Blocked people" value={String(blocked.size)} run={() => go('blocked')} /></Group>}
      <Group title="Network"><Line icon={RadioTower} text="Connection" value={(n => n ? `Connected · ${n} of ${relays.length} servers` : 'Offline')(relays.filter(r => pool.isConnected(r)).length)} run={() => go('relays')} /></Group>
      <Group title="About"><Line icon={Info} text="About MiniPod" run={() => go('about')} /></Group>
      <Group title="Legal">
        <Line icon={FileText} text="Terms of Service" run={() => go('terms')} /><Line icon={Hand} text="Privacy Policy" run={() => go('privacy')} /><Line icon={Shield} text="Community Guidelines" run={() => go('community')} />
      </Group>
    </>
  )
}

function Notifications() {
  const on = usePush(s => s.on)
  const [busy, setBusy] = useState(false)
  const flip = async () => {
    if (busy) return
    setBusy(true)
    if (on) await turnOffPush()
    else { const problem = await turnOnPush(); if (problem) toast(problem, 'error') }
    setBusy(false)
  }
  return (
    <>
      <Group title="Notifications">
        <div style={{ padding: '4px 14px' }}><Switch on={on} onChange={() => void flip()} title="New private and group notes" /></div>
      </Group>
      <p className="dim" style={{ fontSize: 12.5, padding: '6px 8px 0' }}>{PUSH_TEXT.footnote}</p>
    </>
  )
}

async function eraseAll() {
  feedPlayer.stop()
  sidePlayer.stop()
  const draftsGone = await clearDrafts().catch(() => false)
  // Takes this browser off MiniPod's notification list, while there's still an account to ask with.
  if ('Notification' in window && Notification.permission === 'granted') await turnOffPush().catch(() => undefined)
  // At most once per account; if the browser won't write, the keys are removed below anyway.
  for (let i = 0; i < 50 && useAuth.getState().pubkey; i++) await useAuth.getState().signOut()
  IdStore.wipeAll()
  clearArchive()
  const chatsGone = await wipeMarmot()
  // Kept: databases still to delete, and notification removals the server hasn't confirmed yet.
  const keep = (k: string) => k === 'mp2.wipe' || k === 'mp2.push.pendingOff'
  try { for (const k of Object.keys(localStorage)) if (!keep(k) && /^(mp2\.|sharp\.|minipod\.|nostr_|audio_drafts|mp\.)/.test(k)) localStorage.removeItem(k) } catch { /* private mode */ }
  try { for (const k of await caches.keys()) if (k.includes('audio')) await caches.delete(k) } catch { /* not supported */ }
  // Checked, not assumed: no keys or saved items may be left, and every database must be gone.
  let left = false
  try { left = Object.keys(localStorage).some(k => !keep(k) && /^(mp2\.|sharp\.|minipod\.|nostr_|audio_drafts|mp\.)/.test(k)) } catch { /* private mode */ }
  if (left || !draftsGone || !chatsGone) {
    alert("Not everything could be deleted yet: another MiniPod tab may still be open, or this browser is blocking changes. Close every other MiniPod tab; what's left is deleted the next time MiniPod opens. You can also clear this site's data in your browser settings.")
  }
  // A fresh start, so nothing kept in memory is written back.
  window.location.replace('/')
}

function Keys({ go }: { go: (p: Page) => void }) {
  const { pubkey, markBackedUp } = useAuth()
  const nsec = myNsec()
  const [shown, setShown] = useState(false)
  const npub = npubOf(pubkey)
  const Key = ({ text, dim }: { text: string; dim?: boolean }) => <div className={cx('sel', dim && 'dim')} style={{ font: '13px ui-monospace, Menlo, monospace', padding: 12, borderRadius: 14, background: 'var(--glass)', overflowWrap: 'anywhere' }} aria-label={dim ? 'Hidden' : undefined}>{text}</div>
  return (
    <>
      {nsec && <Box title="Backup" detail="Your key is your account, and there's no password reset. Keep a copy."><button type="button" className="btn glass press" style={{ minHeight: 48 }} onClick={() => go('backup')}><KeyRound size={17} /> Make an encrypted backup</button></Box>}
      <Box title="Public key" detail="Share this so people can find and follow you."><Key text={npub} />
        <button type="button" className="btn glass press" style={{ minHeight: 48 }} onClick={() => void copy(npub).then(() => toast('Public key copied', 'success'))}><Copy size={16} /> Copy public key</button></Box>
      <Box title="Private key" detail="Anyone with this key can post as you. Never share it.">
        {nsec ? <>
          <Key text={shown ? nsec : '•'.repeat(48)} dim={!shown} />
          <button type="button" className="btn glass press" style={{ minHeight: 48 }} onClick={() => shown ? setShown(false) : openSheet({ type: 'actions', title: 'Show your private key?', message: 'Make sure nobody else can see your screen.', actions: [{ label: 'Show it', run: () => setShown(true) }] })}>{shown ? <EyeOff size={17} /> : <Eye size={17} />} {shown ? 'Hide' : 'Reveal private key'}</button>
          {shown && <button type="button" className="btn glass press bad" style={{ minHeight: 48 }} onClick={() => void copy(nsec).then(() => { markBackedUp(); toast('Private key copied. Paste it somewhere safe') })}><Copy size={16} /> Copy private key</button>}
        </> : <p className="dim" style={{ fontSize: 15 }}>Your private key is held by your signer or browser extension, not by MiniPod.</p>}
      </Box>
    </>
  )
}

function Backup() {
  const { pubkey, markBackedUp } = useAuth()
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [busy, setBusy] = useState(false)
  const [backup, setBackup] = useState('')
  const [error, setError] = useState('')
  const make = async () => {
    if (password !== again) return setError("The two passwords aren't the same.")
    const key = mySecret()
    if (!key) return setError("There's no key in this browser to back up.")
    setError('')
    setBusy(true)
    await new Promise(r => setTimeout(r, 40))
    try { setBackup(nip49.encrypt(key, password, 16, 0x02)); setPassword(''); setAgain('') } catch { setError("Couldn't create the backup. Try again.") }
    setBusy(false)
  }
  const download = () => {
    const note = `MiniPod account backup (encrypted)\n${npubOf(pubkey)}\n\n${backup}\n\nTo use it: in MiniPod choose "I already use Nostr", paste the line starting with ncryptsec1 and enter your password.\n`
    const a = document.createElement('a')
    a.href = URL.createObjectURL(new Blob([note], { type: 'text/plain' }))
    a.download = 'MiniPod-backup.txt'
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 4000)
    markBackedUp()
    toast('Backup saved', 'success')
  }
  if (backup) return (
    <div className="stack" style={{ gap: 16 }}>
      <p className="dim center" style={{ fontSize: 15 }}>Keep it anywhere: your files, a password manager or an email to yourself. It can't be opened without your password, and MiniPod can't reset it.</p>
      <button type="button" className="btn main press" onClick={download}><Download size={18} /> Save file</button>
      <button type="button" className="btn glass press" onClick={() => void copy(backup).then(() => { markBackedUp(); toast('Encrypted backup copied', 'success') })}><Copy size={17} /> Copy</button>
    </div>
  )
  const ready = password.length >= 12 && !!again && !busy
  return (
    <form className="stack" style={{ gap: 16 }} onSubmit={e => { e.preventDefault(); if (ready) void make() }}>
      <p className="dim center" style={{ fontSize: 15 }}>Choose a password only you know. You'll need it to open the backup, in MiniPod or another Nostr app.</p>
      <div className="field"><input type="password" autoComplete="new-password" value={password} onChange={e => setPassword(e.target.value)} placeholder="Password (12 characters or more)" aria-label="Password, 12 characters or more" /></div>
      <div className="field"><input type="password" autoComplete="new-password" value={again} onChange={e => setAgain(e.target.value)} placeholder="Password again" aria-label="Password again" /></div>
      {error && <p role="alert" style={{ color: 'var(--danger)', fontSize: 14 }}>{error}</p>}
      <button type="submit" className="btn main press" disabled={!ready}>{busy ? <><Spinner /> Encrypting…</> : 'Create backup'}</button>
    </form>
  )
}

function Wallet() {
  const [uri, setUri] = useState('')
  const { pubkey } = useAuth()
  const [on, setOn] = useState(!!getWallet(pubkey))
  const { profile } = usePerson(pubkey)
  const [address, setAddress] = useState(profile?.lightning ?? getLightningAddress(pubkey))
  const [saving, setSaving] = useState(false)
  const connect = () => {
    if (!parseWallet(uri)) return toast("That isn't a wallet connection link", 'error')
    setWallet(uri, pubkey)
    setUri('')
    setOn(true)
    toast('Wallet connected', 'success')
  }
  const save = async () => {
    const a = address.trim()
    if (a && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(a)) return toast("That doesn't look like a Lightning address", 'error')
    setSaving(true)
    const ok = await updateProfile({ lud16: a || undefined }).catch(() => false)
    setSaving(false)
    if (!ok) return toast("Couldn't update your profile, so nothing was changed. Try again", 'error')
    setLightningAddress(a, pubkey)
    toast(a ? 'Address saved to your profile' : 'Address removed', 'success')
  }
  return (
    <>
      <Box title="Send tips" detail="Connect a Lightning wallet with Nostr Wallet Connect (Alby, Primal, Coinos and others) to zap clips.">
        {on ? <>
          <div className="row" style={{ gap: 10, fontWeight: 600 }}><span style={{ width: 10, height: 10, borderRadius: 5, background: 'var(--ok)' }} /> Wallet connected</div>
          <button type="button" className="btn glass press bad" style={{ minHeight: 48 }} onClick={() => { setWallet('', pubkey); setOn(false); toast('Wallet disconnected') }}><X size={17} /> Disconnect</button>
        </> : <form className="stack" style={{ gap: 12 }} onSubmit={e => { e.preventDefault(); connect() }}>
          <div className="field"><input type="password" autoComplete="off" value={uri} onChange={e => setUri(e.target.value)} placeholder="nostr+walletconnect://…" aria-label="Wallet connection link" data-1p-ignore /></div>
          <button type="submit" className="btn main press" style={{ minHeight: 48, fontSize: 16 }} disabled={!uri.trim()}>Connect</button>
        </form>}
      </Box>
      <Box title="Receive tips" detail="Your Lightning address, shown on your profile so listeners can zap you.">
        <div className="field"><input value={address} onChange={e => setAddress(e.target.value)} placeholder="you@wallet.com" aria-label="Lightning address" inputMode="email" autoCapitalize="none" spellCheck={false} /></div>
        <button type="button" className="btn main press" style={{ minHeight: 48, fontSize: 16 }} disabled={saving} onClick={() => void save()}>{saving ? 'Saving…' : 'Save address'}</button>
      </Box>
    </>
  )
}

function Relays() {
  useConnected()
  const [list, setList] = useState(getRelays())
  const [url, setUrl] = useState('')
  const apply = (next: string[]) => { setRelays(next); setList(next) }
  const add = () => {
    const full = normalizeRelay(/^wss?:\/\//i.test(url.trim()) ? url : 'wss://' + url.trim())
    if (!isAllowedRelay(full) || list.includes(full)) return toast("That isn't a relay address that can be added", 'error')
    apply([...list, full])
    setUrl('')
  }
  return (
    <div className="stack" style={{ gap: 12 }}>
      <p className="dim" style={{ fontSize: 14.5, padding: '0 4px' }}>Your clips are sent to every relay here and read from all of them, so no single relay holds everything.</p>
      <div className="group">{list.map(r => (
        <div key={r} className="line" style={{ paddingRight: 6, minHeight: 50 }}>
          <span role="img" aria-label={pool.isConnected(r) ? 'Connected' : 'Not connected'} style={{ width: 10, height: 10, borderRadius: 5, background: pool.isConnected(r) ? 'var(--ok)' : 'var(--dim)', opacity: pool.isConnected(r) ? 1 : 0.5 }} />
          <span className="grow one" style={{ fontSize: 15.5 }}>{r.replace('wss://', '')}</span>
          <button type="button" className="press dim" aria-label={`Remove ${r}`} disabled={list.length <= 1} style={{ width: 40, height: 40, display: 'grid', placeItems: 'center' }} onClick={() => apply(list.filter(x => x !== r))}><CircleMinus size={19} /></button>
        </div>
      ))}</div>
      <form className="row" style={{ gap: 8 }} onSubmit={e => { e.preventDefault(); add() }}>
        <div className="field grow"><input value={url} onChange={e => setUrl(e.target.value)} placeholder="wss://relay.example.com" aria-label="Relay address" inputMode="url" autoCapitalize="none" spellCheck={false} /></div>
        <button type="submit" className="btn main press" style={{ width: 'auto', minHeight: 50, fontSize: 16 }} disabled={!url.trim()}>Add</button>
      </form>
      <button type="button" className="btn plain press" onClick={() => apply(DEFAULT_RELAYS)}>Reset to MiniPod defaults</button>
    </div>
  )
}

function Blocked() {
  useList(blocked)
  if (!blocked.size) return <Note>Nobody is blocked.</Note>
  return <div className="stack" style={{ gap: 10 }}>{blocked.all.map(p => <BlockedRow key={p} pubkey={p} />)}</div>
}
function BlockedRow({ pubkey }: { pubkey: string }) {
  const { name, avatar } = usePerson(pubkey)
  return <div className="panel row" style={{ gap: 12, padding: '10px 12px', borderRadius: 18 }}><Avatar name={name} src={avatar} /><span className="grow one" style={{ fontWeight: 500 }}>{name}</span><button type="button" className="glass press" aria-label={`Unblock ${name}`} style={{ height: 36, padding: '0 14px', borderRadius: 18, fontSize: 14, fontWeight: 600, boxShadow: 'none' }} onClick={() => blocked.remove(pubkey)}>Unblock</button></div>
}

const FACTS: [LucideIcon, string, string][] = [
  [RadioTower, 'Built on Nostr', 'Your clips and followers live on open relays, not on our servers.'],
  [EyeOff, 'No tracking', 'MiniPod collects no analytics and shows no ads.'],
  [Code, 'Open source', 'Anyone can read and check the code.'],
  [KeyRound, 'Your keys', "Your account is a key you own. Keep it safe; we can't recover it."],
]
function About() {
  return (
    <div className="stack center" style={{ alignItems: 'center', gap: 16 }}>
      <Mark size={72} />
      <div><div style={{ fontSize: 26, fontWeight: 700 }}>MiniPod</div><div className="meta">Version 2.0</div></div>
      <p>Short voice clips from people, not algorithms. Listen hands-free, reply with your voice, and keep your own account.</p>
      <div className="panel" style={{ padding: '0 14px', borderRadius: 24, width: '100%', textAlign: 'left' }}>{FACTS.map(([Icon, t, d], i) => (
        <div key={t} className="row" style={{ gap: 12, padding: '12px 0', alignItems: 'flex-start', borderTop: i ? '1px solid var(--rim)' : undefined }}><Icon size={19} style={{ color: 'var(--icon)', marginTop: 2 }} /><div><div style={{ fontWeight: 600 }}>{t}</div><div className="dim" style={{ fontSize: 14.5 }}>{d}</div></div></div>
      ))}</div>
      <a className="btn glass press" style={{ fontSize: 16 }} href="/welcome">minipod.net</a>
    </div>
  )
}

/** What Ask knows about the person, in their hands. Mirrors iOS MPTalkMemoryView. */
function AskMemory() {
  const [m, setM] = useState(loadMemory)
  const [saved, setSaved] = useState(loadMemory)
  useEffect(() => { void syncMemory().then(() => { const x = loadMemory(); setM(x); setSaved(x) }) }, [])
  const changed = m.instructions !== saved.instructions || m.memory !== saved.memory || m.remember !== saved.remember
  const store = async (next = m) => {
    const sent = await saveMemory({ ...next, instructions: next.instructions.slice(0, 2000), memory: next.memory.slice(0, 3000) })
    setSaved(loadMemory()); setM(loadMemory())
    if (sent) toast('Saved', 'success')
    else toast("Saved on this device. Your other devices get it once it reaches the servers; it's sent again next time.", 'info')
  }
  const forget = () => openSheet({ type: 'actions', title: 'Forget everything?', message: 'Ask forgets what it remembers about you and your instructions on this device now, and on your other devices once they next open Ask.',
    actions: [{ label: 'Forget', destructive: true, run: () => void store({ ...m, instructions: '', memory: '' }) }] })
  return (
    <div className="stack" style={{ gap: 14, paddingBottom: 30 }}>
      <section><h2 className="cap" style={{ padding: '12px 6px 6px' }}>Instructions</h2>
        <p className="dim" style={{ fontSize: 13.5, padding: '0 6px 8px' }}>How Ask should answer you. For example: keep answers short, reply in Spanish, call me Sam.</p>
        <div className="field"><textarea rows={4} value={m.instructions} placeholder="Your instructions" aria-label="Your instructions" onChange={e => setM({ ...m, instructions: e.target.value })} /></div>
      </section>
      <div className="group"><Switch on={m.remember} onChange={on => setM({ ...m, remember: on })} title="Remember conversations" detail="After each conversation, Ask keeps the useful bits." /></div>
      <section><h2 className="cap" style={{ padding: '0 6px 6px' }}>What Ask remembers</h2>
        <p className="dim" style={{ fontSize: 13.5, padding: '0 6px 8px' }}>Change or remove anything. Ask updates this after each conversation.</p>
        <div className="field"><textarea rows={5} value={m.memory} placeholder="Nothing yet" aria-label="What Ask remembers" onChange={e => setM({ ...m, memory: e.target.value })} /></div>
      </section>
      <button type="button" className="btn main press" disabled={!changed} onClick={() => void store()}>Save</button>
      <button type="button" className="btn plain bad press" onClick={forget}>Forget everything</button>
      <p className="dim center" style={{ fontSize: 12.5 }}>Kept in this browser and on your relays, encrypted so only your key can read it. MiniPod's server keeps none of it. It's sent to Google Gemini while you talk.</p>
    </div>
  )
}
