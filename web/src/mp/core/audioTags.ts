// Audio files picked from the device can carry hidden details: a title, artist, artwork, the
// recorder app, a project name, sometimes where and when it was made. Before a file is shared, only
// what's needed to play the sound is kept; everything else is blanked or removed. The sound itself
// isn't touched (nothing is re-encoded). Same rules as iOS AudioTags.swift and Android AudioTags.kt.
//
// - MP4 / M4A / 3GP: tag boxes ("udta", "meta", "uuid", and any unknown top-level box) become empty
//   "free" boxes, padding ("free", "skip", "wide", FLAC padding) is zeroed in case it hides text,
//   and the creation and change dates are zeroed.
// - WAV: only "fmt ", "fact" and "data" stay; every other chunk becomes an empty "JUNK" chunk.
// - AIFF: only "COMM", "SSND" and "FVER" stay; every other chunk becomes an empty "FLLR" chunk.
// - CAF: only the chunks that describe and hold the sound stay; others become empty "free" chunks.
// - FLAC: only STREAMINFO and SEEKTABLE stay; other blocks (tags, pictures) become empty padding.
// - Ogg (Opus, Vorbis): the comment header is replaced by an empty one.
// - MP3 and AAC: ID3 tags at the start and ID3, APE and ID3v1 tags at the end are cut off.
// - AMR has no tags, so it's kept as it is.
// Anything else is refused (`AudioTagsError`), so a file is never shared with details still in it.
// Every loop moves forward on every step and nesting is capped, so a damaged file can't hang it.

export class AudioTagsError extends Error {
  constructor() { super("MiniPod can't remove hidden details from this kind of file. Use MP3, M4A, WAV, AIFF, FLAC, CAF, Ogg or AMR.") }
}

const ascii = (b: Uint8Array, at: number, n: number) => at < 0 || at + n > b.length ? '' : String.fromCharCode(...b.subarray(at, at + n))
const be32 = (b: Uint8Array, at: number) => b[at] * 0x1000000 + (b[at + 1] << 16) + (b[at + 2] << 8) + b[at + 3]
const le32 = (b: Uint8Array, at: number) => b[at + 3] * 0x1000000 + (b[at + 2] << 16) + (b[at + 1] << 8) + b[at]
const setAscii = (b: Uint8Array, at: number, s: string) => { for (let i = 0; i < 4; i++) b[at + i] = s.charCodeAt(i) }
const synchsafe = (b: Uint8Array, at: number) => ((b[at] & 0x7f) << 21) | ((b[at + 1] & 0x7f) << 14) | ((b[at + 2] & 0x7f) << 7) | (b[at + 3] & 0x7f)

export function stripAudioTags(input: Uint8Array): Uint8Array {
  if (input.length < 12) throw new AudioTagsError()
  if (ascii(input, 4, 4) === 'ftyp') return stripMp4(input.slice(), 0, input.length, 0)
  if (ascii(input, 0, 4) === 'RIFF' && ascii(input, 8, 4) === 'WAVE') return stripChunks(input.slice(), false, RIFF_KEEP, 'JUNK', 'data')
  if (ascii(input, 0, 4) === 'FORM' && (ascii(input, 8, 4) === 'AIFF' || ascii(input, 8, 4) === 'AIFC')) return stripChunks(input.slice(), true, AIFF_KEEP, 'FLLR', 'SSND')
  if (ascii(input, 0, 4) === 'caff') return stripCaf(input.slice())
  if (ascii(input, 0, 4) === 'OggS') return stripOgg(input)
  if (ascii(input, 0, 5) === '#!AMR') return input
  const start = afterId3(input)
  if (ascii(input, start, 4) === 'fLaC') return stripFlac(input.slice(start))
  let sound = start
  while (sound < input.length && sound - start < 65536 && input[sound] === 0) sound++ // padding some encoders leave
  if (input[sound] === 0xff && (input[sound + 1] & 0xe0) === 0xe0) return input.slice(start, endWithoutTags(input, sound))
  throw new AudioTagsError()
}

// MARK: MP3 and AAC

/** Where the sound starts after any ID3v2 tags. */
function afterId3(b: Uint8Array): number {
  let start = 0
  while (start + 10 <= b.length && ascii(b, start, 3) === 'ID3') {
    const next = start + 10 + synchsafe(b, start + 6) + ((b[start + 5] & 0x10) ? 10 : 0)
    if (next > b.length) throw new AudioTagsError()
    start = next
  }
  return start
}

