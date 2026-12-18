package net.minipod.android

import net.minipod.android.core.audio.AudioTags
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AudioTagsTest {
    private fun bytes(vararg parts: Any): ByteArray = parts.fold(ByteArray(0)) { acc, p ->
        acc + when (p) { is String -> p.toByteArray(Charsets.ISO_8859_1); is ByteArray -> p; is Int -> byteArrayOf(p.toByte()); else -> error("?") }
    }
    private fun be(n: Int) = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    private fun le(n: Int) = byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte())
    private fun ByteArray.has(text: String) = String(this, Charsets.ISO_8859_1).contains(text)

    @Test fun mp3TagsAtBothEndsAreCutOff() {
        val audio = ByteArray(400) { 0x55 }
        val frame = bytes("TIT2", be(7), 0, 0, 0, "SECRET")
        val id3 = bytes("ID3", 3, 0, 0, 0, 0, 0, frame.size, frame)
        val v1 = bytes("TAG", "SECRET".padEnd(125, '\u0000'))
        assertArrayEquals(audio, AudioTags.strip(bytes(id3, audio, v1)))
    }

    @Test fun mp4TagBoxesBecomeEmptyFreeBoxesOfTheSameSize() {
        val ftyp = bytes(be(16), "ftypM4A ", be(0))
        val udta = bytes(be(8 + 6), "udta", "SECRET")
        val mvhd = bytes(be(12), "mvhd", be(1))
        val moov = bytes(be(8 + mvhd.size + udta.size), "moov", mvhd, udta)
        val mdat = bytes(be(12), "mdat", be(42))
        val input = bytes(ftyp, moov, mdat)
        val out = AudioTags.strip(input)
        assertEquals(input.size, out.size)
        assertFalse(out.has("SECRET"))
        assertFalse(out.has("udta"))
        assertArrayEquals(mdat, out.copyOfRange(out.size - mdat.size, out.size))
    }

    @Test fun wavInfoChunkBecomesJunk() {
        val fmt = bytes("fmt ", le(4), le(1))
        val data = bytes("data", le(4), le(7))
        val list = bytes("LIST", le(10), "INFOSECRET")
        val body = bytes("WAVE", fmt, data, list)
        val input = bytes("RIFF", le(body.size), body)
        val out = AudioTags.strip(input)
        assertEquals(input.size, out.size)
        assertFalse(out.has("SECRET"))
        assertArrayEquals(data, out.copyOfRange(12 + fmt.size, 12 + fmt.size + data.size))
    }

    @Test fun untaggedAudioIsLeftAlone() {
        val audio = ByteArray(300) { (it * 7).toByte() }
        assertArrayEquals(audio, AudioTags.strip(audio))
    }
}
