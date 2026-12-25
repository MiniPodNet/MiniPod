// Every page that slides up over the app, plus the small ones: zap, report, edit profile, QR, choices.
import { linkAuthor } from '../state/feed'
import { useEffect, useRef, useState } from 'react'
import { Camera, Circle as Ring, CircleCheck, Copy, Mail, Share, Zap } from 'lucide-react'
import { upload } from '../core/blossom'
import { profileLink } from '../core/links'
import { publicHttps } from '../core/nostr'
import { getWallet, payWithWallet, WalletPending, zapInvoice } from '../core/zap'
import type { Clip } from '../core/posts'
import { openSheet, toast, useApp, type ReportTarget, type Sheet as SheetData } from '../state/app'
import { me, signAs, stillMe, useAuth } from '../state/auth'
import { patch } from '../state/feed'
import { blocked, reported } from '../state/lists'
import { fetchProfile, npubOf, updateProfile, usePerson } from '../state/people'
import { REASONS, sendReport } from '../state/social'
import { Avatar, copy, cx, Spinner, Waiting } from './kit'
import { AskConsentSheet } from './Ask'
import { ChatRequestsSheet, GroupInfoSheet, NewChatSheet, SendToSheet, PickPeopleSheet } from './Chats'
import { AddFriendsSheet, FriendsSheet } from './Friends'
import { NotificationsSheet } from './Notifications'
import { PersonSheet } from './Person'
import { Qr } from './Qr'
import { RepliesSheet, ReplySheet } from './Replies'
import { SettingsSheet } from './Settings'
import { Sheet } from './Sheet'
import { AccountsSheet } from './Accounts'
import { SignInSheet } from './SignIn'
import { LinkInviteSheet, shareText, ShareMeSheet } from './LinkInvite'

export function Sheets() {
  const sheets = useApp(s => s.sheets)
  return <>{sheets.map((s, i) => <One key={`${i}${s.type}`} sheet={s} />)}</>
}

function One({ sheet }: { sheet: SheetData }) {
  switch (sheet.type) {
    case 'signIn': return <SignInSheet invitedBy={sheet.invitedBy} linkAuthor={sheet.linkAuthor ?? (linkAuthor || undefined)} />
    case 'accounts': return <AccountsSheet />
    case 'settings': return <SettingsSheet page={sheet.page} />
    case 'notifications': return <NotificationsSheet />
    case 'person': return <PersonSheet pubkey={sheet.pubkey} name={sheet.name} avatar={sheet.avatar} />
    case 'replies': return <RepliesSheet clip={sheet.clip} />
    case 'reply': return <ReplySheet clip={sheet.clip} />
    case 'report': return <ReportSheet target={sheet.target} onDone={sheet.onDone} />
    case 'editProfile': return <EditProfile />
    case 'qr': return <QrSheet pubkey={sheet.pubkey} name={sheet.name} />
    case 'zap': return <ZapSheet clip={sheet.clip} />
    case 'actions': return <ActionsSheet {...sheet} />
    case 'newChat': return <NewChatSheet />
    case 'sendTo': return <SendToSheet />
    case 'linkInvite': return <LinkInviteSheet inv={sheet.inv} />
    case 'shareMe': return <ShareMeSheet />
    case 'pickPeople': return <PickPeopleSheet group={sheet.group} addTo={sheet.addTo} />
    case 'groupInfo': return <GroupInfoSheet id={sheet.id} />
    case 'chatRequests': return <ChatRequestsSheet />
    case 'friends': return <FriendsSheet />
    case 'addFriends': return <AddFriendsSheet />
    case 'askConsent': return <AskConsentSheet onYes={sheet.onYes} />
  }
}

function ActionsSheet({ title, message, actions }: Extract<SheetData, { type: 'actions' }>) {
  const close = useApp(s => s.close)
  return (
    <Sheet auto title={title}>
      <div className="center" style={{ padding: '10px 10px 14px' }}><div className="two" dir="auto" style={{ fontSize: 17, fontWeight: 600 }}>{title}</div>{message && <p className="dim" style={{ fontSize: 14.5, marginTop: 6 }}>{message}</p>}</div>
      <div className="stack" style={{ gap: 8 }}>
        {actions.map(a => <button key={a.label} type="button" className={cx('btn glass press', a.destructive && 'bad')} onClick={() => { close(); a.run() }}>{a.label}</button>)}
        <button type="button" className="btn plain press" onClick={close}>Cancel</button>
      </div>
    </Sheet>
  )
}

// MARK: Zap

