package net.minipod.android.core.audio

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.minipod.android.MainActivity
import net.minipod.android.R
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Keeps the feed playing while another app is open or the screen is off, with play, pause, next and
 * previous on the lock screen. Runs only while something plays. Closing MiniPod stops it.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private val audioPlayer: AudioPlayer by inject()
    private val sessionPlayer: SessionPlayer by inject()
    private var mediaSession: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider(this).apply { setSmallIcon(R.drawable.ic_stat_minipod) }
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        mediaSession = MediaSession.Builder(this, sessionPlayer).setSessionActivity(open).build()

        // The player keeps the phone awake while it plays; this covers finding the next clip.
        val wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "minipod:next-clip")
        wakeLock.setReferenceCounted(false)
        scope.launch {
            try {
                audioPlayer.findingNext.collect { finding ->
                    if (finding) wakeLock.acquire(AudioPlayer.FIND_NEXT_LIMIT_MS) else wakeLock.release()
                }
            } finally { wakeLock.release() }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (startInForegroundRequired) {
            // Android refuses this when a clip starts with MiniPod already in the background. Media3
            // would crash then, so ask first, and pause if the answer is no.
            try {
                startForegroundService(Intent(this, PlaybackService::class.java))
            } catch (e: IllegalStateException) {
                Timber.w(e, "[PlaybackService] not allowed to play in the background")
                audioPlayer.pause()
                return
            }
        }
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    /** MiniPod was swiped away from the recent apps. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        audioPlayer.pause()
        disconnect()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        // Only the session: the player belongs to the app and is used again.
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        private var controller: ListenableFuture<MediaController>? = null

        /** Starts the service's session, once; from then on Media3 follows the player. Main thread. */
        fun connect(context: Context) {
            if (controller != null) return
            val app = context.applicationContext
            val future = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
                .setListener(object : MediaController.Listener {
                    override fun onDisconnected(controller: MediaController) { Companion.controller = null }
                })
                .buildAsync()
            controller = future
            future.addListener({
                if (runCatching { Futures.getDone(future) }.isFailure && controller === future) controller = null
            }, androidx.core.content.ContextCompat.getMainExecutor(app))   // app.mainExecutor is Android 9+
        }

        private fun disconnect() {
            controller?.let { MediaController.releaseFuture(it) }
            controller = null
        }
    }
}

/**
 * The player as the lock screen sees it: Next and Previous move through the feed, and the moment
 * between two clips counts as loading, so Android doesn't end playback there.
 */
@OptIn(UnstableApi::class)
class SessionPlayer(player: ExoPlayer, private val audioPlayer: AudioPlayer) : ForwardingSimpleBasePlayer(player) {

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch { audioPlayer.findingNext.collect { invalidateState() } }
    }

    override fun getState(): State {
        val state = super.getState()
        val builder = state.buildUpon()
        val commands = state.availableCommands.buildUpon()
        if (audioPlayer.isFeedPlayback) {
            commands.add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        } else {
            commands.remove(Player.COMMAND_SEEK_TO_NEXT).remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS).remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        builder.setAvailableCommands(commands.build())
        val stopped = state.playbackState == Player.STATE_ENDED || state.playbackState == Player.STATE_IDLE
        if (stopped && audioPlayer.findingNext.value && !state.timeline.isEmpty) {
            builder.setPlayerError(null).setPlaybackState(Player.STATE_BUFFERING)
        }
        return builder.build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> audioPlayer.onNextCommand?.invoke()
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> audioPlayer.onPreviousCommand?.invoke()
            else -> return if (mediaItemIndex == C.INDEX_UNSET) Futures.immediateVoidFuture() else super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        }
        return Futures.immediateVoidFuture()
    }
}
