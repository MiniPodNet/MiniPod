// Publishing a recorded clip or a voice reply.
import { upload } from '../core/blossom'
import { hashtagsIn } from '../core/filters'
import { Kind } from '../core/nostr'
import { clipFrom, type Clip } from '../core/posts'
import type { Recording } from '../core/recorder'
import { me, publish, signAs } from './auth'

const NOT_PUBLISHED = "No relay accepted the post. Your clip is safe here: try again."

export async function postClip(r: Recording, info: { title: string; tags: string[]; language: string }, onProgress: (f: number) => void): Promise<Clip | null> {
  // Posted as the account that started it: if another one is in use after the upload, nothing is posted.
  const author = me()
  const url = await upload(r.blob, author, signAs(author), onProgress)
  const title = info.title.trim()
  const tags: string[][] = [['url', url], ['duration', String(Math.max(1, Math.round(r.duration)))]]
  if (title) tags.push(['title', title])
  for (const t of new Set([...info.tags, ...hashtagsIn(title)])) tags.push(['t', t])
  tags.push(['L', 'ISO-639-1'], ['l', info.language, 'ISO-639-1'])
  // NIP-A0: a voice clip's content is its audio link, so other Nostr apps can play it.
  const event = await publish({ kind: Kind.voice, tags, content: url, as: author })
  if (!event) throw new Error(NOT_PUBLISHED)
  return clipFrom(event)
}

export async function postReply(r: Recording, to: Clip, onProgress: (f: number) => void): Promise<Clip | null> {
  const author = me()
  const url = await upload(r.blob, author, signAs(author), onProgress)
  const event = await publish({
    kind: Kind.voiceComment, content: url, as: author,
    // Without its own d tag, a new reply would replace this person's earlier one on relays.
    tags: [['d', crypto.randomUUID()], ['url', url], ['duration', String(Math.max(1, Math.round(r.duration)))], ['e', to.id], ['p', to.pubkey]],
  })
  if (!event) throw new Error(NOT_PUBLISHED)
  return clipFrom(event)
}
