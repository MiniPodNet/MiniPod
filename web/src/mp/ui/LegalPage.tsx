// /terms, /privacy and /community, and the same pages inside Settings.
import { useApp } from '../state/app'
import { Mark } from './kit'
import { LEGAL, type LegalPage as Page } from './legal'
import { useThemeColor } from './page'

export function LegalPage({ page }: { page: Page }) {
  const style = useApp(s => s.style)
  useThemeColor(style)
  return (
    <div className="mp" data-style={style}><main className="scroll"><div className="col stack" style={{ padding: 'calc(24px + var(--safe-t)) 20px 40px', gap: 18 }}>
      <a href="/" aria-label="MiniPod"><Mark size={40} /></a><h1 style={{ fontSize: 28, fontWeight: 700 }}>{LEGAL[page].title}</h1><Legal page={page} />
    </div></main></div>
  )
}

export function Legal({ page }: { page: Page }) {
  return <div className="stack sel" style={{ gap: 12 }}>{LEGAL[page].sections.map(([t, b]) => <section key={t} className="panel" style={{ borderRadius: 18 }}><h2 style={{ fontSize: 16, fontWeight: 600, marginBottom: 5 }}>{t}</h2><p className="dim" style={{ fontSize: 14.5, lineHeight: 1.5 }}>{b}</p></section>)}</div>
}