/** Where the sound ends, before any ID3v1, APE or ID3v2 tags at the end. Every step cuts at least 20 bytes. */
function endWithoutTags(b: Uint8Array, start: number): number {
  let end = b.length
  for (;;) {
    if (end - start >= 128 && ascii(b, end - 128, 3) === 'TAG') { end -= 128; continue }
    if (end - start >= 32 && ascii(b, end - 32, 8) === 'APETAGEX') {
      const size = le32(b, end - 32 + 12) // the items and this footer
      const total = size + ((b[end - 32 + 23] & 0x80) ? 32 : 0)
      if (size < 32 || total > end - start) throw new AudioTagsError()
      end -= total; continue
    }
    if (end - start >= 10 && ascii(b, end - 10, 3) === '3DI') {
      const total = synchsafe(b, end - 4) + 20
      if (total > end - start) throw new AudioTagsError()
      end -= total; continue
    }
    return end
  }
}

// MARK: MP4

const MP4_KEEP_TOP = new Set(['ftyp', 'moov', 'mdat', 'free', 'skip', 'wide', 'moof', 'mfra', 'sidx', 'styp', 'pdin'])
const MP4_CONTAINERS = new Set(['moov', 'trak', 'mdia', 'minf', 'stbl', 'edts', 'dinf', 'mvex', 'moof', 'traf', 'mfra'])
const MP4_TAGS = new Set(['udta', 'meta', 'uuid', 'Xtra', 'ilst', 'free', 'skip', 'wide'])
const MP4_DATED = new Set(['mvhd', 'tkhd', 'mdhd'])

function stripMp4(b: Uint8Array, from: number, to: number, depth: number): Uint8Array {
  if (depth > 8) throw new AudioTagsError()
  let at = from
  while (at + 8 <= to) {
    let size = be32(b, at)
    let header = 8
    if (size === 1) {
      if (at + 16 > to || be32(b, at + 8) !== 0) throw new AudioTagsError()
      size = be32(b, at + 12); header = 16
    } else if (size === 0) size = to - at
    if (size < header || at + size > to) throw new AudioTagsError()
    const type = ascii(b, at + 4, 4)
    if (MP4_TAGS.has(type) || (depth === 0 && !MP4_KEEP_TOP.has(type))) {
      setAscii(b, at + 4, 'free')
      b.fill(0, at + header, at + size)
    } else if (MP4_CONTAINERS.has(type)) stripMp4(b, at + header, at + size, depth + 1)
    else if (MP4_DATED.has(type)) {
      // Version 0 keeps the creation and change dates in 4 bytes each, version 1 in 8.
      const n = b[at + header] === 1 ? 16 : 8
      if (size >= header + 4 + n) b.fill(0, at + header + 4, at + header + 4 + n)
    }
    at += size
  }
  return b
}

// MARK: WAV, AIFF and CAF

const RIFF_KEEP = new Set(['fmt ', 'fact', 'data'])
const AIFF_KEEP = new Set(['COMM', 'SSND', 'FVER'])

function stripChunks(b: Uint8Array, bigEndian: boolean, keep: Set<string>, filler: string, sound: string): Uint8Array {
  let at = 12
  while (at + 8 <= b.length) {
    const size = bigEndian ? be32(b, at + 4) : le32(b, at + 4)
    const end = at + 8 + size
    if (end > b.length) {
      // Recorders often leave a wrong size on the sound itself, which runs to the end.
      if (ascii(b, at, 4) === sound) break
      throw new AudioTagsError()
    }
    if (!keep.has(ascii(b, at, 4))) { setAscii(b, at, filler); b.fill(0, at + 8, end) }
    at = end + (size & 1)
  }
  return b
}

const CAF_KEEP = new Set(['desc', 'data', 'pakt', 'kuki', 'chan'])

function stripCaf(b: Uint8Array): Uint8Array {
  let at = 8
  while (at + 12 <= b.length) {
    const type = ascii(b, at, 4)
    const high = be32(b, at + 4), low = be32(b, at + 8)
    // A "data" chunk of unknown size (all ones) runs to the end of the file.
    if (type === 'data' && high === 0xffffffff && low === 0xffffffff) break
    const end = at + 12 + low
    if (high !== 0 || end > b.length) throw new AudioTagsError()
    if (!CAF_KEEP.has(type)) { setAscii(b, at, 'free'); b.fill(0, at + 12, end) }
    at = end
  }
  return b
}

// MARK: FLAC

function stripFlac(b: Uint8Array): Uint8Array {
  let at = 4
  for (;;) {
    if (at + 4 > b.length) throw new AudioTagsError()
    const last = b[at] & 0x80, type = b[at] & 0x7f
    const end = at + 4 + ((b[at + 1] << 16) | (b[at + 2] << 8) | b[at + 3])
    if (end > b.length) throw new AudioTagsError()
    if (type !== 0 && type !== 3) { b[at] = last | 1; b.fill(0, at + 4, end) }
    at = end
    if (last) break
  }
  return b.slice(0, endWithoutTags(b, at))
}

// MARK: Ogg

type OggPage = { flags: number; granule: Uint8Array; serial: number; lacing: Uint8Array; body: Uint8Array; end: number }

