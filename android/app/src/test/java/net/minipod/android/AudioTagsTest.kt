package net.minipod.android

import net.minipod.android.core.audio.AudioTags
import net.minipod.android.core.audio.AudioTagsException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioTagsTest {
    private fun bytes(vararg parts: Any): ByteArray = parts.fold(ByteArray(0)) { acc, p ->
        acc + when (p) { is String -> p.toByteArray(Charsets.ISO_8859_1); is ByteArray -> p; is Int -> byteArrayOf(p.toByte()); else -> error("?") }
    }
    private fun be(n: Int) = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    private fun le(n: Int) = byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte())
    private fun ByteArray.has(text: String) = String(this, Charsets.ISO_8859_1).contains(text)
    private val mp3Audio = ByteArray(400) { if (it % 100 == 0) 0xff.toByte() else if (it % 100 == 1) 0xfb.toByte() else 0x55 }

    @Test fun mp3TagsAtBothEndsAreCutOff() {
        val frame = bytes("TIT2", be(7), 0, 0, 0, "SECRET")
        val id3 = bytes("ID3", 3, 0, 0, 0, 0, 0, frame.size, frame)
        val v1 = bytes("TAG", "SECRET".padEnd(125, '\u0000'))
        assertArrayEquals(mp3Audio, AudioTags.strip(bytes(id3, mp3Audio, v1)))
    }

    @Test fun mp4TagBoxesBecomeEmptyFreeBoxesOfTheSameSize() {
        val ftyp = bytes(be(16), "ftypM4A ", be(0))
        val udta = bytes(be(8 + 6), "udta", "SECRET")
        val mvhd = bytes(be(20), "mvhd", be(0), "SECRETAB")
        val moov = bytes(be(8 + mvhd.size + udta.size), "moov", mvhd, udta)
        val mdat = bytes(be(12), "mdat", be(42))
        val xmp = bytes(be(14), "XMP_", "SECRET")
        val input = bytes(ftyp, moov, mdat, xmp)
        val out = AudioTags.strip(input)
        assertEquals(input.size, out.size)
        assertFalse(out.has("SECRET"))
        assertFalse(out.has("udta"))
        assertArrayEquals(mdat, out.copyOfRange(ftyp.size + moov.size, ftyp.size + moov.size + mdat.size))
    }

    @Test fun wavKeepsOnlyTheSound() {
        val fmt = bytes("fmt ", le(4), le(1))
        val data = bytes("data", le(4), le(7))
        val list = bytes("LIST", le(10), "INFOSECRET")
        val ixml = bytes("iXML", le(6), "SECRET")
        val body = bytes("WAVE", fmt, ixml, data, list)
        val input = bytes("RIFF", le(body.size), body)
        val out = AudioTags.strip(input)
        assertEquals(input.size, out.size)
        assertFalse(out.has("SECRET"))
        val at = 12 + fmt.size + ixml.size
        assertArrayEquals(data, out.copyOfRange(at, at + data.size))
    }

    @Test fun flacKeepsOnlyStreamInfo() {
        val info = bytes(0, 0, 0, 34, ByteArray(34) { 1 })
        val comment = bytes(0x84, 0, 0, 6, "SECRET")
        val frames = bytes(0xff, 0xf8, ByteArray(20) { 2 })
        val out = AudioTags.strip(bytes("fLaC", info, comment, frames))
        assertFalse(out.has("SECRET"))
        assertArrayEquals(frames, out.copyOfRange(out.size - frames.size, out.size))
    }

    @Test fun damagedOrUnknownFilesAreRefusedNotHung() {
        // An APE tag claiming a size of zero used to make the end-of-file loop spin forever.
        val zeroApe = bytes(mp3Audio, "APETAGEX", le(2000), le(0), le(0), le(0), ByteArray(8))
        assertThrows(AudioTagsException::class.java) { AudioTags.strip(zeroApe) }
        // Boxes nested far deeper than any real file.
        var deep = bytes(be(14), "udta", "SECRET")
        repeat(40) { deep = bytes(be(8 + deep.size), "moov", deep) }
        assertThrows(AudioTagsException::class.java) { AudioTags.strip(bytes(be(16), "ftypM4A ", be(0), deep)) }
        // A chunk that claims to run past the end.
        val body = bytes("WAVE", "LIST", le(0x7ffffff0), "SECRET")
        assertThrows(AudioTagsException::class.java) { AudioTags.strip(bytes("RIFF", le(body.size), body)) }
        assertThrows(AudioTagsException::class.java) { AudioTags.strip(ByteArray(300) { (it * 7).toByte() }) }
    }

    /** Runs the shared sample files when AUDIO_FIXTURES names their folder; writes out-kt-<name> next to them. */
    @Test fun paddingIsEmptiedInCaseItHidesText() {
        val ftyp = bytes(be(16), "ftypM4A ", be(0))
        val free = bytes(be(8 + 6), "free", "SECRET")
        val skip = bytes(be(8 + 6), "skip", "SECRET")
        val inner = bytes(be(8 + 6), "free", "SECRET")
        val moov = bytes(be(8 + inner.size), "moov", inner)
        val mdat = bytes(be(12), "mdat", be(42))
        val m4a = bytes(ftyp, free, skip, moov, mdat)
        val out = AudioTags.strip(m4a)
        assertEquals(m4a.size, out.size)
        assertFalse(out.has("SECRET"))
        val info = bytes(0, 0, 0, 34, ByteArray(34) { 1 })
        val padding = bytes(0x81, 0, 0, 6, "SECRET")
        assertFalse(AudioTags.strip(bytes("fLaC", info, padding, 0xff, 0xf8, ByteArray(20) { 2 })).has("SECRET"))
    }

    @Test fun sampleFiles() {
        val dir = System.getenv("AUDIO_FIXTURES")?.let { java.io.File(it) } ?: return
        for (f in dir.listFiles()!!.filter { it.name.startsWith("tagged") || it.name.startsWith("bad") || it.name.startsWith("unknown") }.sortedBy { it.name }) {
            val result = runCatching { AudioTags.strip(f.readBytes()) }
            result.getOrNull()?.let { java.io.File(dir, "out-kt-${f.name}").writeBytes(it) }
            println("${f.name.padEnd(20)} ${result.fold({ if (it.has("SECRET")) "ok SECRET LEFT" else "ok clean" }, { "refused: ${it.javaClass.simpleName}" })}")
        }
    }
}
