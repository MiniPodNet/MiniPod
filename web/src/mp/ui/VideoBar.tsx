// "Making video 42% · Cancel" while a share video is made, then "Video ready · Share".
import { X } from 'lucide-react'
import { cancelClipVideo, sendClipVideo, useClipVideo } from './clipVideo'

export function VideoBar() {
  const { progress, ready } = useClipVideo()
  if (progress !== null) return (
    <div className="videobar glass" role="status" aria-label={`Making video, ${Math.round(progress * 100)} percent`}>
      <progress max={1} value={progress} />
      <span className="num">Making video {Math.round(progress * 100)}%</span>
      <button type="button" className="press" onClick={cancelClipVideo}>Cancel</button>
    </div>
  )
  if (!ready) return null
  return (
    <div className="videobar glass" role="status">
      <span>Video ready</span>
      <button type="button" className="press" onClick={() => void sendClipVideo()}>Share</button>
      <button type="button" className="press dim" aria-label="Close" onClick={cancelClipVideo}><X size={16} /></button>
    </div>
  )
}
