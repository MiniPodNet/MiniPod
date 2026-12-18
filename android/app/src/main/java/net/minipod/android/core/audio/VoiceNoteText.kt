package net.minipod.android.core.audio

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import kotlin.coroutines.resume

/**
 * "Show text": turns a private voice note into words on this phone only (on-device speech
 * recognition), so a note can be read in a meeting. Nothing is sent anywhere. The words are kept on
 * this phone so they show again next time. Mirrors iOS VoiceNoteText.swift.
 */
object VoiceNoteText {
    private const val KEY = "minipod.noteText"
    var texts by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var working by mutableStateOf<Set<String>>(emptySet()); private set
    private lateinit var prefs: SharedPreferences

    class Failure(message: String) : Exception(message)

    fun init(prefs: SharedPreferences) {
        this.prefs = prefs
        texts = runCatching {
            val o = JSONObject(prefs.getString(KEY, null) ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
    }

    private fun save() {
        val o = JSONObject(); texts.entries.toList().takeLast(400).forEach { (k, v) -> o.put(k, v) }
        prefs.edit().putString(KEY, o.toString()).apply()
    }

    fun clear() { texts = emptyMap(); prefs.edit().remove(KEY).apply() }

    fun hide(id: String) { texts = texts - id; save() }

    suspend fun make(context: Context, id: String, file: File) {
        if (texts.containsKey(id) || id in working) return
        if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            throw Failure("This phone can't make text on the phone itself, so MiniPod won't send it anywhere else.")
        }
        working = working + id
        try {
            val (pcm, rate) = withContext(Dispatchers.Default) { decodeMono16(file) }
            val words = withContext(Dispatchers.Main) { recognize(context, pcm, rate) }.trim()
            if (words.isEmpty()) throw Failure("No words were found in this note.")
            texts = texts + (id to words)
            save()
        } finally {
            working = working - id
        }
    }

    /** The note's audio as 16-bit mono PCM, and its sample rate. */
    private fun decodeMono16(file: File): Pair<ByteArray, Int> {
        val extractor = MediaExtractor().apply { setDataSource(file.absolutePath) }
        val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val out = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                    else { codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (o >= 0) {
                val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                buf.position(info.offset); buf.limit(info.offset + info.size)
                val shorts = buf.asShortBuffer()
                val frame = ShortArray(channels)
                while (shorts.remaining() >= channels) {
                    shorts.get(frame)
                    val mono = frame.sumOf { it.toInt() } / channels
                    out.write(mono and 0xFF); out.write((mono shr 8) and 0xFF)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        codec.stop(); codec.release(); extractor.release()
        return out.toByteArray() to rate
    }

    @androidx.annotation.RequiresApi(33)
    private suspend fun recognize(context: Context, pcm: ByteArray, rate: Int): String = suspendCancellableCoroutine { cont ->
        val pipe = ParcelFileDescriptor.createPipe()
        Thread {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(pcm) } }
        }.start()
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        val parts = mutableListOf<String>()
        fun finish(error: String?) {
            if (!cont.isActive) return
            runCatching { recognizer.destroy() }
            runCatching { pipe[0].close() }
            if (error != null && parts.isEmpty()) cont.resumeWith(Result.failure(Failure(error))) else cont.resume(parts.joinToString(" "))
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onSegmentResults(segmentResults: Bundle) {
                segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { parts += it }
            }
            override fun onEndOfSegmentedSession() = finish(null)
            override fun onResults(results: Bundle) {
                results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { parts += it }
                finish(null)
            }
            override fun onError(error: Int) = finish(
                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                    "This phone can't make text for this language on the phone itself." else "The text couldn't be made."
            )
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
            .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        recognizer.startListening(intent)
        cont.invokeOnCancellation { runCatching { recognizer.destroy() } }
    }
}