const AMOUNTS = [21, 100, 500, 1000, 5000, 21000]
function ZapSheet({ clip }: { clip: Clip }) {
  const close = useApp(s => s.close)
  const { name } = usePerson(clip.pubkey)
  const [busy, setBusy] = useState(false)
  const payer = useAuth(s => s.pubkey)
  const wallet = getWallet(payer)
  const webln = (window as unknown as { webln?: { enable(): Promise<void>; sendPayment(i: string): Promise<unknown> } }).webln
  const send = async (sats: number) => {
    setBusy(true)
    const undo = () => patch(clip.id, c => ({ zapped: false, zaps: Math.max(0, c.zaps - sats) }))
    let counted = false
    try {
      const lightning = (await fetchProfile(clip.pubkey))?.lightning
      if (!lightning) throw new Error("This creator hasn't set up a lightning address")
      // The zap is from whoever tapped it: signed as them, and paid only while they're still the account in use.
      const invoice = await zapInvoice({ pubkey: clip.pubkey, eventId: clip.id, lightning }, sats, signAs(payer))
      stillMe(payer)
      if (wallet || webln) {
        close()
        patch(clip.id, c => ({ zapped: true, zaps: c.zaps + sats }))
        counted = true
        if (wallet) await payWithWallet(payer, wallet, invoice)
        else { await webln!.enable(); stillMe(payer); await webln!.sendPayment(invoice) }
        toast(`⚡ Zapped ${name} ${sats.toLocaleString()} sats!`, 'success')
      } else {
        close()
        openSheet({ type: 'actions', title: `Pay ${sats.toLocaleString()} sats`, message: 'Open your Lightning wallet app, or copy the invoice and paste it there.', actions: [
          { label: 'Open my wallet app', run: () => { window.location.href = 'lightning:' + invoice } },
          { label: 'Copy invoice', run: () => void copy(invoice).then(() => toast('Invoice copied', 'success')) },
        ] })
      }
    } catch (e) {
      if (e instanceof WalletPending) toast('Sent to your wallet. It has not confirmed yet')
      else { if (counted) undo(); toast((e as Error).message || 'Zap failed. Try again', 'error') }
    }
    setBusy(false)
  }
  return (
    <Sheet auto title={`Zap ${name}`}>
      <div className="center" style={{ padding: '10px 10px 14px' }}><div style={{ fontSize: 17, fontWeight: 600 }}>Zap {name}</div>
        <p className="dim" style={{ fontSize: 14.5, marginTop: 6 }}>{wallet || webln ? 'Send a Lightning tip from your connected wallet.' : 'Opens your Lightning wallet app. Connect a wallet to zap without leaving MiniPod.'}</p></div>
      {busy ? <div className="dim row" style={{ justifyContent: 'center', gap: 10, padding: 24 }}><Spinner /> Preparing your zap…</div> : (
        <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', gap: 8 }}>{AMOUNTS.map(a => <button key={a} type="button" className="btn glass press num" style={{ padding: 0, gap: 4 }} onClick={() => void send(a)}><Zap size={15} fill="currentColor" strokeWidth={0} /> {a.toLocaleString()}</button>)}</div>
      )}
      {!wallet && <button type="button" className="btn plain press" onClick={() => { close(); openSheet({ type: 'settings', page: 'wallet' }) }}>Connect a wallet</button>}
      <button type="button" className="btn plain press" onClick={close}>Cancel</button>
    </Sheet>
  )
}

// MARK: Report

