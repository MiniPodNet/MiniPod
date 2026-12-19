// Shared by the app, the front page, clip links and the legal pages.
import { useEffect } from 'react'
import { CircleAlert, CircleCheck, Info } from 'lucide-react'
import { toast, useApp } from '../state/app'
import { onSignerApproval } from '../state/auth'

export const APP_STORE = 'https://apps.apple.com/app/id6761760125'
export const PLAY_STORE = 'https://play.google.com/store/apps/details?id=net.minipod.android'

export function Toasts() {
  const toasts = useApp(s => s.toasts)
  // A signer app that wants a yes in the browser (nsec.app and others) asks here once signed in.
  // A button, because browsers block pages opened without a tap.
  useEffect(() => onSignerApproval(url => toast('Your signer app wants you to approve this.', 'info', { label: 'Approve', href: url })), [])
  return <div className="toasts" role="status" aria-live="polite">{toasts.map(t => <div key={t.id} className="toast glass">{t.type === 'success' ? <CircleCheck size={17} /> : t.type === 'error' ? <CircleAlert size={17} color="var(--danger)" /> : <Info size={17} />}{t.text}{t.link && <a className="toast-link" href={t.link.href} target="_blank" rel="noopener noreferrer">{t.link.label}</a>}</div>)}</div>
}

/** The browser's own chrome follows the theme. */
export function useThemeColor(style: string) {
  useEffect(() => {
    const color = style === 'light' ? '#f2f2f4' : '#000000'
    document.querySelector('meta[name="theme-color"]')?.setAttribute('content', color)
    document.documentElement.style.background = document.body.style.background = color
  }, [style])
}
