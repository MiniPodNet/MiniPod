package net.minipod.android.core.audio

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

data class RecordingState(
    val isRecording: Boolean = false,
    val durationSeconds: Int = 0,
    val amplitude: Float = 0f,
    val amplitudeBars: List<Float> = List(30) { 0.3f },
    val outputFile: File? = null
)

class AudioRecorder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recorder: MediaRecorder? = null
    private var timerJob: Job? = null
    private var amplitudeJob: Job? = null

    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state

    fun startRecording(context: Context): File? {
        if (_state.value.isRecording) return null
        val outputFile = File(context.cacheDir, "recording_${System.currentTimeMillis()}.m4a")
        recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context)
        else @Suppress("DEPRECATION") MediaRecorder()
        recorder?.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(44100)
            setAudioEncodingBitRate(128_000)
            setOutputFile(outputFile.absolutePath)
            try { prepare(); start() } catch (e: Exception) {
                Timber.e("Recording start failed: ${e.message}"); release(); recorder = null; return null
            }
        }
        _state.value = RecordingState(isRecording = true, outputFile = outputFile)
        // Count from the start time, so a busy main thread can't make the timer drift or skip.
        val startedAt = android.os.SystemClock.elapsedRealtime()
        timerJob = scope.launch {
            while (true) {
                delay(250)
                val seconds = ((android.os.SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()
                if (seconds != _state.value.durationSeconds) _state.value = _state.value.copy(durationSeconds = seconds)
            }
        }
        amplitudeJob = scope.launch {
            val bars = ArrayDeque<Float>(30).also { q -> repeat(30) { q.addLast(0.3f) } }
            while (_state.value.isRecording) {
                val a = runCatching { (recorder?.maxAmplitude ?: 0) / 32767f }.getOrDefault(0f)
                val clamped = a.coerceIn(0f, 1f)
                bars.removeFirst(); bars.addLast(clamped)
                _state.value = _state.value.copy(amplitude = clamped, amplitudeBars = bars.toList())
                delay(100)
            }
        }
        return outputFile
    }

    fun stopRecording(): File? {
        val file = _state.value.outputFile
        // Flip the flag and cancel pollers BEFORE releasing the recorder, so the
        // amplitude loop can't touch a released MediaRecorder (would throw and crash).
        _state.value = _state.value.copy(isRecording = false)
        timerJob?.cancel(); amplitudeJob?.cancel()
        val r = recorder
        recorder = null
        runCatching { r?.stop() }
        runCatching { r?.release() }
        _state.value = RecordingState(isRecording = false, outputFile = file)
        return file
    }

    fun cancelRecording() {
        val file = _state.value.outputFile
        _state.value = _state.value.copy(isRecording = false)
        timerJob?.cancel(); amplitudeJob?.cancel()
        val r = recorder
        recorder = null
        runCatching { r?.stop() }
        runCatching { r?.release() }
        file?.delete(); _state.value = RecordingState()
    }
}
