// What's on screen: theme, tab, open sheets, toasts.
import type { Invite } from '../core/invite'
import { create } from 'zustand'
import type { Clip } from '../core/posts'
import { load, save } from '../core/storage'

export type Style = 'dark' | 'light' | 'ember' | 'forest'
export const STYLES: Style[] = ['dark', 'light', 'ember', 'forest']
export type Tab = 'listen' | 'chats' | 'talk' | 'profile'
export interface ReportTarget { pubkey: string; name: string; eventId?: string }

export type Sheet =
  | { type: 'signIn'; invitedBy?: string; linkAuthor?: string }
  | { type: 'accounts' }
  | { type: 'settings'; page?: string }
  | { type: 'notifications' }
  | { type: 'person'; pubkey: string; name?: string; avatar?: string }
  | { type: 'replies'; clip: Clip }
  | { type: 'reply'; clip: Clip }
  | { type: 'report'; target: ReportTarget; onDone?: () => void }
  | { type: 'editProfile' }
  | { type: 'qr'; pubkey: string; name: string }
  | { type: 'zap'; clip: Clip }
  | { type: 'newChat' }
  | { type: 'sendTo' }
  | { type: 'pickPeople'; group: boolean; addTo?: string }
  | { type: 'groupInfo'; id: string }
  | { type: 'chatRequests' }
  | { type: 'linkInvite'; inv: Invite }
  | { type: 'shareMe' }
  | { type: 'friends' }
  | { type: 'addFriends' }
  | { type: 'askConsent'; onYes: () => void }
  | { type: 'actions'; title: string; message?: string; actions: { label: string; destructive?: boolean; run: () => void }[] }

export interface Toast { id: number; text: string; type: 'info' | 'success' | 'error'; link?: { label: string; href: string } }

interface App {
  style: Style
  tab: Tab
  sheets: Sheet[]
  toasts: Toast[]
  search: boolean
  expanded: Clip | null
  barHidden: boolean
  /** "New clip" is open over Home (the orange plus). */
  newClip: boolean
  setStyle: (s: Style) => void
  setTab: (t: Tab) => void
  open: (s: Sheet) => void
  close: () => void
  closeAll: () => void
  toast: (text: string, type?: Toast['type'], link?: Toast['link']) => void
  set: (patch: Partial<Pick<App, 'search' | 'expanded' | 'barHidden' | 'newClip'>>) => void
}

const STYLE_KEY = 'mp2.style'
let toastId = 0

export const useApp = create<App>((set, get) => ({
  style: STYLES.includes(load<Style>(STYLE_KEY, 'dark')) ? load<Style>(STYLE_KEY, 'dark') : 'dark',
  tab: 'listen',
  sheets: [],
  toasts: [],
  search: false,
  expanded: null,
  barHidden: false,
  newClip: false,
  setStyle: style => { save(STYLE_KEY, style); set({ style }) },
  setTab: tab => set({ tab, barHidden: false }),
  open: sheet => set({ sheets: [...get().sheets, sheet] }),
  close: () => set({ sheets: get().sheets.slice(0, -1) }),
  closeAll: () => set({ sheets: [] }),
  toast: (text, type = 'info', link) => {
    const id = ++toastId
    set({ toasts: [...get().toasts.slice(-1), { id, text, type, link }] })
    // One with a button stays long enough to tap it.
    setTimeout(() => set({ toasts: get().toasts.filter(t => t.id !== id) }), link ? 20000 : type === 'error' ? 4200 : 2600)
  },
  set: patch => set(patch),
}))

export const toast = (text: string, type?: Toast['type'], link?: Toast['link']) => useApp.getState().toast(text, type, link)
export const openSheet = (s: Sheet) => useApp.getState().open(s)

export function haptic(ms = 8) { try { navigator.vibrate?.(ms) } catch { /* not supported */ } }
