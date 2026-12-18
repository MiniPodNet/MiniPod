package net.minipod.android.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Talk (Gemini Live through the Talk bridge). The Talk tab streams the microphone to the Talk
 * bridge (talk-bridge/ in the iOS repo), which holds the Gemini API key and talks to Gemini Live.
 * Gemini's spoken answer comes back as 24 kHz audio, and both sides arrive as text too. Test
 * builds only, with the bridge on the developer's Mac. Mirrors iOS TalkSession.swift.
 *
 * Audio in: 16-bit little-endian PCM, 16 kHz, mono. Audio out: the same at 24 kHz.
 */
class TalkSession(private val prefs: android.content.SharedPreferences) {
    sealed class Phase {
        data object Idle : Phase()
        data object Connecting : Phase()
        data object Listening : Phase()
        data object Speaking : Phase()
        data class Failed(val message: String) : Phase()
    }

    var phase by mutableStateOf<Phase>(Phase.Idle); private set
    /** What the person said, as Gemini heard it (this turn). */
    var heard by mutableStateOf(""); private set
    /** What Gemini is saying (this turn). */
    var reply by mutableStateOf(""); private set
    var muted by mutableStateOf(false)
    /** Typing instead of talking: the microphone stays off. */
    var isTyped by mutableStateOf(false); private set
    /** Something was typed and the answer hasn't started yet. */
    var isThinking by mutableStateOf(false); private set
    private var firstMessage: String? = null
    /** What Ask may do in the app (find and play clips); gives the answer for Gemini. */
    var onTool: (suspend (String, JSONObject) -> JSONObject)? = null
    private val tools = mutableMapOf<String, Job>()

    val isActive get() = phase != Phase.Idle && phase !is Phase.Failed

    var bridgeUrl: String
        get() = prefs.getString(BRIDGE_KEY, null) ?: DEFAULT_BRIDGE
        set(value) { prefs.edit().putString(BRIDGE_KEY, value).apply() }

    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var socket: WebSocket? = null
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var micJob: Job? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var turnDone = false
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()

    // Keeps the mic quiet while the answer plays through the speaker, so Gemini doesn't hear itself.
    @Volatile private var playingUntil = 0L

    /** This conversation, turn by turn, for the memory update. Kept only until the conversation ends. */
    private val transcript = mutableListOf<Map<String, String>>()
    /** Called once when a conversation ends with what was said. */
    var onEnded: ((List<Map<String, String>>) -> Unit)? = null

