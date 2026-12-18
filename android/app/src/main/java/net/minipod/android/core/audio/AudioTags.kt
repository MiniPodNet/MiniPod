package net.minipod.android.core.audio

/**
 * Audio files picked from the device can carry tags: a title, artist, artwork, the recorder app,
 * sometimes where and when it was made. Those are blanked before a file is shared. The sound itself
 * isn't touched (nothing is re-encoded), and the file keeps its exact length, so nothing that points
 * into it breaks. Same rules as iOS AudioTags.swift and web audioTags.ts.
 *
 * - MP3 and AAC: ID3v2 at the start, ID3v1 and APE tags at the end, are cut off.
 * - MP4 / M4A: "udta", "meta" and "uuid" boxes are turned into empty "free" boxes.
 * - WAV: "LIST", "id3 " and "bext" chunks are turned into empty "JUNK" chunks.
 */
object AudioTags {
    fun strip(input: ByteArray): ByteArray {
        if (input.size < 12) return input
        if (ascii(input, 4, 4) == "ftyp") return input.copyOf().also { stripMp4(it, 0, it.size) }
        if (ascii(input, 0, 4) == "RIFF" && ascii(input, 8, 4) == "WAVE") return input.copyOf().also { stripWav(it) }
        return stripId3(input)
    }

    private fun ascii(b: ByteArray, at: Int, n: Int): String =
        if (at < 0 || at + n > b.size) "" else String(b, at, n, Charsets.ISO_8859_1)
    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xff
    private fun be32(b: ByteArray, at: Int): Long =
        (u(b, at).toLong() shl 24) or (u(b, at + 1).toLong() shl 16) or (u(b, at + 2).toLong() shl 8) or u(b, at + 3).toLong()
    private fun le32(b: ByteArray, at: Int): Long =
        u(b, at).toLong() or (u(b, at + 1).toLong() shl 8) or (u(b, at + 2).toLong() shl 16) or (u(b, at + 3).toLong() shl 24)

    private fun stripId3(b: ByteArray): ByteArray {
        var start = 0
        while (start + 10 <= b.size && ascii(b, start, 3) == "ID3") {
            val size = ((u(b, start + 6) and 0x7f) shl 21) or ((u(b, start + 7) and 0x7f) shl 14) or
                ((u(b, start + 8) and 0x7f) shl 7) or (u(b, start + 9) and 0x7f)
            val footer = if (u(b, start + 5) and 0x10 != 0) 10 else 0
            val next = start + 10 + size + footer
            if (next > b.size) break
            start = next
        }
        var end = b.size
        var again = true
        while (again) {
            again = false
            if (end - start >= 128 && ascii(b, end - 128, 3) == "TAG") { end -= 128; again = true }
            if (end - start >= 32 && ascii(b, end - 32, 8) == "APETAGEX") {
                val size = le32(b, end - 32 + 12)
                val hasHeader = le32(b, end - 32 + 20) and 0x80000000L != 0L
                val total = size + if (hasHeader) 32 else 0
                if (total <= end - start) { end -= total.toInt(); again = true }
            }
        }
        return if (start == 0 && end == b.size) b else b.copyOfRange(start, end)
    }

    private val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")
    private val mp4Tags = setOf("udta", "meta", "uuid")

    private fun stripMp4(b: ByteArray, from: Int, to: Int) {
        var at = from
        while (at + 8 <= to) {
            var size = be32(b, at)
            var header = 8
            if (size == 1L) {
                if (at + 16 > to) break
                size = (be32(b, at + 8) shl 32) or be32(b, at + 12)
                header = 16
            } else if (size == 0L) size = (to - at).toLong()
            if (size < header || size > (to - at).toLong()) break
            val end = at + size.toInt()
            val type = ascii(b, at + 4, 4)
            if (type in mp4Tags) {
                "free".toByteArray(Charsets.ISO_8859_1).copyInto(b, at + 4)
                b.fill(0, at + header, end)
            } else if (type in containers) {
                stripMp4(b, at + header, end)
            }
            at = end
        }
    }

    private val wavTags = setOf("LIST", "id3 ", "ID3 ", "bext")

    private fun stripWav(b: ByteArray) {
        var at = 12
        while (at + 8 <= b.size) {
            val size = le32(b, at + 4)
            val end = at + 8 + size
            if (end > b.size) break
            val e = end.toInt()
            if (ascii(b, at, 4) in wavTags) {
                "JUNK".toByteArray(Charsets.ISO_8859_1).copyInto(b, at)
                b.fill(0, at + 8, e)
            }
            at = e + (size and 1L).toInt()
        }
    }
}
