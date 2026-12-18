import { useMemo } from 'react'
import { encode } from 'uqr'

export function Qr({ text, label }: { text: string; label: string }) {
  const { size, path } = useMemo(() => {
    const { data, size } = encode(text, { ecc: 'L', border: 1 })
    let path = ''
    data.forEach((row, y) => row.forEach((on, x) => { if (on) path += `M${x} ${y}h1v1h-1z` }))
    return { size, path }
  }, [text])
  return (
    <div style={{ background: '#fff', borderRadius: 18, padding: 10, width: '100%', maxWidth: 280, margin: '0 auto' }}>
      <svg role="img" aria-label={label} viewBox={`0 0 ${size} ${size}`} shapeRendering="crispEdges" style={{ width: '100%' }}><path d={path} fill="#000" /></svg>
    </div>
  )
}
