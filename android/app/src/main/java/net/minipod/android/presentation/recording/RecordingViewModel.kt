package net.minipod.android.presentation.recording

import android.content.Context
import android.content.ContentUris
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.audio.AudioRecorder
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.services.DraftStore
import net.minipod.android.domain.models.AudioPost
import java.io.File

enum class RecordingPhase { Idle, Recording, Preview, Metadata, Publishing, Done }

data class DeviceAudioFile(
    val uri: Uri,
    val title: String,
    val durationSeconds: Int,
    val mimeType: String?
)

data class RecordingUiState(
    val phase: RecordingPhase = RecordingPhase.Idle,
    val elapsedSeconds: Int = 0,
    val amplitudeBars: List<Float> = List(30) { 0.3f },
    val finalDurationSeconds: Int = 0,
    val errorMessage: String? = null,
    val uploadProgress: Float = 0f,
    val title: String = "",
    val description: String = "",
    val tags: List<String> = emptyList(),
    val recordedFile: File? = null,
    val showDeviceAudioPicker: Boolean = false,
    val isLoadingDeviceAudio: Boolean = false,
    val deviceAudioFiles: List<DeviceAudioFile> = emptyList()
)

class RecordingViewModel(
    private val audioRecorder: AudioRecorder,
    private val relayPool: RelayPool,
    private val keyManager: KeyManager,
    private val draftStore: DraftStore,
    private val blossomUploader: BlossomUploader
) : ViewModel() {

    private val _uiState = MutableStateFlow(RecordingUiState())
    val uiState: StateFlow<RecordingUiState> = _uiState

    init {
        audioRecorder.state.onEach { rs ->
            if (_uiState.value.phase == RecordingPhase.Recording) {
                _uiState.value = _uiState.value.copy(
                    elapsedSeconds = rs.durationSeconds,
                    amplitudeBars = rs.amplitudeBars
                )
            } else {
                _uiState.value = _uiState.value.copy(amplitudeBars = rs.amplitudeBars)
            }
        }.launchIn(viewModelScope)
    }

    fun startRecording(context: Context) {
        _uiState.value = _uiState.value.copy(errorMessage = null)
        val file = audioRecorder.startRecording(context)
        if (file != null) {
            _uiState.value = _uiState.value.copy(
                phase = RecordingPhase.Recording,
                elapsedSeconds = 0,
                recordedFile = file,
                finalDurationSeconds = 0
            )
        } else {
            _uiState.value = _uiState.value.copy(errorMessage = "Failed to start recording. Check microphone permission.")
        }
    }

    fun stopRecording() {
        // Read before stopping: stopping resets the recorder's clock, and the length with it.
        val duration = maxOf(audioRecorder.state.value.durationSeconds, _uiState.value.elapsedSeconds)
        val file = audioRecorder.stopRecording()
        _uiState.value = _uiState.value.copy(
            phase = RecordingPhase.Preview,
            finalDurationSeconds = duration,
            recordedFile = file ?: _uiState.value.recordedFile
        )
    }

    fun showDeviceAudioPicker(context: Context) {
        _uiState.value = _uiState.value.copy(
            showDeviceAudioPicker = true,
            isLoadingDeviceAudio = true,
            deviceAudioFiles = emptyList(),
            errorMessage = null
        )
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    loadDeviceAudioFiles(context)
                }
            }.onSuccess { audioFiles ->
                _uiState.value = _uiState.value.copy(
                    isLoadingDeviceAudio = false,
                    deviceAudioFiles = audioFiles
                )
            }.onFailure { error ->
                _uiState.value = _uiState.value.copy(
                    isLoadingDeviceAudio = false,
                    errorMessage = error.message ?: "Failed to load audio files."
                )
            }
        }
    }

    fun importAudioFromDevice(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(errorMessage = null)
            runCatching {
                withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val mimeType = resolver.getType(uri)
                    if (mimeType != null && !mimeType.startsWith("audio/")) {
                        throw IllegalArgumentException("Please choose an audio file.")
                    }

                    val extension = audioExtensionFor(context, uri, mimeType)
                    val outputFile = File(context.cacheDir, "uploaded_audio_${System.currentTimeMillis()}.$extension")
                    val input = resolver.openInputStream(uri)
                        ?: throw IllegalArgumentException("Could not open selected audio file.")

                    // Its tags (names, artwork, where and when it was made) are blanked: they'd be
                    // published with it. Files are capped at 100 MB, like on the other apps.
                    val bytes = input.use { source ->
                        val read = source.readNBytesCompat(100 * 1024 * 1024 + 1)
                        if (read.size > 100 * 1024 * 1024) throw IllegalArgumentException("That file is too big. The limit is 100 MB.")
                        read
                    }
                    outputFile.writeBytes(net.minipod.android.core.audio.AudioTags.strip(bytes))

                    outputFile to readDurationSeconds(context, uri)
                }
            }.onSuccess { (file, duration) ->
                _uiState.value.recordedFile?.delete()
                _uiState.value = _uiState.value.copy(
                    phase = RecordingPhase.Preview,
                    elapsedSeconds = duration,
                    finalDurationSeconds = duration,
                    recordedFile = file,
                    showDeviceAudioPicker = false,
                    errorMessage = null
                )
            }.onFailure { error ->
                _uiState.value = _uiState.value.copy(
                    errorMessage = error.message ?: "Failed to import audio."
                )
            }
        }
    }

    private fun loadDeviceAudioFiles(context: Context): List<DeviceAudioFile> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE
        )
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        return context.contentResolver.query(collection, projection, null, null, sortOrder)
            ?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val displayNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val titleColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val mimeTypeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)

                buildList {
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idColumn)
                        val displayName = cursor.getString(displayNameColumn)
                        val title = cursor.getString(titleColumn)
                        val durationMs = cursor.getLong(durationColumn)
                        val mimeType = cursor.getString(mimeTypeColumn)
                        val audioUri = ContentUris.withAppendedId(collection, id)
                        add(
                            DeviceAudioFile(
                                uri = audioUri,
                                title = title?.takeIf { it.isNotBlank() } ?: displayName ?: "Audio file",
                                durationSeconds = ((durationMs + 999L) / 1000L).toInt(),
                                mimeType = mimeType
                            )
                        )
                    }
                }
            }
            ?: emptyList()
    }

    fun updateTitle(value: String) {
        _uiState.value = _uiState.value.copy(title = value)
    }

    fun setTags(tags: List<String>) {
        _uiState.value = _uiState.value.copy(tags = tags)
    }

    /** [language] is what the clip is spoken in, as a two-letter code (NIP-32). */
    fun publishPost(replyTo: AudioPost? = null, language: String? = null) {
        if (_uiState.value.phase == RecordingPhase.Publishing) return
        val file = _uiState.value.recordedFile ?: run {
            _uiState.value = _uiState.value.copy(errorMessage = "No recording found to publish.")
            return
        }
        if (!keyManager.isLoggedIn.value) {
            _uiState.value = _uiState.value.copy(errorMessage = "Please sign in to publish.")
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(phase = RecordingPhase.Publishing, errorMessage = null, uploadProgress = 0f)
            try {
                val signer = keyManager.makeSigner().getOrElse { throw Exception("Please sign in to publish.") }

                val audioUrl = blossomUploader.upload(file, signer) { progress ->
                    _uiState.value = _uiState.value.copy(uploadProgress = progress)
                }

                val duration = _uiState.value.finalDurationSeconds
                val titleStr = _uiState.value.title.trim()
                val descStr = _uiState.value.description.trim()

                val eventTags: MutableList<List<String>>
                val kind: Int
                val content: String

                if (replyTo != null) {
                    // 31338 is in the addressable range (30000-39999): without a unique "d" tag
                    // every reply by the same person would replace the previous one on relays.
                    eventTags = mutableListOf(
                        listOf("d", java.util.UUID.randomUUID().toString()),
                        listOf("url", audioUrl),
                        listOf("duration", duration.coerceAtLeast(1).toString()),
                        listOf("e", replyTo.id),
                        listOf("p", replyTo.pubkey)
                    )
                    kind = NostrKind.VOICE_COMMENT
                    content = audioUrl
                } else {
                    eventTags = mutableListOf(
                        listOf("url", audioUrl),
                        listOf("duration", duration.coerceAtLeast(1).toString())
                    )
                    if (titleStr.isNotBlank()) eventTags.add(listOf("title", titleStr))
                    if (descStr.isNotBlank()) eventTags.add(listOf("summary", descStr))
                    // Hashtags chosen for the clip, plus any typed in the title.
                    (_uiState.value.tags + net.minipod.android.presentation.mp.MPHashtags.inText(titleStr))
                        .map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
                        .forEach { eventTags.add(listOf("t", it)) }
                    if (language != null) {
                        eventTags.add(listOf("L", "ISO-639-1"))
                        eventTags.add(listOf("l", language, "ISO-639-1"))
                    }
                    kind = NostrKind.AUDIO_POST
                    // NIP-A0: a voice clip's content is its audio link (the title is a tag). With
                    // the title here, other Nostr apps couldn't play the clip.
                    content = audioUrl
                }

                val unsigned = UnsignedEvent(
                    pubkey = signer.publicKeyHex,
                    created_at = System.currentTimeMillis() / 1000L,
                    kind = kind,
                    tags = eventTags,
                    content = content
                )
                val event = signer.sign(unsigned)
                // The recording is only cleared once a relay has accepted the post.
                if (!relayPool.publishConfirmed(event)) throw Exception("No relay accepted the post, so it wasn't published. Your recording is kept.")
                file.delete()
                _uiState.value = _uiState.value.copy(phase = RecordingPhase.Done)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    phase = if (replyTo != null) RecordingPhase.Preview else RecordingPhase.Metadata,
                    errorMessage = e.message ?: "Failed to publish post"
                )
            }
        }
    }

    fun saveDraft(onSaved: () -> Unit = {}, onError: (String) -> Unit = {}) {
        val state = _uiState.value
        val file = state.recordedFile ?: run {
            val message = "No recording found to save."
            _uiState.value = state.copy(errorMessage = message)
            onError(message)
            return
        }

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    draftStore.saveRecording(
                        recordingFile = file,
                        durationSeconds = state.finalDurationSeconds,
                        title = state.title,
                        description = state.description,
                        tags = state.tags
                    )
                }
            }.onSuccess {
                file.delete()
                _uiState.value = RecordingUiState()
                onSaved()
            }.onFailure { error ->
                val message = error.message ?: "Failed to save draft."
                _uiState.value = _uiState.value.copy(errorMessage = message)
                onError(message)
            }
        }
    }

    fun discard() {
        if (audioRecorder.state.value.isRecording) audioRecorder.cancelRecording()
        _uiState.value.recordedFile?.delete()
        _uiState.value = RecordingUiState()
    }

    private fun audioExtensionFor(context: Context, uri: Uri, mimeType: String?): String {
        val displayName = context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        val nameExtension = displayName
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.lowercase()
            ?.filter { it.isLetterOrDigit() }
            ?.takeIf { it.isNotBlank() }

        return nameExtension
            ?: mimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?: "m4a"
    }

    private fun readDurationSeconds(context: Context, uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?: 0L
            ((durationMs + 999L) / 1000L).toInt()
        } catch (_: Exception) {
            0
        } finally {
            retriever.release()
        }
    }

    override fun onCleared() {
        if (audioRecorder.state.value.isRecording) audioRecorder.cancelRecording()
    }
}

/** Reads up to [limit] bytes (InputStream.readNBytes needs Android 13). */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
