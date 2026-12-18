// Every account signed in on this device, opened from the name on Profile (like other social
// apps): a tick on the one in use, tap another to switch, or add one. Mirrors iOS MPAccountsSheet.
import { useEffect } from 'react'
import { CircleCheck, Plus } from 'lucide-react'
import { shortNpub } from '../core/nostr'
import { openSheet, toast, useApp } from '../state/app'
import { accounts, useAuth } from '../state/auth'
import { fetchProfile, usePerson } from '../state/people'
import { Avatar } from './kit'
import { Sheet } from './Sheet'

export function AccountsSheet() {
  const current = useAuth(s => s.pubkey)
  const close = useApp(s => s.close)
  const list = accounts()
  return (
    <Sheet title="Accounts" done="Done">
      <div className="group" style={{ marginTop: 6 }}>
        {list.map(a => <Row key={a.pubkey} pubkey={a.pubkey} current={a.pubkey === current} onDone={close} />)}
        <button type="button" className="line hov" style={{ minHeight: 64, gap: 14 }} onClick={() => { close(); openSheet({ type: 'signIn' }) }}>
          <span style={{ width: 44, height: 44, borderRadius: 22, display: 'grid', placeItems: 'center', flex: 'none', background: 'var(--glass)', boxShadow: 'inset 0 0 0 1px var(--rim)' }}><Plus size={20} /></span>
          <span className="grow" style={{ fontSize: 16, fontWeight: 500 }}>Add account</span>
        </button>
      </div>
      <p className="dim" style={{ fontSize: 12.5, padding: '10px 8px 0' }}>Accounts stay signed in on this browser until you sign out of them in Settings.</p>
    </Sheet>
  )
}

function Row({ pubkey, current, onDone }: { pubkey: string; current: boolean; onDone: () => void }) {
  const { name, avatar } = usePerson(pubkey)
  useEffect(() => { void fetchProfile(pubkey) }, [pubkey])
  const shown = name || shortNpub(pubkey)
  const pick = () => {
    if (!current) {
      try {
        if (!useAuth.getState().switchTo(pubkey)) return toast("Couldn't open that account. Sign in to it again with Add account", 'error')
      } catch (e) { return toast((e as Error).message, 'error') }
      toast(`Switched to ${shown}`, 'success')
    }
    onDone()
  }
  return (
    <button type="button" className="line hov" style={{ minHeight: 64, gap: 14 }} aria-current={current || undefined} aria-label={current ? `${shown}, in use` : `Switch to ${shown}`} onClick={pick}>
      <Avatar name={shown} src={avatar} size={44} />
      <span className="grow" style={{ minWidth: 0 }}>
        <span className="one" style={{ display: 'block', fontSize: 16, fontWeight: 600 }} dir="auto">{shown}</span>
        <span className="meta one" style={{ display: 'block' }}>{shortNpub(pubkey)}</span>
      </span>
      {current && <CircleCheck size={24} style={{ color: 'var(--accent)', flex: 'none' }} />}
    </button>
  )
}
