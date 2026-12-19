package net.minipod.android.core.audio

/**
 * Audio files picked from the device can carry hidden details: a title, artist, artwork, the
 * recorder app, a project name, sometimes where and when it was made. Before a file is shared, only
 * what's needed to play the sound is kept; everything else is blanked or removed. The sound itself
 * isn't touched (nothing is re-encoded). Same rules as iOS AudioTags.swift and web audioTags.ts.
 *
 * - MP4 / M4A / 3GP: tag boxes ("udta", "meta", "uuid", and any unknown top-level box) become empty
 *   "free" boxes, padding ("free", "skip", "wide", FLAC padding) is zeroed in case it hides text,
 *   and the creation and change dates are zeroed.
 * - WAV: only "fmt ", "fact" and "data" stay; every other chunk becomes an empty "JUNK" chunk.
 * - AIFF: only "COMM", "SSND" and "FVER" stay; every other chunk becomes an empty "FLLR" chunk.
 * - CAF: only the chunks that describe and hold the sound stay; others become empty "free" chunks.
 * - FLAC: only STREAMINFO and SEEKTABLE stay; other blocks (tags, pictures) become empty padding.
 * - Ogg (Opus, Vorbis): the comment header is replaced by an empty one.
 * - MP3 and AAC: ID3 tags at the start and ID3, APE and ID3v1 tags at the end are cut off.
 * - AMR has no tags, so it's kept as it is.
 * Anything else is refused ([AudioTagsException]), so a file is never shared with details still in it.
 * Every loop moves forward on every step and nesting is capped, so a damaged file can't hang it.
 */
class AudioTagsException : IllegalArgumentException(
    "MiniPod can't remove hidden details from this kind of file. Use MP3, M4A, WAV, AIFF, FLAC, CAF, Ogg or AMR."
)

object AudioTags {
    fun strip(input: ByteArray): ByteArray {
        if (input.size < 12) throw AudioTagsException()
        if (ascii(input, 4, 4) == "ftyp") return input.copyOf().also { stripMp4(it, 0, it.size, 0) }
        if (ascii(input, 0, 4) == "RIFF" && ascii(input, 8, 4) == "WAVE") return input.copyOf().also { stripChunks(it, false, RIFF_KEEP, "JUNK", "data") }
        if (ascii(input, 0, 4) == "FORM" && (ascii(input, 8, 4) == "AIFF" || ascii(input, 8, 4) == "AIFC")) return input.copyOf().also { stripChunks(it, true, AIFF_KEEP, "FLLR", "SSND") }
        if (ascii(input, 0, 4) == "caff") return input.copyOf().also { stripCaf(it) }
        if (ascii(input, 0, 4) == "OggS") return stripOgg(input)
        if (ascii(input, 0, 5) == "#!AMR") return input
        val start = afterId3(input)
        if (ascii(input, start, 4) == "fLaC") return stripFlac(input.copyOfRange(start, input.size))
        var sound = start
        while (sound < input.size && sound - start < 65536 && input[sound].toInt() == 0) sound++ // padding some encoders leave
        if (sound + 1 < input.size && u(input, sound) == 0xff && (u(input, sound + 1) and 0xe0) == 0xe0) {
            return input.copyOfRange(start, endWithoutTags(input, sound))
        }
        throw AudioTagsException()
    }

    private fun ascii(b: ByteArray, at: Int, n: Int): String =
        if (at < 0 || at + n > b.size) "" else String(b, at, n, Charsets.ISO_8859_1)
    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xff
    private fun be32(b: ByteArray, at: Int): Long =
        (u(b, at).toLong() shl 24) or (u(b, at + 1).toLong() shl 16) or (u(b, at + 2).toLong() shl 8) or u(b, at + 3).toLong()
    private fun le32(b: ByteArray, at: Int): Long =
        u(b, at).toLong() or (u(b, at + 1).toLong() shl 8) or (u(b, at + 2).toLong() shl 16) or (u(b, at + 3).toLong() shl 24)
    private fun setAscii(b: ByteArray, at: Int, s: String) { for (i in 0 until 4) b[at + i] = s[i].code.toByte() }
    private fun synchsafe(b: ByteArray, at: Int): Long =
        (((u(b, at) and 0x7f) shl 21) or ((u(b, at + 1) and 0x7f) shl 14) or ((u(b, at + 2) and 0x7f) shl 7) or (u(b, at + 3) and 0x7f)).toLong()
    private fun zero(b: ByteArray, from: Int, to: Int) = b.fill(0, from, to)

    // MP3 and AAC

    /** Where the sound starts after any ID3v2 tags. */
    private fun afterId3(b: ByteArray): Int {
        var start = 0
        while (start + 10 <= b.size && ascii(b, start, 3) == "ID3") {
            val next = start + 10 + synchsafe(b, start + 6) + (if (u(b, start + 5) and 0x10 != 0) 10 else 0)
            if (next > b.size) throw AudioTagsException()
            start = next.toInt()
        }
        return start
    }

