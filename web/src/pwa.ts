// Offline use and updates. A new version is downloaded quietly and takes over only when nothing would
// be interrupted: not while a clip plays, something is being recorded, or a page is open.
import { registerSW } from 'virtual:pwa-register'
import { feedPlayer, sidePlayer } from './mp/core/player'
import { useApp } from './mp/state/app'

const CHECK_EVERY = 60 * 60 * 1000

export function startPwa() {
  let ready = false
  const busy = () => {
    const s = useApp.getState()
    const sounding = [feedPlayer, sidePlayer].some(p => ['playing', 'loading'].includes(p.current.state))
    return sounding || s.sheets.length > 0 || s.search || !!s.expanded || s.newClip || s.tab === 'chats'
  }
  const update = registerSW({
    immediate: true,
    onNeedRefresh: () => { ready = true; apply() },
    onRegisteredSW: (_url, registration) => {
      if (registration) setInterval(() => { if (navigator.onLine) registration.update().catch(() => undefined) }, CHECK_EVERY)
    },
  })
  // Out of sight and quiet: the moment nobody notices.
  const apply = () => { if (ready && document.hidden && !busy()) void update(true) }
  document.addEventListener('visibilitychange', apply)
}
