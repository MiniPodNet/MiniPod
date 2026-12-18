// Audio files picked from the device can carry tags: a title, artist, artwork, the recorder app,
// sometimes where and when it was made. Those are blanked before a file is shared. The sound itself
// isn't touched (nothing is re-encoded), and the file keeps its exact length, so nothing that points
// into it breaks. Same rules as iOS AudioTags.swift and Android AudioTags.kt.
//
// - MP3 and AAC: ID3v2 at the start, ID3v1 and APE tags at the end, are cut off.
// - MP4 / M4A: "udta" and "meta" boxes are turned into empty "free" boxes.
// - WAV: "LIST", "id3 " and "bext" chunks are turned into empty "JUNK" chunks.

const ascii = (b: Uint8Array, at: number, n: number) => String.fromCharCode(...b.subarray(at, at + n))

export function stripAudioTags(input: Uint8Array): Uint8Array {
  if (input.length < 12) return input
  const kind = ascii(input, 4, 4)
  if (kind === 'ftyp') return stripMp4(input.slice())
  if (ascii(input, 0, 4) === 'RIFF' && ascii(input, 8, 4) === 'WAVE') return stripWav(input.slice())
  return stripId3(input)
}

function stripId3(b: Uint8Array): Uint8Array {
  let start = 0
  // One or more ID3v2 tags at the start: "ID3", version, flags, then a 28-bit size (7 bits a byte).
  while (start + 10 <= b.length && ascii(b, start, 3) === 'ID3') {
    const size = ((b[start + 6] & 0x7f) << 21) | ((b[start + 7] & 0x7f) << 14) | ((b[start + 8] & 0x7f) << 7) | (b[start + 9] & 0x7f)
    const footer = (b[start + 5] & 0x10) ? 10 : 0
    const next = start + 10 + size + footer
    if (next > b.length) break
    start = next
  }
  let end = b.length
  for (let again = true; again;) {
    again = false
    if (end - start >= 128 && ascii(b, end - 128, 3) === 'TAG') { end -= 128; again = true }
    if (end - start >= 32 && ascii(b, end - 32, 8) === 'APETAGEX') {
      const v = new DataView(b.buffer, b.byteOffset + end - 32, 32)
      const size = v.getUint32(12, true) // footer + items
      const hasHeader = (v.getUint32(20, true) & 0x80000000) !== 0
      const total = size + (hasHeader ? 32 : 0)
      if (total <= end - start) { end -= total; again = true }
    }
  }
  return start === 0 && end === b.length ? b : b.slice(start, end)
}

const MP4_CONTAINERS = new Set(['moov', 'trak', 'mdia', 'minf', 'stbl', 'edts', 'dinf'])
const MP4_TAGS = new Set(['udta', 'meta', 'uuid'])

function stripMp4(b: Uint8Array, from = 0, to = b.length): Uint8Array {
  const v = new DataView(b.buffer, b.byteOffset, b.byteLength)
  let at = from
  while (at + 8 <= to) {
    let size = v.getUint32(at)
    let header = 8
    if (size === 1) {
      if (at + 16 > to) break
      const big = v.getBigUint64(at + 8)
      if (big > BigInt(to - at)) break
      size = Number(big); header = 16
    } else if (size === 0) size = to - at
    if (size < header || at + size > to) break
    const type = ascii(b, at + 4, 4)
    if (MP4_TAGS.has(type)) {
      b.set([0x66, 0x72, 0x65, 0x65], at + 4) // "free"
      b.fill(0, at + header, at + size)
    } else if (MP4_CONTAINERS.has(type)) stripMp4(b, at + header, at + size)
    at += size
  }
  return b
}

const WAV_TAGS = new Set(['LIST', 'id3 ', 'ID3 ', 'bext'])

function stripWav(b: Uint8Array): Uint8Array {
  const v = new DataView(b.buffer, b.byteOffset, b.byteLength)
  let at = 12
  while (at + 8 <= b.length) {
    const size = v.getUint32(at + 4, true)
    const end = at + 8 + size
    if (end > b.length) break
    if (WAV_TAGS.has(ascii(b, at, 4))) {
      b.set([0x4a, 0x55, 0x4e, 0x4b], at) // "JUNK"
      b.fill(0, at + 8, end)
    }
    at = end + (size & 1)
  }
  return b
}