const EMAIL = 'info@minipod.net'
function ReportSheet({ target, onDone }: { target: ReportTarget; onDone?: () => void }) {
  const close = useApp(s => s.close)
  const signedIn = !!useAuth(s => s.pubkey)
  const [reason, setReason] = useState('')
  const isClip = !!target.eventId
  const hide = () => { if (target.eventId) reported.add(target.eventId); else blocked.add(target.pubkey); onDone?.() }
  const submit = () => {
    const done = isClip ? 'hidden' : 'blocked'
    close()
    hide()
    if (!signedIn) return toast(isClip ? 'Clip hidden' : `Blocked ${target.name}`)
    void sendReport(target.pubkey, target.eventId, reason).then(ok => toast(ok ? `Reported and ${done}` : `It's ${done}, but the report didn't reach any relay`, ok ? 'success' : 'error'))
  }
  const email = () => {
    const subject = `Report: ${target.pubkey.slice(0, 16)}`
    const body = [`I would like to report this ${isClip ? 'clip' : 'user'}.`, '', reason && `Reason: ${REASONS.find(r => r.id === reason)?.label}`, `User pubkey: ${target.pubkey}`, target.eventId && `Clip id: ${target.eventId}`].filter((x): x is string => typeof x === 'string').join('\n')
    close()
    hide()
    void copy(`To: ${EMAIL}\nSubject: ${subject}\n\n${body}`).then(() => toast(`No email app? The report is copied; send it to ${EMAIL}`))
    window.location.href = `mailto:${EMAIL}?subject=${encodeURIComponent(subject)}&body=${encodeURIComponent(body)}`
  }
  const first = isClip ? 'The clip is hidden for you straight away.' : 'This person is blocked for you straight away.'
  return (
    <Sheet title={isClip ? 'Report clip' : `Report ${target.name}`} cancel="Cancel">
      <div className="stack" style={{ gap: 14 }}>
        <div className="group" role="radiogroup" aria-label="Reason">{REASONS.map(r => <button key={r.id} type="button" role="radio" aria-checked={reason === r.id} className="line" style={{ minHeight: 50 }} onClick={() => setReason(r.id)}><span className="grow">{r.label}</span>{reason === r.id ? <CircleCheck size={21} fill="var(--accent)" stroke="var(--on-accent)" /> : <Ring size={21} className="dim" strokeWidth={1.6} />}</button>)}</div>
        <p className="dim" style={{ fontSize: 14, padding: '0 4px' }}>{first} {signedIn ? 'The report is public on Nostr and shows your account. To keep it private, email MiniPod.' : "You're signed out, so no report is published. You can email MiniPod instead."}</p>
        <button type="button" className="btn main press" disabled={!reason} onClick={submit}>{signedIn ? (isClip ? 'Report and hide' : 'Report and block') : isClip ? 'Hide clip' : 'Block'}</button>
        <button type="button" className="btn glass press" style={{ minHeight: 46, fontSize: 15 }} onClick={email}><Mail size={17} /> Email MiniPod privately</button>
      </div>
    </Sheet>
  )
}

// MARK: Edit and share profile

// Matching iOS MPEditProfileView: a round photo you tap to change (picked from the device
// and uploaded, no link to paste), then name, "about you" and an optional Lightning address, each
// with a one-line hint. No banner field: an existing banner is kept by updateProfile.
function EditProfile() {
  const close = useApp(s => s.close)
  const pubkey = useAuth(s => s.pubkey)
  const { profile } = usePerson(pubkey)
  const [name, setName] = useState(profile?.name ?? '')
  const [bio, setBio] = useState(profile?.bio ?? '')
  const [lightning, setLightning] = useState(profile?.lightning ?? '')
  const [avatar, setAvatar] = useState(profile?.avatar ?? '')
  const [preview, setPreview] = useState<string>()
  const [uploading, setUploading] = useState(false)
  const [failed, setFailed] = useState(false)
  const [busy, setBusy] = useState(false)
  const file = useRef<HTMLInputElement>(null)
  const hasPhoto = !!(preview || avatar)

  const pick = async (f: File | undefined) => {
    if (!f) return
    setPreview(URL.createObjectURL(f))
    setFailed(false)
    setUploading(true)
    try {
      const author = me()
      const url = await upload(await shrink(f), author, signAs(author), () => {})
      if (me() === author) setAvatar(url)
    } catch {
      setFailed(true)
      toast("Photo didn't upload. Tap it to try again", 'error')
    } finally { setUploading(false) }
  }
  const remove = () => { setPreview(undefined); setAvatar(''); setFailed(false) }

  const save = async () => {
    const address = lightning.trim()
    if (address && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(address)) return toast('A Lightning address looks like an email, e.g. you@walletofsatoshi.com', 'error')
    setBusy(true)
    const ok = await updateProfile({
      display_name: name.trim() || undefined, about: bio.trim() || undefined,
      picture: avatar.trim() || undefined, lud16: address || undefined,
    }).catch(() => false)
    setBusy(false)
    if (!ok) return toast("Your profile didn't save. Check your connection and try again", 'error')
    toast('Profile saved', 'success')
    close()
  }
  const hint = (text: string) => <span className="dim" style={{ fontSize: 13 }}>{text}</span>
  const label = (text: string) => <span style={{ fontSize: 14, fontWeight: 600 }}>{text}</span>
  return (
    <Sheet title="Edit profile" cancel="Cancel" locked={busy}>
      <form className="stack" style={{ gap: 20 }} onSubmit={e => { e.preventDefault(); void save() }}>
        <div className="stack center" style={{ gap: 8, alignItems: 'center' }}>
          <input ref={file} type="file" accept="image/*" hidden onChange={e => { void pick(e.target.files?.[0]); e.target.value = '' }} />
          <button type="button" className="press" disabled={uploading} aria-label={hasPhoto ? 'Change profile photo' : 'Add a profile photo'} onClick={() => file.current?.click()}
            style={{ position: 'relative', width: 104, height: 104, borderRadius: 29, padding: 0, background: 'none' }}>
            {preview ? <img src={preview} alt="" style={{ width: 104, height: 104, borderRadius: 29, objectFit: 'cover', display: 'block' }} />
              : <Avatar name={name || '?'} src={publicHttps(avatar) ?? undefined} size={104} />}
            {uploading && <span style={{ position: 'absolute', inset: 0, borderRadius: 29, background: 'rgba(0,0,0,.45)', display: 'grid', placeItems: 'center' }}><Spinner /></span>}
            <span style={{ position: 'absolute', right: -6, bottom: -6, width: 34, height: 34, borderRadius: '50%', display: 'grid', placeItems: 'center',
              border: '3px solid var(--bg)', background: failed ? 'var(--danger, #ff6b6b)' : 'var(--accent)', color: failed ? '#000' : 'var(--on-accent)' }}>
              {failed ? <b aria-hidden>!</b> : <Camera size={15} aria-hidden />}
            </span>
          </button>
          <button type="button" className="press" disabled={uploading} onClick={() => file.current?.click()}
            style={{ fontSize: 15, fontWeight: 600, padding: 6, background: 'none', color: failed ? 'var(--danger, #ff6b6b)' : undefined }}>
            {uploading ? 'Uploading photo…' : failed ? 'Upload failed. Tap to try again' : hasPhoto ? 'Change photo' : 'Add a photo'}
          </button>
          {hasPhoto && !uploading && <button type="button" className="press dim" style={{ fontSize: 13, background: 'none', padding: 4 }} onClick={remove}>Remove photo</button>}
        </div>
        <label className="stack" style={{ gap: 7 }}>{label('Name')}<span className="field"><input value={name} maxLength={50} placeholder="Your name" onChange={e => setName(e.target.value)} dir="auto" /></span>{hint('How people see you on MiniPod.')}</label>
        <label className="stack" style={{ gap: 7 }}>{label('About you')}<span className="field" style={{ padding: 14 }}><textarea value={bio} rows={3} maxLength={600} placeholder="What you talk about, where you're from…" style={{ resize: 'none' }} onChange={e => setBio(e.target.value)} dir="auto" /></span>{hint('A line or two so people know who you are.')}</label>
        <label className="stack" style={{ gap: 7 }}>{label('Lightning address (optional)')}<span className="field"><input value={lightning} onChange={e => setLightning(e.target.value.trim())} placeholder="you@wallet.com" inputMode="email" autoCapitalize="none" spellCheck={false} /></span>{hint('Where people can send you tips (zaps). It looks like an email, e.g. you@walletofsatoshi.com.')}</label>
        <button type="submit" className="btn main press" disabled={busy || uploading || failed}>{busy ? <><Spinner /> Saving…</> : 'Save'}</button>
        <p className="dim center" style={{ fontSize: 13, margin: 0 }}>Your profile is public. Anyone on MiniPod and other Nostr apps can see it.</p>
      </form>
    </Sheet>
  )
}

