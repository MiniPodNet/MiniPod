import { useEffect, useRef, type ReactNode } from 'react'
import { ChevronLeft } from 'lucide-react'
import { useApp } from '../state/app'
import { cx } from './kit'

/** A page that slides up over the app. Escape, or a tap beside it, closes it. */
export function Sheet({ title, done, cancel, left, onBack, onCancel, locked, auto, children }: {
  title?: string; done?: string; cancel?: string; left?: ReactNode; onBack?: () => void; onCancel?: () => void; locked?: boolean; auto?: boolean; children: ReactNode
}) {
  const close = useApp(s => s.close)
  const ref = useRef<HTMLDivElement>(null)
  const leave = () => { if (!locked) (onCancel ?? close)() }
  const leaveRef = useRef(leave)
  leaveRef.current = leave

  useEffect(() => {
    const before = document.activeElement as HTMLElement | null
    ref.current?.focus({ preventScroll: true })
    return () => before?.focus?.({ preventScroll: true })
  }, [])

  return (
    <div className="sheetwrap" onClick={e => { if (e.target === e.currentTarget) leave() }}>
      <div
        ref={ref} className={cx('sheet', auto && 'auto')} role="dialog" aria-modal="true" aria-label={title ?? 'MiniPod'} tabIndex={-1}
        onKeyDown={e => {
          if (e.key === 'Escape') { e.stopPropagation(); leaveRef.current() }
          if (e.key !== 'Tab') return
          const all = [...ref.current!.querySelectorAll<HTMLElement>('button:not(:disabled),input,textarea,select,a[href],[tabindex="0"]')]
          if (!all.length) return
          const at = all.indexOf(document.activeElement as HTMLElement)
          if (e.shiftKey ? at <= 0 : at === all.length - 1) { e.preventDefault(); all[e.shiftKey ? all.length - 1 : 0].focus() }
        }}
      >
        {!auto && (
          <div className="sheethead">
            <span className="row">
              {onBack ? <button type="button" aria-label="Back" onClick={onBack}><ChevronLeft size={24} /></button> : left}
              {cancel && <button type="button" disabled={locked && !onCancel} onClick={onCancel ?? close}>{cancel}</button>}
            </span>
            <span className="t one">{title}</span>
            <span style={{ textAlign: 'right' }}>{done && <button type="button" style={{ fontWeight: 600 }} onClick={close}>{done}</button>}</span>
          </div>
        )}
        <div className="sheetbody">{children}</div>
      </div>
    </div>
  )
}