    /** Where the sound ends, before any ID3v1, APE or ID3v2 tags at the end. Every step cuts at least 20 bytes. */
    private fun endWithoutTags(b: ByteArray, start: Int): Int {
        var end = b.size
        while (true) {
            if (end - start >= 128 && ascii(b, end - 128, 3) == "TAG") { end -= 128; continue }
            if (end - start >= 32 && ascii(b, end - 32, 8) == "APETAGEX") {
                val size = le32(b, end - 32 + 12) // the items and this footer
                val total = size + if (u(b, end - 32 + 23) and 0x80 != 0) 32 else 0
                if (size < 32 || total > end - start) throw AudioTagsException()
                end -= total.toInt(); continue
            }
            if (end - start >= 10 && ascii(b, end - 10, 3) == "3DI") {
                val total = synchsafe(b, end - 4) + 20
                if (total > end - start) throw AudioTagsException()
                end -= total.toInt(); continue
            }
            return end
        }
    }

    // MP4

    private val MP4_KEEP_TOP = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "moof", "mfra", "sidx", "styp", "pdin")
    private val MP4_CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex", "moof", "traf", "mfra")
    private val MP4_TAGS = setOf("udta", "meta", "uuid", "Xtra", "ilst", "free", "skip", "wide")
    private val MP4_DATED = setOf("mvhd", "tkhd", "mdhd")

    private fun stripMp4(b: ByteArray, from: Int, to: Int, depth: Int) {
        if (depth > 8) throw AudioTagsException()
        var at = from
        while (at + 8 <= to) {
            var size = be32(b, at)
            var header = 8
            if (size == 1L) {
                if (at + 16 > to || be32(b, at + 8) != 0L) throw AudioTagsException()
                size = be32(b, at + 12); header = 16
            } else if (size == 0L) size = (to - at).toLong()
            if (size < header || at + size > to) throw AudioTagsException()
            val end = at + size.toInt()
            val type = ascii(b, at + 4, 4)
            if (type in MP4_TAGS || (depth == 0 && type !in MP4_KEEP_TOP)) {
                setAscii(b, at + 4, "free")
                zero(b, at + header, end)
            } else if (type in MP4_CONTAINERS) stripMp4(b, at + header, end, depth + 1)
            else if (type in MP4_DATED) {
                // Version 0 keeps the creation and change dates in 4 bytes each, version 1 in 8.
                val n = if (u(b, at + header) == 1) 16 else 8
                if (size >= header + 4 + n) zero(b, at + header + 4, at + header + 4 + n)
            }
            at = end
        }
    }

    // WAV, AIFF and CAF

    private val RIFF_KEEP = setOf("fmt ", "fact", "data")
    private val AIFF_KEEP = setOf("COMM", "SSND", "FVER")

    private fun stripChunks(b: ByteArray, bigEndian: Boolean, keep: Set<String>, filler: String, sound: String) {
        var at = 12
        while (at + 8 <= b.size) {
            val size = if (bigEndian) be32(b, at + 4) else le32(b, at + 4)
            val end = at + 8 + size
            if (end > b.size) {
                // Recorders often leave a wrong size on the sound itself, which runs to the end.
                if (ascii(b, at, 4) == sound) break
                throw AudioTagsException()
            }
            if (ascii(b, at, 4) !in keep) { setAscii(b, at, filler); zero(b, at + 8, end.toInt()) }
            at = (end + (size and 1)).toInt()
        }
    }

    private val CAF_KEEP = setOf("desc", "data", "pakt", "kuki", "chan")

    private fun stripCaf(b: ByteArray) {
        var at = 8
        while (at + 12 <= b.size) {
            val type = ascii(b, at, 4)
            val high = be32(b, at + 4)
            val low = be32(b, at + 8)
            // A "data" chunk of unknown size (all ones) runs to the end of the file.
            if (type == "data" && high == 0xffffffffL && low == 0xffffffffL) break
            val end = at + 12 + low
            if (high != 0L || end > b.size) throw AudioTagsException()
            if (type !in CAF_KEEP) { setAscii(b, at, "free"); zero(b, at + 12, end.toInt()) }
            at = end.toInt()
        }
    }

    // FLAC

    private fun stripFlac(b: ByteArray): ByteArray {
        var at = 4
        while (true) {
            if (at + 4 > b.size) throw AudioTagsException()
            val last = u(b, at) and 0x80
            val type = u(b, at) and 0x7f
            val end = at + 4 + ((u(b, at + 1) shl 16) or (u(b, at + 2) shl 8) or u(b, at + 3))
            if (end > b.size) throw AudioTagsException()
            if (type != 0 && type != 3) { b[at] = (last or 1).toByte(); zero(b, at + 4, end) }
            at = end
            if (last != 0) break
        }
        return b.copyOfRange(0, endWithoutTags(b, at))
    }

    // Ogg

    private class OggPage(val flags: Int, val granule: ByteArray, val serial: Long, val lacing: ByteArray, val body: ByteArray, val end: Int)

    private fun oggPage(b: ByteArray, at: Int): OggPage {
        if (ascii(b, at, 4) != "OggS" || at + 27 > b.size || b[at + 4].toInt() != 0) throw AudioTagsException()
        val count = u(b, at + 26)
        val start = at + 27 + count
        if (start > b.size) throw AudioTagsException()
        val lacing = b.copyOfRange(at + 27, start)
        val length = lacing.sumOf { it.toInt() and 0xff }
        if (start + length > b.size) throw AudioTagsException()
        return OggPage(u(b, at + 5), b.copyOfRange(at + 6, at + 14), le32(b, at + 14), lacing, b.copyOfRange(start, start + length), start + length)
    }

    private val CRC = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
        r
    }

    private fun oggBytes(flags: Int, granule: ByteArray, serial: Long, seq: Int, lacing: ByteArray, body: ByteArray): ByteArray {
        val out = ByteArray(27 + lacing.size + body.size)
        "OggS".forEachIndexed { i, c -> out[i] = c.code.toByte() }
        out[5] = flags.toByte()
        granule.copyInto(out, 6)
        for (i in 0 until 4) { out[14 + i] = (serial ushr (8 * i)).toByte(); out[18 + i] = (seq ushr (8 * i)).toByte() }
        out[26] = lacing.size.toByte()
        lacing.copyInto(out, 27)
        body.copyInto(out, 27 + lacing.size)
        var crc = 0
        for (x in out) crc = (crc shl 8) xor CRC[((crc ushr 24) xor (x.toInt() and 0xff)) and 0xff]
        for (i in 0 until 4) out[22 + i] = (crc ushr (8 * i)).toByte()
        return out
    }

    private fun stripOgg(b: ByteArray): ByteArray {
        // The first page holds only the identification header. The comment header (and, for Vorbis,
        // the setup header) follow and end a page, and the sound starts on a fresh page.
        val first = oggPage(b, 0)
        if (first.lacing.size != 1 || u(first.lacing, 0) == 255) throw AudioTagsException()
        val opus = ascii(first.body, 0, 8) == "OpusHead"
        val vorbis = first.body.isNotEmpty() && first.body[0].toInt() == 1 && ascii(first.body, 1, 6) == "vorbis"
        if (!opus && !vorbis) throw AudioTagsException()
        val wanted = if (opus) 1 else 2
        val packets = mutableListOf<ByteArray>()
        var part = java.io.ByteArrayOutputStream()
        var at = first.end
        while (packets.size < wanted) {
            val p = oggPage(b, at)
            if (p.serial != first.serial) throw AudioTagsException()
            var o = 0
            for (l in p.lacing) {
                val n = l.toInt() and 0xff
                part.write(p.body, o, n)
                o += n
                if (n < 255) { packets += part.toByteArray(); part = java.io.ByteArrayOutputStream() }
            }
            at = p.end
            if (packets.size > wanted || (packets.size == wanted && part.size() > 0)) throw AudioTagsException()
        }
        val comment = packets[0]
        val valid = if (opus) ascii(comment, 0, 8) == "OpusTags" else comment.isNotEmpty() && comment[0].toInt() == 3 && ascii(comment, 1, 6) == "vorbis"
        if (!valid) throw AudioTagsException()
        val empty = if (opus) "OpusTags".toByteArray(Charsets.ISO_8859_1) + ByteArray(8)
            else byteArrayOf(3) + "vorbis".toByteArray(Charsets.ISO_8859_1) + ByteArray(8) + byteArrayOf(1)
        val out = java.io.ByteArrayOutputStream(b.size)
        out.write(b, 0, first.end)
        var seq = 1
        val zeroGranule = ByteArray(8)
        // New header pages: at most 255 lacing values each, a packet carrying on to the next page if needed.
        var lacing = java.io.ByteArrayOutputStream()
        var body = java.io.ByteArrayOutputStream()
        var continued = false
        fun flush(next: Boolean) {
            out.write(oggBytes(if (continued) 1 else 0, zeroGranule, first.serial, seq++, lacing.toByteArray(), body.toByteArray()))
            lacing = java.io.ByteArrayOutputStream(); body = java.io.ByteArrayOutputStream(); continued = next
        }
        for (packet in listOf(empty) + packets.drop(1)) {
            var o = 0
            while (true) {
                val n = minOf(255, packet.size - o)
                lacing.write(n)
                body.write(packet, o, n)
                o += n
                if (lacing.size() == 255) flush(n == 255)
                if (n < 255) break
            }
        }
        if (lacing.size() > 0) flush(false)
        // The sound is copied page by page, numbered on from the new header pages.
        while (at < b.size) {
            val p = oggPage(b, at)
            if (p.serial != first.serial) throw AudioTagsException()
            out.write(oggBytes(p.flags, p.granule, p.serial, seq++, p.lacing, p.body))
            at = p.end
        }
        return out.toByteArray()
    }

}