    /**
     * @param auth the NIP-98 sign-in proof (base64), so the bridge knows whose minutes these are.
     * @param context the person's instructions and memory, sent before anything else.
     * @param typed the first message when typing; the microphone isn't used then.
     */
    fun start(auth: String?, context: Map<String, Any>, typed: String? = null) {
        if (isActive) return
        heard = ""; reply = ""
        transcript.clear()
        turnDone = false
        isTyped = typed != null
        firstMessage = typed
        isThinking = typed != null
        if (typed != null) heard = typed
        phase = Phase.Connecting
        // The proof goes in a header, not in the address, so it can't end up in a server log.
        val request = try {
            Request.Builder().url(bridgeUrl).apply { if (auth != null) header("Authorization", "Nostr $auth") }.build()
        } catch (e: Exception) {
            phase = Phase.Failed("The Talk bridge address isn't valid."); return
        }
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                main.launch { if (socket === webSocket) handle(text) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.launch {
                    if (socket !== webSocket || !isActive) return@launch
                    stopAudio(); socket = null
                    phase = Phase.Failed("Can't reach Talk right now. Check your connection and try again.")
                    finishConversation()
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.launch { if (socket === webSocket && isActive) { stopAudio(); socket = null; phase = Phase.Idle; finishConversation() } }
            }
        })
        // The context goes first (OkHttp queues it until the socket opens); then nothing more is sent
        // until Gemini says it's ready (setupComplete).
        socket?.send(JSONObject().put("minipod", JSONObject(context)).toString())
    }

    /** Hands the conversation to [onEnded] (for the memory) and forgets it here. */
    private fun finishConversation() {
        tools.values.forEach { it.cancel() }
        tools.clear()
        isThinking = false
        recordTurn()
        val said = transcript.toList()
        transcript.clear()
        if (said.isNotEmpty()) onEnded?.invoke(said)
    }

    private fun recordTurn() {
        val h = heard.trim(); val r = reply.trim()
        if (h.isNotEmpty() && transcript.lastOrNull() != mapOf("role" to "user", "text" to h)) transcript += mapOf("role" to "user", "text" to h)
        if (r.isNotEmpty() && transcript.lastOrNull()?.get("text") != r) transcript += mapOf("role" to "assistant", "text" to r)
    }

    fun stop() {
        if (micJob != null && !isTyped) send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)))
        stopAudio()
        socket?.close(1000, null)
        socket = null
        phase = Phase.Idle
        finishConversation()
    }

    /** "Type instead": a typed message instead of speech. */
    fun sendText(text: String) {
        val t = text.trim()
        if (t.isEmpty() || socket == null) return
        recordTurn()
        turnDone = false
        isThinking = true
        heard = t; reply = ""
        val turn = JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", t)))
        send(JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(turn)).put("turnComplete", true)))
    }

    private fun send(obj: JSONObject) { socket?.send(obj.toString()) }

    private fun handle(text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        json.optJSONObject("error")?.let { err ->
            stopAudio(); socket?.close(1000, null); socket = null
            phase = Phase.Failed(err.optString("message").ifBlank { "Gemini stopped the conversation." })
            finishConversation()
            return
        }
        if (json.has("setupComplete")) {
            if (startAudio()) {
                phase = Phase.Listening
                if (!isTyped) checkMicStarted(1)
                firstMessage?.let { first -> firstMessage = null; heard = ""; sendText(first) }
            } else {
                socket?.close(1000, null); socket = null
                phase = Phase.Failed(if (isTyped) "The sound couldn't start. Try again." else "The microphone couldn't start.")
                finishConversation()
            }
            return
        }
        json.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) calls.optJSONObject(i)?.let(::runTool)
            return
        }
        json.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            for (i in 0 until ids.length()) tools.remove(ids.optString(i))?.cancel()
            return
        }
        val content = json.optJSONObject("serverContent") ?: return
        if (turnDone && (content.has("inputTranscription") || content.has("modelTurn"))) {
            // A new turn starts: keep last turn's words for the memory, then clear them.
            recordTurn()
            turnDone = false; heard = ""; reply = ""
        }
        content.optJSONObject("inputTranscription")?.optString("text")?.let { heard += it }
        content.optJSONObject("outputTranscription")?.optString("text")?.let { reply += it; isThinking = false }
        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val b64 = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data") ?: continue
                if (b64.isEmpty()) continue
                play(Base64.decode(b64, Base64.DEFAULT))
                phase = Phase.Speaking
            }
        }
        if (content.optBoolean("interrupted")) {
            // The person spoke over the answer: drop what's still queued.
            track?.let { it.pause(); it.flush(); it.play() }
            playingUntil = 0
            phase = Phase.Listening
        }
        if (content.optBoolean("turnComplete")) {
            turnDone = true
            isThinking = false
            if (phase == Phase.Speaking) phase = Phase.Listening
        }
    }

    /** Gemini asked the app to do something; the answer goes back when it's ready. */
    private fun runTool(call: JSONObject) {
        val id = call.optString("id").ifEmpty { return }
        val name = call.optString("name").ifEmpty { return }
        val args = call.optJSONObject("args") ?: JSONObject()
        val asked = socket
        tools[id] = main.launch {
            val answer = runCatching { onTool?.invoke(name, args) }.getOrNull() ?: JSONObject().put("error", "Not available")
            if (socket !== asked || asked == null) return@launch
            tools.remove(id)
            val response = JSONObject().put("id", id).put("name", name).put("response", answer)
            send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(response))))
        }
    }

    /** Pieces of sound the mic has handed over since it (re)started. */
    @Volatile private var delivered = 0

    @SuppressLint("MissingPermission") // the Ask screen asks for the microphone first
    private fun startAudio(): Boolean = try {
        val outSize = maxOf(AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192)
        val out = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(outSize).setTransferMode(AudioTrack.MODE_STREAM).build()
        out.play()
        track = out
        // Typing: only the speaker, the microphone stays off.
        if (!isTyped) startMic()
        true
    } catch (e: Exception) {
        stopAudio(); false
    }

    @SuppressLint("MissingPermission")
    private fun startMic() {
        val inSize = maxOf(AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 4096)
        // VOICE_COMMUNICATION turns on the phone's echo cancellation, so Gemini doesn't hear itself.
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inSize)
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("mic") }
        if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
        rec.startRecording()
        record = rec
        delivered = 0
        micJob = CoroutineScope(Dispatchers.IO).launch {
            val buf = ByteArray(3200) // 100 ms
            while (isActive) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) { if (n < 0) delay(20); continue }
                delivered++
                if (System.currentTimeMillis() < playingUntil) continue // mic quiet while the answer plays
                val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                send(JSONObject().put("realtimeInput", JSONObject().put("audio",
                    JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=16000"))))
            }
        }
    }

    private fun stopMic() {
        micJob?.cancel(); micJob = null
        runCatching { record?.stop() }; record?.release(); record = null
        echo?.release(); echo = null
    }

    /**
     * Sometimes a phone's mic starts but hands over nothing (another app had it, or audio was being
     * rerouted), so Ask never hears you. If no sound arrives in the first 1.2 seconds, the mic is
     * started again, up to twice; then it says so instead of silently not listening.
     */
    private fun checkMicStarted(attempt: Int) {
        main.launch {
            delay(1_200)
            if (!this@TalkSession.isActive || record == null || delivered > 0) return@launch
            if (attempt <= 2) {
                stopMic()
                if (runCatching { startMic() }.isSuccess) { checkMicStarted(attempt + 1); return@launch }
            }
            stop()
            phase = Phase.Failed("The microphone didn't start. Tap to talk again.")
        }
    }

    private fun stopAudio() {
        stopMic()
        runCatching { track?.stop() }; track?.release(); track = null
        playingUntil = 0
    }

    /** 24 kHz 16-bit PCM from Gemini → the speaker (skipped while replies are muted). */
    private fun play(pcm: ByteArray) {
        val t = track ?: return
        if (muted || pcm.isEmpty()) return
        val ms = pcm.size / 2 * 1000L / 24_000
        val now = System.currentTimeMillis()
        // The room's echo dies down 400 ms after the answer ends.
        playingUntil = maxOf(playingUntil - 400, now) + ms + 400
        // One writer thread keeps the chunks in order.
        writer.execute { runCatching { t.write(pcm, 0, pcm.size) } }
    }

    fun release() { stop(); main.cancel(); writer.shutdown() }

    companion object {
        const val BRIDGE_KEY = "minipod.talk.bridgeURL"
        /** The MiniPod Talk bridge on Cloud Run (test builds can switch to the Mac at ws://10.0.2.2:8787). */
        const val DEFAULT_BRIDGE = "wss://minipod-talk-119382910365.us-central1.run.app"

        /** The bridge without any query: what the sign-in proof names. */
        fun originOf(bridge: String): String {
            val u = runCatching { java.net.URI(bridge) }.getOrNull() ?: return bridge
            return java.net.URI(u.scheme, u.authority, u.path.ifEmpty { "/" }, null, null).toString()
        }

        /** Where the app sends a finished conversation to update the memory. */
        fun memoryUrlOf(bridge: String): String? {
            val u = runCatching { java.net.URI(bridge) }.getOrNull() ?: return null
            return java.net.URI(if (u.scheme == "ws") "http" else "https", u.authority, "/memory", null, null).toString()
        }
    }
}
