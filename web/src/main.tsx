import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { Root } from './mp/Root'
import './index.css'
import { finishWipe } from './mp/core/storage'

if (import.meta.env.PROD) {
  import('./pwa').then(m => m.startPwa()).catch(() => undefined)
}

// MiniPod was updated while this page was open, and a part it needs is gone: load the new version
// (once, so a broken connection can't make it reload forever).
addEventListener('vite:preloadError', event => {
  let last = 0
  try { last = Number(sessionStorage.getItem('mp.reloaded') ?? 0); sessionStorage.setItem('mp.reloaded', String(Date.now())) } catch { /* private mode */ }
  if (Date.now() - last > 20_000) { event.preventDefault(); location.reload() }
})

// Anything "Delete everything" couldn't remove last time (a database another tab held open) goes now.
void finishWipe()

createRoot(document.getElementById('root')!).render(import.meta.env.DEV ? <StrictMode><Root /></StrictMode> : <Root />)
