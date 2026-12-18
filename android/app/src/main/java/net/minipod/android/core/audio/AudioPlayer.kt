package net.minipod.android.core.audio

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.minipod.android.domain.models.AudioPost
import timber.log.Timber

data class PlaybackState(
    val isPlaying: Boolean = false,
    val currentUrl: String = "",
    val currentPostId: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isBuffering: Boolean = false,
    val playbackRate: Float = 1f,
    val isMuted: Boolean = false,
    val errorMessage: String? = null
) {
    val progress: Float
        get() = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f
}

/**
 * Audio playback orchestrator. Owns the [ExoPlayer] singleton and exposes a small surface
 * (play / seek / pause / queue) plus a [PlaybackState] StateFlow the UI mirrors.
 *
 * Streaming reads through the shared Media3 disk cache (wired in DI via CacheDataSource
 * with FLAG_IGNORE_CACHE_ON_ERROR, so cache problems degrade to plain streaming instead of
 * failing playback — the bug that sank the first caching attempt). [AudioPrefetcher] warms
 * the cache with the head of the next two feed posts so swipe-advance starts instantly.
 */
class AudioPlayer(
    private val exoPlayer: ExoPlayer,
    private val prefetcher: AudioPrefetcher? = null,
    private val blobResolver: net.minipod.android.core.blossom.BlobResolver? = null,
    /** Called whenever something is about to play (the feed's player turns on [PlaybackService]). */
    private val onPlay: () -> Unit = {}
) {

    // True while a feed clip plays. Search results, drafts and comment replies play as a
    // single track and must not advance the feed or mark feed posts as failed.
    var isFeedPlayback = false
        private set
    // Posts that already got one mirror retry, so a broken clip can't loop forever.
    private val mirrorTried = mutableSetOf<String>()
    private var mirrorJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var progressJob: Job? = null

    private val _findingNext = MutableStateFlow(false)
    /** Between two clips, while the next one is being looked for. */
    val findingNext: StateFlow<Boolean> = _findingNext
    private var findingJob: Job? = null

    fun setFindingNext(value: Boolean) {
        findingJob?.cancel()
        _findingNext.value = value
        if (value) findingJob = scope.launch { delay(FIND_NEXT_LIMIT_MS); _findingNext.value = false }
    }

    /** Next and Previous on the lock screen. */
    var onNextCommand: (() -> Unit)? = null
    var onPreviousCommand: (() -> Unit)? = null

    var onPlaybackEnded: (() -> Unit)? = null
    var onPlaybackFailed: ((String) -> Unit)? = null
    /** A feed clip turned out to be a video with no sound (its post id). */
    var onSilentClip: ((String) -> Unit)? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state

    // The feed clip in play, and the ones after it (warmed in the cache).
    private var feedPost: AudioPost? = null
    private var upcoming: List<AudioPost> = emptyList()

    /** Opens a friend's clip (by id) on this phone, downloading it first. Set by the main screen. */
    var friendAudio: (suspend (String) -> android.net.Uri)? = null
    private var friendJob: Job? = null

    private val rateSteps = listOf(1f, 1.25f, 1.5f, 2f)

    init {
        synchronized(live) { live.add(this) }
        exoPlayer.volume = 1f
        exoPlayer.playWhenReady = false

        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.value = _state.value.copy(isPlaying = isPlaying)
                if (isPlaying) { pauseOthers(this@AudioPlayer); startProgressTracking() } else stopProgressTracking()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _state.value = _state.value.copy(
                    isBuffering = playbackState == Player.STATE_BUFFERING,
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                )
                if (playbackState == Player.STATE_ENDED && isFeedPlayback) onPlaybackEnded?.invoke()
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                // A video with a picture but no sound track has nothing to hear: skip it.
                if (!isFeedPlayback || tracks.isEmpty) return
                val hasVideo = tracks.containsType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                val hasAudio = tracks.containsType(androidx.media3.common.C.TRACK_TYPE_AUDIO)
                if (hasVideo && !hasAudio) {
                    val id = _state.value.currentPostId
                    Timber.w("[AudioPlayer] %s", SILENT_VIDEO_MESSAGE)
                    if (id.isNotEmpty()) onSilentClip?.invoke(id)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val message = error.message ?: error.errorCodeName
                Timber.e(error, "[AudioPlayer] %s", message)
                _state.value = _state.value.copy(
                    isPlaying = false,
                    isBuffering = false,
                    errorMessage = message
                )
                stopProgressTracking()
                if (!isFeedPlayback) return
                if (tryMirror()) return
                onPlaybackFailed?.invoke(message)
            }
        })
    }

    /** Plays a feed clip from the start, and warms the cache with the [next] ones. */
    fun playFeed(post: AudioPost, next: List<AudioPost>) {
        feedPost = post
        upcoming = next
        isFeedPlayback = true
        mirrorTried.remove(post.id)
        playCurrent(post)
    }

    val isActive: Boolean get() = _state.value.let { it.isPlaying || it.isBuffering }

    fun togglePlayPause() {
        if (exoPlayer.playWhenReady && exoPlayer.playbackState != Player.STATE_ENDED && exoPlayer.playbackState != Player.STATE_IDLE) pause()
        else resume()
    }

    /** Plays a clip on its own (a draft, a preview, a reply), or pauses it if it's the one playing. */
    fun toggle(url: String, id: String) {
        if (_state.value.currentPostId == id && _state.value.currentUrl == url) { togglePlayPause(); return }
        isFeedPlayback = false
        playCurrent(AudioPost(id = id, pubkey = "", audioUrl = url))
    }

    /** Single-track entry kept for the comments modal. Same-URL toggle preserves the prior
     *  "swipe back doesn't restart" behavior. */
    fun play(url: String, postId: String) {
        val current = _state.value
        if (current.currentUrl == url) {
            if (exoPlayer.isPlaying) exoPlayer.playWhenReady = false
            else exoPlayer.playWhenReady = true
            return
        }
        // Play on its own: keep the feed queue so the feed can pick up where it was.
        isFeedPlayback = false
        playCurrent(AudioPost(id = postId, pubkey = "", audioUrl = url))
    }

    fun pause() { exoPlayer.playWhenReady = false }

    fun resume() {
        // A friend's clip that couldn't be fetched left nothing loaded: fetch it again.
        feedPost?.takeIf { it.isFriendsOnly && isFeedPlayback && it.id == _state.value.currentPostId && exoPlayer.mediaItemCount == 0 }?.let {
            if (friendJob?.isActive == true) exoPlayer.playWhenReady = true else playCurrent(it)
            return
        }
        pauseOthers(this)
        onPlay()
        exoPlayer.volume = if (_state.value.isMuted) 0f else 1f
        if (exoPlayer.playbackState == Player.STATE_IDLE && exoPlayer.mediaItemCount > 0) exoPlayer.prepare()
        // Replaying a finished clip: ExoPlayer stays parked in STATE_ENDED unless we seek
        // back to the start first — without this, play-after-finish is a dead button.
        if (exoPlayer.playbackState == Player.STATE_ENDED) exoPlayer.seekTo(0)
        exoPlayer.playWhenReady = true
    }

    /** Restart the current clip from the beginning (swipe-back with no previous card). */
    fun restartCurrent() {
        exoPlayer.seekTo(0)
        _state.value = _state.value.copy(positionMs = 0L)
        exoPlayer.playWhenReady = true
    }

    fun stop() {
        setFindingNext(false)
        friendJob?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        stopProgressTracking()
        _state.value = PlaybackState(playbackRate = _state.value.playbackRate)
    }

    fun seekTo(fraction: Float) {
        val dur = exoPlayer.duration
        if (dur <= 0L) return
        val pos = (fraction.coerceIn(0f, 1f) * dur).toLong()
        exoPlayer.seekTo(pos)
        _state.value = _state.value.copy(positionMs = pos)
    }

    fun cyclePlaybackRate() {
        val current = _state.value.playbackRate
        val idx = rateSteps.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }.let {
            if (it < 0) 0 else it
        }
        val next = rateSteps[(idx + 1) % rateSteps.size]
        exoPlayer.setPlaybackSpeed(next)
        _state.value = _state.value.copy(playbackRate = next)
    }

    fun setMuted(muted: Boolean) {
        exoPlayer.volume = if (muted) 0f else 1f
        _state.value = _state.value.copy(isMuted = muted)
    }

    fun release() {
        synchronized(live) { live.remove(this) }
        scope.coroutineContext[Job]?.cancel()
        stopProgressTracking()
        exoPlayer.release()
    }

    // ────────────────────────────────────────────────────────────────────────
    // Internals
    // ────────────────────────────────────────────────────────────────────────

    private fun playCurrent(post: AudioPost) {
        Timber.d("[AudioPlayer] play %s", post.id.take(8))
        _state.value = _state.value.copy(
            currentUrl = post.audioUrl,
            currentPostId = post.id,
            positionMs = 0L,
            durationMs = 0L,
            isBuffering = true,
            errorMessage = null
        )
        setFindingNext(false)
        pauseOthers(this)
        onPlay()
        friendJob?.cancel()
        if (post.isFriendsOnly) playFriendsClip(post) else {
            exoPlayer.setMediaItem(mediaItem(post, post.audioUrl))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
        prefetchUpcoming()
    }

    /** A friend's clip is fetched and unlocked on this phone first; its address is never streamed or looked up elsewhere. */
    private fun playFriendsClip(post: AudioPost) {
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        exoPlayer.playWhenReady = true
        _state.value = _state.value.copy(isBuffering = true)
        friendJob = scope.launch {
            val uri = try { friendAudio?.invoke(post.id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
            if (_state.value.currentPostId != post.id) return@launch
            if (uri == null) {
                _state.value = _state.value.copy(isBuffering = false, errorMessage = "Couldn't play this clip")
                onPlaybackFailed?.invoke("Couldn't play this clip")
                return@launch
            }
            exoPlayer.setMediaItem(mediaItem(post, uri.toString()))
            exoPlayer.prepare()
        }
    }

    private fun mediaItem(post: AudioPost, uri: String) = MediaItem.Builder().setUri(uri).setMediaMetadata(
        androidx.media3.common.MediaMetadata.Builder()
            .setTitle(post.title.ifBlank { "MiniPod Audio" })
            // Until the name has loaded this is the person's key, which means nothing on a lock screen.
            .setArtist(post.username.takeUnless { it.startsWith("npub1") }).build()
    ).build()

    /**
     * When a feed clip fails (often a dropped connection mid-clip), fetch a verified copy from
     * another Blossom mirror once and resume where it stopped. Returns false if there's
     * nothing to retry, so the caller skips to the next clip.
     */
    private fun tryMirror(): Boolean {
        val resolver = blobResolver ?: return false
        val post = feedPost?.takeIf { !it.isFriendsOnly } ?: return false
        if (post.id != _state.value.currentPostId || !mirrorTried.add(post.id)) return false
        val resumeAt = exoPlayer.currentPosition.coerceAtLeast(0L)
        mirrorJob?.cancel()
        setFindingNext(true)
        mirrorJob = scope.launch {
            val resolved = runCatching { resolver.resolve(post) }.getOrNull()
            if (_state.value.currentPostId != post.id) return@launch
            val uri = resolved?.uri?.toString()
            if (uri == null || (uri == post.audioUrl && resolved.fromCache.not() && resolved.sha256 == null)) {
                setFindingNext(false)
                onPlaybackFailed?.invoke("Couldn't play this clip")
                return@launch
            }
            _state.value = _state.value.copy(isBuffering = true, errorMessage = null)
            setFindingNext(false)
            exoPlayer.setMediaItem(mediaItem(post, uri))
            exoPlayer.prepare()
            if (resumeAt > 0) exoPlayer.seekTo(resumeAt)
            exoPlayer.playWhenReady = true
        }
        return true
    }

    /** Warm the cache with the head of the next two feed posts (lookahead window). */
    private fun prefetchUpcoming() {
        val next = if (isFeedPlayback) upcoming.take(2) else emptyList()
        prefetcher?.prefetch(next.filter { !it.isFriendsOnly }.map { it.audioUrl })
        next.firstOrNull()?.takeIf { it.isFriendsOnly }?.let { scope.launch { runCatching { friendAudio?.invoke(it.id) } } }
    }

    private fun startProgressTracking() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (true) {
                _state.value = _state.value.copy(
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                )
                delay(250)
            }
        }
    }

    private fun stopProgressTracking() {
        progressJob?.cancel()
        progressJob = null
    }

    companion object {
        // Every player in the app (the feed's and the small ones on profiles, replies and drafts),
        // so only one sound plays at a time.
        private val live: MutableSet<AudioPlayer> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

        /** Pauses every player except [keep] (null pauses them all). */
        fun pauseOthers(keep: AudioPlayer?) {
            synchronized(live) { live.filter { it !== keep } }.forEach { it.pause() }
        }

        /** True while a player other than [me] is playing or loading a clip. */
        fun othersActive(me: AudioPlayer): Boolean = synchronized(live) { live.any { it !== me && it.isActive } }

        /** How long playback may wait between two clips before Android may stop it. */
        const val FIND_NEXT_LIMIT_MS = 90_000L
        const val SILENT_VIDEO_MESSAGE = "This video has no sound"
    }
}
