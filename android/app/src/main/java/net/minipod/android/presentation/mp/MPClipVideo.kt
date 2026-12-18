package net.minipod.android.presentation.mp

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material.icons.filled.Pause
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.URLSafety
import net.minipod.android.core.nostr.copyUpTo
import net.minipod.android.domain.models.AudioPost
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext

// Share as video: a short portrait video of a clip, with the cassette turning to the clip's sound,
// who it's from, and a "Get MiniPod" card at the end. Shared as a file, it plays inside any chat app
// (WhatsApp included) and in stories, where a link only shows a picture. Made on the phone: the
// clip's sound and the frames never go to a MiniPod server. Mirrors iOS ClipVideoMaker.swift.

/** Makes the video and shows how far along it is. */
object ClipVideoShare {
    /** 0..1 while a video is being made, null otherwise. */
    var progress by mutableStateOf<Float?>(null)
        private set
    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun share(context: Context, post: AudioPost, link: String, onError: () -> Unit) {
        if (progress != null) return
        progress = 0f
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        job = scope.launch {
            try {
                val file = withContext(Dispatchers.Default) {
                    ClipVideoMaker.make(app, post) { p -> main.post { if (job?.isActive == true) progress = p } }
                }
                val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
                val send = Intent(Intent.ACTION_SEND).setType("video/mp4")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_TEXT, "Listen on MiniPod: $link")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runCatching { context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            } catch (e: CancellationException) {
            } catch (e: Exception) {
                onError()
            } finally {
                progress = null
                job = null
            }
        }
    }

    fun cancel() {
        job?.cancel()
        progress = null
    }
}