/** A profile photo shows at most ~100px, so shrink it to 512px JPEG before uploading. */
async function shrink(f: File): Promise<Blob> {
  const bitmap = await createImageBitmap(f)
  const scale = Math.min(1, 512 / Math.max(bitmap.width, bitmap.height))
  const canvas = document.createElement('canvas')
  canvas.width = Math.max(1, Math.round(bitmap.width * scale))
  canvas.height = Math.max(1, Math.round(bitmap.height * scale))
  canvas.getContext('2d')!.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
  bitmap.close()
  return new Promise((ok, fail) => canvas.toBlob(b => b ? ok(b) : fail(new Error('photo')), 'image/jpeg', 0.86))
}

/** Someone else's page, as a link anyone can open. */
function QrSheet({ pubkey, name }: { pubkey: string; name: string }) {
  const [url, setUrl] = useState<string | null>(null)
  useEffect(() => { let live = true; void profileLink(pubkey).then(u => { if (live) setUrl(u) }); return () => { live = false } }, [pubkey])
  return (
    <Sheet title="Share profile" done="Done">
      <div className="stack center" style={{ gap: 16 }}>
        <div style={{ fontSize: 20, fontWeight: 700 }} dir="auto">{name}</div>
        {url ? <Qr text={url} label={`A code that opens ${name}'s profile`} /> : <Waiting />}
        {url && <b className="num" style={{ fontSize: 15, overflowWrap: 'anywhere' }}>{url.replace('https://', '')}</b>}
        <button type="button" className="btn main press" disabled={!url} onClick={() => void shareText(`${name} on MiniPod: ${url}`)}><Share size={18} /> Share link</button>
        <button type="button" className="btn glass press" disabled={!url} onClick={() => void copy(url!).then(ok => toast(ok ? 'Link copied' : "Couldn't copy the link", ok ? 'success' : 'error'))}><Copy size={16} /> Copy link</button>
      </div>
    </Sheet>
  )
}