function oggPage(b: Uint8Array, at: number): OggPage {
  if (ascii(b, at, 4) !== 'OggS' || b[at + 4] !== 0 || at + 27 > b.length) throw new AudioTagsError()
  const count = b[at + 26]
  const start = at + 27 + count
  if (start > b.length) throw new AudioTagsError()
  const lacing = b.subarray(at + 27, start)
  let length = 0
  for (const n of lacing) length += n
  if (start + length > b.length) throw new AudioTagsError()
  return { flags: b[at + 5], granule: b.subarray(at + 6, at + 14), serial: le32(b, at + 14), lacing, body: b.subarray(start, start + length), end: start + length }
}

const CRC = (() => {
  const t = new Uint32Array(256)
  for (let i = 0; i < 256; i++) {
    let r = i << 24
    for (let j = 0; j < 8; j++) r = (r & 0x80000000) ? ((r << 1) ^ 0x04c11db7) : (r << 1)
    t[i] = r >>> 0
  }
  return t
})()

function oggBytes(flags: number, granule: Uint8Array, serial: number, seq: number, lacing: ArrayLike<number>, body: ArrayLike<number>): Uint8Array {
  const out = new Uint8Array(27 + lacing.length + body.length)
  out.set([0x4f, 0x67, 0x67, 0x53, 0, flags])
  out.set(granule, 6)
  const v = new DataView(out.buffer)
  v.setUint32(14, serial, true)
  v.setUint32(18, seq, true)
  out[26] = lacing.length
  out.set(lacing, 27)
  out.set(body, 27 + lacing.length)
  let crc = 0
  for (let i = 0; i < out.length; i++) crc = ((crc << 8) ^ CRC[((crc >>> 24) ^ out[i]) & 0xff]) >>> 0
  v.setUint32(22, crc, true)
  return out
}

const bytes = (s: string) => [...s].map(c => c.charCodeAt(0))

function stripOgg(b: Uint8Array): Uint8Array {
  // The first page holds only the identification header. The comment header (and, for Vorbis, the
  // setup header) follow and end a page, and the sound starts on a fresh page.
  const first = oggPage(b, 0)
  if (first.lacing.length !== 1 || first.lacing[0] === 255) throw new AudioTagsError()
  const opus = ascii(first.body, 0, 8) === 'OpusHead'
  const vorbis = first.body[0] === 1 && ascii(first.body, 1, 6) === 'vorbis'
  if (!opus && !vorbis) throw new AudioTagsError()
  const wanted = opus ? 1 : 2
  const packets: Uint8Array[] = []
  let part: number[] = []
  let at = first.end
  while (packets.length < wanted) {
    const p = oggPage(b, at)
    if (p.serial !== first.serial) throw new AudioTagsError()
    let o = 0
    for (const n of p.lacing) {
      for (let i = 0; i < n; i++) part.push(p.body[o + i])
      o += n
      if (n < 255) { packets.push(Uint8Array.from(part)); part = [] }
    }
    at = p.end
    if (packets.length > wanted || (packets.length === wanted && part.length)) throw new AudioTagsError()
  }
  const comment = packets[0]
  if (opus ? ascii(comment, 0, 8) !== 'OpusTags' : (comment[0] !== 3 || ascii(comment, 1, 6) !== 'vorbis')) throw new AudioTagsError()
  const empty = opus ? [...bytes('OpusTags'), 0, 0, 0, 0, 0, 0, 0, 0] : [3, ...bytes('vorbis'), 0, 0, 0, 0, 0, 0, 0, 0, 1]
  const out: Uint8Array[] = [b.subarray(0, first.end)]
  let seq = 1
  const zero = new Uint8Array(8)
  // New header pages: at most 255 lacing values each, a packet carrying on to the next page if needed.
  let lacing: number[] = [], body: number[] = [], continued = false
  const flush = (next: boolean) => {
    out.push(oggBytes(continued ? 1 : 0, zero, first.serial, seq++, lacing, body))
    lacing = []; body = []; continued = next
  }
  for (const packet of [Uint8Array.from(empty), ...packets.slice(1)]) {
    for (let o = 0; ;) {
      const n = Math.min(255, packet.length - o)
      lacing.push(n)
      for (let i = 0; i < n; i++) body.push(packet[o + i])
      o += n
      if (lacing.length === 255) flush(n === 255)
      if (n < 255) break
    }
  }
  if (lacing.length) flush(false)
  // The sound is copied page by page, numbered on from the new header pages.
  while (at < b.length) {
    const p = oggPage(b, at)
    if (p.serial !== first.serial) throw new AudioTagsError()
    out.push(oggBytes(p.flags, p.granule, p.serial, seq++, p.lacing, p.body))
    at = p.end
  }
  const result = new Uint8Array(out.reduce((s, x) => s + x.length, 0))
  let w = 0
  for (const x of out) { result.set(x, w); w += x.length }
  return result
}