/** "Making video 42%" with Cancel, shown above the tab bar while a video is being made. */
@Composable
fun MPClipVideoProgress(modifier: Modifier = Modifier) {
    val p = ClipVideoShare.progress ?: return
    val palette = LocalMPPalette.current
    Row(
        modifier.clip(CircleShape).background(palette.background).mpGlass(CircleShape, floating = true)
            .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = "Making video, ${(p * 100).toInt()} percent" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        LinearProgressIndicator({ p }, Modifier.width(70.dp).height(4.dp), color = palette.signal, trackColor = palette.rim)
        Text("Making video ${(p * 100).toInt()}%", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
        Box(Modifier.mpTap(label = "Cancel") { ClipVideoShare.cancel() }.padding(horizontal = 10.dp, vertical = 10.dp)) {
            Text("Cancel", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.signal)
        }
    }
}

object ClipVideoMaker {
    private const val W = 720
    private const val H = 1280
    private const val FPS = 24
    /** Seconds of "Get MiniPod" after the clip. */
    private const val END_SECONDS = 2.5
    // The card is laid out at phone size (points) and scaled up into the 720×1280 video, as in the app.
    private const val S = 1.8f
    private const val CARD_W = 360f
    private const val HEADER_H = 100f
    private const val DECK_W = CARD_W - 2 * 9 - 2 * 6
    private val ORIGIN_X = (W - CARD_W * S) / 2
    private const val ORIGIN_Y = 270f
    /** Where the turning cassette sits, inside the card. */
    private val cassette = RectF(ORIGIN_X + 15 * S, ORIGIN_Y + (9 + HEADER_H + 12) * S,
        ORIGIN_X + (15 + DECK_W) * S, ORIGIN_Y + (9 + HEADER_H + 12 + MP_CASSETTE_HEIGHT) * S)
    private const val ORANGE = 0xFFFF6B1A.toInt()

    class Failure(message: String) : Exception(message)

    suspend fun make(context: Context, post: AudioPost, onProgress: (Float) -> Unit): File {
        val dir = File(context.cacheDir, "clip-video")
        dir.deleteRecursively()
        dir.mkdirs()
        val audioFile = File(dir, "audio.bin")
        download(post.audioUrl, audioFile)
        coroutineContext.ensureActive()
        val sound = readSound(audioFile)
        audioFile.delete()
        onProgress(0.05f)
        val avatar = post.avatarUrl?.let { url -> runCatching { File(dir, "avatar.bin").also { download(url, it) } }.getOrNull() }
            ?.let { BitmapFactory.decodeFile(it.path) }
        val out = File(dir, fileName(post))
        writeVideo(post, avatar, sound, out) { onProgress(0.05f + it * 0.95f) }
        onProgress(1f)
        return out
    }

    // region Sound

    private class Sound(val format: MediaFormat, val samples: List<Pair<ByteArray, MediaCodec.BufferInfo>>, val durationUs: Long)

    private fun download(raw: String, to: File) {
        val url = URLSafety.publicHttps(raw) ?: throw Failure("No audio")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode !in 200..299) throw Failure("Download failed")
            conn.inputStream.use { input -> to.outputStream().use { input.copyUpTo(500L * 1024 * 1024, it) } }
        } finally {
            conn.disconnect()
        }
    }

    /** The clip's sound as AAC, up to 15 minutes: copied as is when it's AAC already, re-encoded otherwise. */
    private suspend fun readSound(file: File): Sound {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: throw Failure("No audio track")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val limitUs = 15 * 60 * 1_000_000L
        try {
            return if (mime == MediaFormat.MIMETYPE_AUDIO_AAC && format.containsKey("csd-0")) copyAac(extractor, format, limitUs)
            else transcode(extractor, format, mime, limitUs)
        } finally {
            extractor.release()
        }
    }

    private suspend fun copyAac(extractor: MediaExtractor, format: MediaFormat, limitUs: Long): Sound {
        val samples = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
        val buffer = ByteBuffer.allocate(256 * 1024)
        var last = 0L
        while (true) {
            coroutineContext.ensureActive()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val time = extractor.sampleTime
            if (time > limitUs) break
            val bytes = ByteArray(size)
            buffer.get(bytes, 0, size)
            buffer.clear()
            samples += bytes to MediaCodec.BufferInfo().apply { set(0, size, time, 0) }
            last = time
            extractor.advance()
        }
        if (samples.isEmpty()) throw Failure("No audio")
        return Sound(format, samples, last)
    }

    private suspend fun transcode(extractor: MediaExtractor, format: MediaFormat, mime: String, limitUs: Long): Sound {
        val decoder = MediaCodec.createDecoderByType(mime)
        decoder.configure(format, null, null, 0)
        decoder.start()
        var encoder: MediaCodec? = null
        var encoderFormat: MediaFormat? = null
        var sampleRate = 44_100
        var channels = 2
        var pcmFrames = 0L
        val samples = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
        val pending = java.util.ArrayDeque<ByteArray>()
        var decodeInDone = false
        var decodeOutDone = false
        var encodeInDone = false
        var encodeOutDone = false
        val info = MediaCodec.BufferInfo()
        try {
            while (!encodeOutDone) {
                coroutineContext.ensureActive()
                if (!decodeInDone) {
                    val i = decoder.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val buf = decoder.getInputBuffer(i)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0 || extractor.sampleTime > limitUs) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); decodeInDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance()
                        }
                    }
                }
                if (!decodeOutDone) {
                    val o = decoder.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = decoder.outputFormat
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                    } else if (o >= 0) {
                        if (info.size > 0) {
                            val buf = decoder.getOutputBuffer(o)!!
                            val bytes = ByteArray(info.size)
                            buf.position(info.offset); buf.get(bytes)
                            pending += bytes
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decodeOutDone = true
                        decoder.releaseOutputBuffer(o, false)
                    }
                }
                if (encoder == null && (pending.isNotEmpty() || decodeOutDone)) {
                    val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
                    f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    f.setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                    f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                    encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
                }
                val enc = encoder ?: continue
                if (!encodeInDone) {
                    val i = enc.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val buf = enc.getInputBuffer(i)!!
                        buf.clear()
                        val pts = pcmFrames * 1_000_000L / sampleRate
                        if (pending.isEmpty() && decodeOutDone) {
                            enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); encodeInDone = true
                        } else if (pending.isNotEmpty()) {
                            val chunk = pending.removeFirst()
                            val n = minOf(chunk.size, buf.remaining())
                            buf.put(chunk, 0, n)
                            if (n < chunk.size) pending.addFirst(chunk.copyOfRange(n, chunk.size))
                            enc.queueInputBuffer(i, 0, n, pts, 0)
                            pcmFrames += n / (2 * channels)
                        } else {
                            enc.queueInputBuffer(i, 0, 0, pts, 0)
                        }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    encoderFormat = enc.outputFormat
                } else if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val buf = enc.getOutputBuffer(o)!!
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset); buf.get(bytes)
                        samples += bytes to MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, 0) }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encodeOutDone = true
                    enc.releaseOutputBuffer(o, false)
                }
            }
        } finally {
            runCatching { decoder.stop() }; decoder.release()
            encoder?.let { runCatching { it.stop() }; it.release() }
        }
        val f = encoderFormat ?: throw Failure("Couldn't encode the sound")
        if (samples.isEmpty()) throw Failure("No audio")
        return Sound(f, samples, pcmFrames * 1_000_000L / sampleRate)
    }

    // endregion

    // region Frames

    private suspend fun writeVideo(post: AudioPost, avatar: Bitmap?, sound: Sound, out: File, onProgress: (Float) -> Unit) {
        val duration = (sound.durationUs / 1e6).coerceAtLeast(0.5)
        val total = ((duration + END_SECONDS) * FPS).toInt()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 650_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrack = -1
        var muxing = false

        // Everything that stays still is drawn and converted once; each frame only redraws the cassette.
        val card = cardPicture(post, avatar)
        val cardYuv = Yuv(card)
        val endYuv = Yuv(endPicture())
        val frame = Yuv(card)
        val deck = Bitmap.createBitmap(cassette.width().toInt(), cassette.height().toInt(), Bitmap.Config.ARGB_8888)
        val deckCanvas = Canvas(deck)
        val composeCanvas = androidx.compose.ui.graphics.Canvas(deckCanvas)
        val scale = S
        val clip = Path().apply { addRoundRect(RectF(0f, 0f, cassette.width(), cassette.height()), 15 * scale, 15 * scale, Path.Direction.CW) }
        val statusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFBDBDB8.toInt(); textSize = 11.5f * scale; letterSpacing = 0.1f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ORANGE }
        val seed = mpSeed(post.id)
        val length = duration.toInt()
        var angleL = 0.0
        var angleR = 40.0
        val dt = 1.0 / FPS

        val info = MediaCodec.BufferInfo()
        var index = 0
        var inputDone = false
        var outputDone = false
        encoder.start()
        try {
            while (!outputDone) {
                coroutineContext.ensureActive()
                if (!inputDone) {
                    val i = encoder.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val pts = index * 1_000_000L / FPS
                        if (index >= total) {
                            encoder.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            val t = index * dt
                            val source = if (t < duration) {
                                val progress = (t / duration).toFloat()
                                val (rL, rR) = mpReelRadii(progress)
                                angleL += 60 / rL * dt * 57.3
                                angleR += 60 / rR * dt * 57.3
                                deck.eraseColor(0)
                                deckCanvas.save()
                                deckCanvas.clipPath(clip)
                                mpDrawCassetteFrame(composeCanvas, cassette.width(), scale, seed, progress, angleL, angleR, Color(ORANGE))
                                // PLAYING • 00:12 / 01:00 under the dots, as on screen.
                                val text = "PLAYING • ${mpClock2(t.toInt())} / ${mpClock2(length)}"
                                val tw = statusPaint.measureText(text)
                                val dot = 7 * scale
                                val gap = 7 * scale
                                val x = (cassette.width() - (dot + gap + tw)) / 2
                                val baseline = cassette.height() - 26 * scale - statusPaint.descent()
                                deckCanvas.drawCircle(x + dot / 2, baseline - statusPaint.textSize * 0.36f, dot / 2, dotPaint)
                                deckCanvas.drawText(text, x + dot + gap, baseline, statusPaint)
                                deckCanvas.restore()
                                frame.copyFrom(cardYuv)
                                frame.paint(deck, cassette.left.toInt(), cassette.top.toInt(), card)
                                frame
                            } else endYuv
                            val image = encoder.getInputImage(i) ?: throw Failure("Encoder")
                            source.writeTo(image)
                            encoder.queueInputBuffer(i, 0, W * H * 3 / 2, pts, 0)
                            index++
                            if (index % 12 == 0) onProgress(index.toFloat() / total)
                        }
                    }
                }
                while (true) {
                    val o = encoder.dequeueOutputBuffer(info, if (inputDone) 10_000 else 0)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        videoTrack = muxer.addTrack(encoder.outputFormat)
                        val audioTrack = muxer.addTrack(sound.format)
                        muxer.start()
                        muxing = true
                        sound.samples.forEach { (bytes, bi) -> muxer.writeSampleData(audioTrack, ByteBuffer.wrap(bytes), bi) }
                        continue
                    }
                    if (o < 0) continue
                    val buf = encoder.getOutputBuffer(o)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && muxing) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        muxer.writeSampleData(videoTrack, buf, info)
                    }
                    encoder.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { outputDone = true; break }
                }
            }
        } finally {
            runCatching { encoder.stop() }; encoder.release()
            if (muxing) runCatching { muxer.stop() }
            muxer.release()
        }
        if (!muxing) throw Failure("Encoder")
    }

    /** A frame as YUV 4:2:0, so most of it can be copied rather than converted each time. */
    private class Yuv(bitmap: Bitmap) {
        val y = ByteArray(W * H)
        val u = ByteArray(W * H / 4)
        val v = ByteArray(W * H / 4)
        private val pixels = IntArray(W * H)

        init { paint(bitmap, 0, 0, null) }

        fun copyFrom(other: Yuv) {
            System.arraycopy(other.y, 0, y, 0, y.size)
            System.arraycopy(other.u, 0, u, 0, u.size)
            System.arraycopy(other.v, 0, v, 0, v.size)
        }

        /** Converts [bitmap] placed at (left, top); transparent pixels show [under] (the card). */
        fun paint(bitmap: Bitmap, left: Int, top: Int, under: Bitmap?) {
            val bw = bitmap.width
            val bh = bitmap.height
            bitmap.getPixels(pixels, 0, bw, 0, 0, bw, bh)
            if (under != null) {
                val back = IntArray(bw * bh)
                under.getPixels(back, 0, bw, left, top, bw, bh)
                for (k in 0 until bw * bh) pixels[k] = over(pixels[k], back[k])
            }
            for (r in 0 until bh) {
                val row = (top + r) * W + left
                for (c in 0 until bw) {
                    val p = pixels[r * bw + c]
                    val rr = (p shr 16) and 0xff; val gg = (p shr 8) and 0xff; val bb = p and 0xff
                    y[row + c] = (((66 * rr + 129 * gg + 25 * bb + 128) shr 8) + 16).toByte()
                    if (r % 2 == 0 && c % 2 == 0) {
                        val ci = ((top + r) / 2) * (W / 2) + (left + c) / 2
                        u[ci] = (((-38 * rr - 74 * gg + 112 * bb + 128) shr 8) + 128).toByte()
                        v[ci] = (((112 * rr - 94 * gg - 18 * bb + 128) shr 8) + 128).toByte()
                    }
                }
            }
        }

        private fun over(top: Int, back: Int): Int {
            val a = (top ushr 24) and 0xff
            if (a == 255) return top
            if (a == 0) return back
            fun mix(s: Int) = (((top shr s) and 0xff) * a + ((back shr s) and 0xff) * (255 - a)) / 255
            return (0xff shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }

        fun writeTo(image: android.media.Image) {
            val planes = image.planes
            put(planes[0], y, W, H)
            put(planes[1], u, W / 2, H / 2)
            put(planes[2], v, W / 2, H / 2)
        }

        private fun put(plane: android.media.Image.Plane, data: ByteArray, w: Int, h: Int) {
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            if (ps == 1) {
                for (r in 0 until h) { buf.position(r * rs); buf.put(data, r * w, w) }
            } else {
                for (r in 0 until h) {
                    val base = r * rs
                    for (c in 0 until w) buf.put(base + c * ps, data[r * w + c])
                }
            }
        }
    }

    private fun bold(size: Float, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun plain(size: Float, color: Int, weight: Int = Typeface.NORMAL) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color; typeface = Typeface.create(Typeface.DEFAULT, weight)
    }

    private fun background(canvas: Canvas) {
        val paint = Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, H.toFloat(), intArrayOf(0xFF1C130C.toInt(), 0xFF050505.toInt(), 0xFF000000.toInt()), null, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, W.toFloat(), H.toFloat(), paint)
    }

    /** The M mark: an orange tile with a dark M. */
    private fun logo(canvas: Canvas, left: Float, top: Float, size: Float) {
        val tile = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(left, top, left + size, top + size, 0xFFFFB04D.toInt(), 0xFFE8740C.toInt(), Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(left, top, left + size, top + size), size * 0.26f, size * 0.26f, tile)
        val m = bold(size * 0.56f, 0xFF1A0D00.toInt()).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = Paint.Align.CENTER }
        canvas.drawText("M", left + size / 2, top + size / 2 - (m.ascent() + m.descent()) / 2, m)
    }

    private fun centered(canvas: Canvas, text: String, cy: Float, paint: TextPaint, width: Float = 620f) {
        val shown = TextUtils.ellipsize(text, paint, width, TextUtils.TruncateAt.END).toString()
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(shown, W / 2f, cy - (paint.ascent() + paint.descent()) / 2, paint)
    }

    /**
     * Everything that stays still while the clip plays: the same cassette card as in the app
     * (header, cassette shell, keys and actions in the metal frame). The cassette is drawn on top
     * each frame. Mirrors iOS ClipVideoCard.
     */
    private fun cardPicture(post: AudioPost, avatar: Bitmap?): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        background(canvas)
        canvas.drawCircle(360f, 640f, 450f, Paint().apply {
            shader = RadialGradient(360f, 640f, 450f, intArrayOf(0x1FFF6B1A, 0x00FF6B1A), null, Shader.TileMode.CLAMP)
        })
        // MiniPod, top centre.
        val name = bold(40f, 0xFFFFFFFF.toInt())
        val nameWidth = name.measureText("MiniPod")
        val rowLeft = (W - (60f + 16f + nameWidth)) / 2
        logo(canvas, rowLeft, 150f - 30f, 60f)
        canvas.drawText("MiniPod", rowLeft + 76f, 150f - (name.ascent() + name.descent()) / 2, name)

        val p = MPPalette()
        canvas.save()
        canvas.translate(ORIGIN_X, ORIGIN_Y)
        canvas.scale(S, S)
        val cardH = 9 + HEADER_H + 6 + (MP_CASSETTE_HEIGHT + 12) + 6 + 93 + 9
        // The metal frame and shell.
        val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, CARD_W, cardH, intArrayOf(p.frameLight.toArgb(), p.frameMid.toArgb(), p.frameDark.toArgb(), p.frameMid.toArgb()),
                floatArrayOf(0f, 0.3f, 0.7f, 1f), Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(0f, 0f, CARD_W, cardH), 30f, 30f, frame)
        panel(canvas, RectF(3f, 3f, CARD_W - 3, cardH - 3), 27f, p.shellTop.toArgb(), p.shellBottom.toArgb(), 0x0FFFFFFF)

        // Header: who, Public, the title.
        val header = RectF(9f, 9f, CARD_W - 9, 9 + HEADER_H)
        panel(canvas, header, 18f, p.panelTop.toArgb(), p.panelBottom.toArgb(), p.rim.toArgb())
        val ax = header.left + 10 + 13; val ay = header.top + 8 + 13
        if (avatar != null) {
            val side = minOf(avatar.width, avatar.height)
            val square = Bitmap.createBitmap(avatar, (avatar.width - side) / 2, (avatar.height - side) / 2, side, side)
            val scaled = Bitmap.createScaledBitmap(square, 96, 96, true)
            canvas.save()
            canvas.clipPath(Path().apply { addCircle(ax, ay, 13f, Path.Direction.CW) })
            canvas.drawBitmap(scaled, null, RectF(ax - 13, ay - 13, ax + 13, ay + 13), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            canvas.restore()
        } else {
            canvas.drawCircle(ax, ay, 13f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3A3A3E.toInt() })
            val letter = bold(13f, 0xFFFFFFFF.toInt()).apply { textAlign = Paint.Align.CENTER }
            canvas.drawText(post.username.take(1).uppercase().ifEmpty { "M" }, ax, ay - (letter.ascent() + letter.descent()) / 2, letter)
        }
        // "Public" on the right.
        val pill = plain(12f, p.text.toArgb())
        val pillW = 9 + 11 + 4 + pill.measureText("Public") + 9
        val pillR = RectF(header.right - 10 - pillW, ay - 10, header.right - 10, ay + 10)
        canvas.drawRoundRect(pillR, 10f, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = p.rim.toArgb() })
        icon(canvas, androidx.compose.material.icons.Icons.Outlined.Public, pillR.left + 9 + 5.5f, ay, 11f, p.text.toArgb())
        canvas.drawText("Public", pillR.left + 9 + 11 + 4, ay - (pill.ascent() + pill.descent()) / 2, pill)
        val user = bold(14f, p.text.toArgb()).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        val userX = ax + 13 + 7
        val shownName = TextUtils.ellipsize(post.username.ifBlank { "On MiniPod" }, user, pillR.left - 8 - userX, TextUtils.TruncateAt.END).toString()
        canvas.drawText(shownName, userX, ay - (user.ascent() + user.descent()) / 2, user)
        val title = post.title.ifBlank { "A voice clip" }
        val titleW = (header.width() - 20).toInt()
        var size = 18.5f
        var layout: StaticLayout
        while (true) {
            layout = StaticLayout.Builder.obtain(title, 0, title.length, bold(size, p.hiText.toArgb()).apply { letterSpacing = -0.016f }, titleW)
                .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).build()
            if (layout.height <= 50 || size <= 15f) break
            size -= 0.5f
        }
        canvas.save()
        canvas.translate(header.left + 10, header.top + 8 + 26 + 5)
        layout.draw(canvas)
        canvas.restore()

        // The cassette's shell; the cassette itself is drawn here each frame.
        val shell = RectF(9f, header.bottom + 6, CARD_W - 9, header.bottom + 6 + MP_CASSETTE_HEIGHT + 12)
        panel(canvas, shell, 20f, p.shellBottom.toArgb(), p.shellTop.toArgb(), p.rim.toArgb())

        // Keys and actions.
        val keys = RectF(9f, shell.bottom + 6, CARD_W - 9, shell.bottom + 6 + 93)
        panel(canvas, keys, 16f, p.panelTop.toArgb(), p.panelBottom.toArgb(), p.rim.toArgb())
        val ky = keys.top + 7
        val inner = keys.width() - 20
        val speedW = 84f; val replyW = 108f; val playW = inner - speedW - replyW - 20
        val speed = RectF(keys.left + 10, ky, keys.left + 10 + speedW, ky + 38)
        val play = RectF(speed.right + 10, ky, speed.right + 10 + playW, ky + 38)
        val reply = RectF(play.right + 10, ky, play.right + 10 + replyW, ky + 38)
        listOf(speed to false, play to true, reply to false).forEach { (r, glow) -> key(canvas, r, glow, p) }
        val speedText = bold(15.5f, p.text.toArgb()).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText("1.0×", speed.centerX(), speed.centerY() - (speedText.ascent() + speedText.descent()) / 2, speedText)
        icon(canvas, androidx.compose.material.icons.Icons.Filled.Pause, play.centerX(), play.centerY(), 24f, p.signal.toArgb())
        val replyText = bold(16f, p.text.toArgb())
        val rw = 18 + 7 + replyText.measureText("Reply")
        icon(canvas, androidx.compose.material.icons.Icons.Outlined.MicNone, reply.centerX() - rw / 2 + 9, reply.centerY(), 18f, p.text.toArgb())
        canvas.drawText("Reply", reply.centerX() - rw / 2 + 25, reply.centerY() - (replyText.ascent() + replyText.descent()) / 2, replyText)
        val lineY = ky + 38 + 9
        canvas.drawRect(keys.left + 10, lineY, keys.right - 10, lineY + 1, Paint().apply { color = p.rim.toArgb() })
        val actions = listOf(MPIcons.like, MPIcons.reply, MPIcons.repost, MPIcons.zap, MPIcons.save, MPIcons.share)
        val each = inner / actions.size
        actions.forEachIndexed { i, v -> icon(canvas, v, keys.left + 10 + each * (i + 0.5f), lineY + 1 + 19, 19f, p.text.toArgb()) }
        canvas.restore()

        centered(canvas, "Listen on MiniPod", 1108f, bold(36f, ORANGE))
        centered(canvas, "minipod.net", 1152f, plain(30f, 0xFF9A9A95.toInt()))
        return bmp
    }

    /** A rounded panel with a top-to-bottom fill and a thin edge (in card points). */
    private fun panel(canvas: Canvas, r: RectF, radius: Float, top: Int, bottom: Int, edge: Int) {
        canvas.drawRoundRect(r, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, r.top, 0f, r.bottom, top, bottom, Shader.TileMode.CLAMP)
        })
        val half = 0.5f
        canvas.drawRoundRect(RectF(r.left + half, r.top + half, r.right - half, r.bottom - half), radius - half, radius - half,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = edge })
    }

    /** A raised key, as in the app; the play key glows. */
    private fun key(canvas: Canvas, r: RectF, glow: Boolean, p: MPPalette) {
        canvas.drawRoundRect(RectF(r.left, r.top + 4, r.right, r.bottom + 4), 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x73000000 })
        if (glow) canvas.drawRoundRect(r, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = p.signal.toArgb(); maskFilter = android.graphics.BlurMaskFilter(9f, android.graphics.BlurMaskFilter.Blur.OUTER); alpha = 115
        })
        canvas.drawRoundRect(r, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, r.top, 0f, r.bottom, p.keyTop.toArgb(), p.keyBottom.toArgb(), Shader.TileMode.CLAMP)
        })
        val w = if (glow) 2f else 1f
        canvas.drawRoundRect(RectF(r.left + w / 2, r.top + w / 2, r.right - w / 2, r.bottom - w / 2), 12f - w / 2, 12f - w / 2,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = w; color = if (glow) p.signal.toArgb() else p.rim.toArgb() })
    }

    /** Draws a Material icon centred on (cx, cy), [size] points across. */
    private fun icon(canvas: Canvas, vector: androidx.compose.ui.graphics.vector.ImageVector, cx: Float, cy: Float, size: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        canvas.save()
        canvas.translate(cx - size / 2, cy - size / 2)
        canvas.scale(size / vector.viewportWidth, size / vector.viewportHeight)
        fun draw(group: androidx.compose.ui.graphics.vector.VectorGroup) {
            for (node in group) when (node) {
                is androidx.compose.ui.graphics.vector.VectorGroup -> draw(node)
                is androidx.compose.ui.graphics.vector.VectorPath -> {
                    val path = androidx.compose.ui.graphics.vector.PathParser().addPathNodes(node.pathData).toPath().asAndroidPath()
                    path.fillType = if (node.pathFillType == androidx.compose.ui.graphics.PathFillType.EvenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
                    canvas.drawPath(path, paint)
                }
            }
        }
        draw(vector.root)
        canvas.restore()
    }

    /** The last seconds: how to get MiniPod. */
    private fun endPicture(): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        background(canvas)
        // Logo 170, then four lines with 26 between them, centred as one block.
        val lines = listOf(
            "Get MiniPod" to bold(72f, 0xFFFFFFFF.toInt()),
            "Voice clips and private voice chats" to plain(34f, 0xFFC9C9C4.toInt()),
            "Free on iPhone and Android" to plain(30f, 0xFF9A9A95.toInt()),
            "minipod.net" to bold(44f, ORANGE)
        )
        val heights = lines.map { (_, p) -> p.descent() - p.ascent() }
        val total = 170f + heights.sum() + 26f * lines.size + 20f
        var y = (H - total) / 2
        logo(canvas, (W - 170f) / 2, y, 170f)
        y += 170f
        lines.forEachIndexed { i, (text, paint) ->
            y += 26f + if (i == lines.lastIndex) 20f else 0f
            centered(canvas, text, y + heights[i] / 2, paint)
            y += heights[i]
        }
        return bmp
    }

    private fun fileName(post: AudioPost): String {
        val cleaned = post.title.filter { it.isLetterOrDigit() || it == ' ' }.trim()
        return (if (cleaned.isEmpty()) "MiniPod clip" else cleaned.take(40)) + ".mp4"
    }

    // endregion
}
