package net.minipod.android.di

import net.minipod.android.core.wallet.LegacyEcashRecovery
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.media3.exoplayer.ExoPlayer
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import net.minipod.android.core.audio.AudioPlayer
import net.minipod.android.core.audio.AudioPrefetcher
import net.minipod.android.core.audio.AudioRecorder
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.auth.KeystoreService
import net.minipod.android.core.blossom.BlobCache
import net.minipod.android.core.blossom.BlobResolver
import net.minipod.android.core.blossom.BlossomServerList
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.feed.FeedSource
import net.minipod.android.core.feed.GlobalArchive
import net.minipod.android.core.nostr.ContactListManager
import net.minipod.android.core.nostr.NWCManager
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.services.BlockList
import net.minipod.android.core.services.FeedDiskCache
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.MiniPicksListenHistory
import net.minipod.android.core.services.DraftStore
import net.minipod.android.core.services.ProfileService
import net.minipod.android.core.services.ReactionsService
import net.minipod.android.presentation.auth.AuthViewModel
import net.minipod.android.presentation.feed.FeedViewModel
import net.minipod.android.presentation.profile.ProfileViewModel
import net.minipod.android.presentation.recording.RecordingViewModel
import net.minipod.android.presentation.search.SearchViewModel
import net.minipod.android.presentation.settings.SettingsViewModel
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.dsl.module
import java.util.concurrent.TimeUnit

private val android.content.Context.dataStore: DataStore<Preferences> by preferencesDataStore("minipod_settings")

val appModule = module {

    // Network
    single<Gson> { GsonBuilder().create() }
    single<OkHttpClient> {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .apply {
                // Addresses show what the user listens to, so only debug builds log them.
                if (androidContext().applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                    addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
                }
            }
            .build()
    }
    single { RelayPool(get(), get()) }

    // Storage
    single<DataStore<Preferences>> { androidContext().dataStore }

    // Auth
    single { KeystoreService(androidContext()) }
    single { KeyManager(androidContext(), get(), get(), get()) }

    // Social graph (NIP-02 follow list).
    single {
        ContactListManager(
            relayPool = get(),
            keyManager = get(),
            prefs = androidContext().getSharedPreferences(
                "minipod_contacts",
                android.content.Context.MODE_PRIVATE
            )
        )
    }

    // The people who hear your Friends clips (kept with the follow lists, and cleared with them).
    single {
        net.minipod.android.core.nostr.FriendList(
            get(), get(), androidContext().getSharedPreferences("minipod_contacts", android.content.Context.MODE_PRIVATE)
        )
    }

    // NWC (NIP-47) wallet client.
    single {
        NWCManager(
            httpClient = get(),
            gson = get(),
            keystore = get(),
            legacyPrefs = androidContext().getSharedPreferences(
                "minipod_settings_v2",
                android.content.Context.MODE_PRIVATE
            )
        ).also { nwc ->
            // Each account keeps its own wallet: after a switch, use the new account's.
            val keystore: KeystoreService = get()
            get<KeyManager>().addAccountListener { _, new ->
                if (new.isNotEmpty()) nwc.setUri(keystore.load("minipod.nwcUri").orEmpty())
            }
        }
    }

    media3()
    // Blossom layer (BUD-03 server discovery + SHA-256 race+verify) — kept registered for
    // future use; not currently wired into the playback path.
    single { BlobCache(androidContext()) }
    single { BlossomServerList(relayPool = get()) }
    single { BlobResolver(httpClient = get(), cache = get(), serverList = get()) }
    single { BlossomUploader(gson = get()) }
    single { net.minipod.android.core.services.PrivateMessageService(get(), get(), get(), get(), androidContext().cacheDir) }
    single { net.minipod.android.core.services.MarmotService(androidContext(), get(), get()) }
    single { net.minipod.android.presentation.mp.PrivateChatStore(androidContext(), get(), get(), get(), get()) }

    single {
        val context = androidContext()
        AudioPlayer(exoPlayer = get(), prefetcher = get(), blobResolver = get()) {
            net.minipod.android.core.audio.PlaybackService.connect(context)
        }
    }
    single { net.minipod.android.core.audio.SessionPlayer(get(), get()) }
    // Small players for replies, previews and drafts, so the feed keeps its place.
    factory(org.koin.core.qualifier.named("aux")) {
        AudioPlayer(
            ExoPlayer.Builder(androidContext())
                .setAudioAttributes(
                    androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                        .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                    true
                )
                .setHandleAudioBecomingNoisy(true)
                .build()
        )
    }
    single { AudioRecorder() }

    // Reads eCash left by earlier versions so the user can export it (no wallet logic).
    single { LegacyEcashRecovery(keystore = get(), gson = get()) }

    // Services
    single { DraftStore(androidContext(), get(), get()) }
    single { GlobalArchive(androidContext(), gson = get()) }
    single { FeedService(get(), get()) }
    single { ReactionsService(get(), get()) }
    single {
        BlockList(
            androidContext().getSharedPreferences("minipod_block", android.content.Context.MODE_PRIVATE)
        )
    }
    single {
        MiniPicksListenHistory(
            prefs = androidContext().getSharedPreferences("minipod_minipicks_listened", android.content.Context.MODE_PRIVATE),
            gson = get()
        )
    }

    // Feed data layer — UI must talk to this, not to RelayPool / HTTP directly.
    single { FeedDiskCache(androidContext(), gson = get()) }
    single { net.minipod.android.core.auth.SessionCleaner(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), androidContext(), get()) }
    single { FeedSource(get(), get(), get(), get(), get(), get(), get()) }
    single {
        ProfileService(
            relayPool = get(),
            prefs = androidContext().getSharedPreferences("minipod_profiles", android.content.Context.MODE_PRIVATE),
            gson = get()
        )
    }

    // ViewModels
    viewModel { AuthViewModel(get(), get(), get()) }
    viewModel { ProfileViewModel(get(), get(), get(), get(), get(), get(), get()) }
    viewModel { FeedViewModel(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel { RecordingViewModel(get(), get(), get(), get(), get()) }
    viewModel {
        SearchViewModel(
            mainRelayPool = get(),
            audioPlayer = get(),
            okHttpClient = get(),
            gson = get(),
            profileCachePrefs = androidContext().getSharedPreferences(
                "minipod_profiles",
                android.content.Context.MODE_PRIVATE
            )
        )
    }
    viewModel {
        SettingsViewModel(
            relayPool = get(),
            prefs = androidContext().getSharedPreferences("minipod_settings_v2", android.content.Context.MODE_PRIVATE)
        )
    }
}

/** The audio player and its disk cache. */
// Media3's cache classes are marked unstable (they may change between versions); used knowingly.
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
private fun org.koin.core.module.Module.media3() {
    // Media3 disk cache for streamed audio. MUST be a process-wide singleton: SimpleCache
    // throws "Another SimpleCache instance uses the folder" if two instances ever open the
    // same directory — that crash is what broke the first caching attempt. Koin `single`
    // guarantees one instance per process.
    single<androidx.media3.datasource.cache.Cache> {
        androidx.media3.datasource.cache.SimpleCache(
            java.io.File(androidContext().cacheDir, "media3_audio_cache"),
            androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(256L * 1024 * 1024),
            androidx.media3.database.StandaloneDatabaseProvider(androidContext())
        )
    }
    // Read-through cache in front of HTTPS. FLAG_IGNORE_CACHE_ON_ERROR is the safety net
    // the first attempt lacked: any cache I/O problem falls back to plain streaming instead
    // of failing playback.
    single {
        val upstream = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(get())
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(
                androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or
                    androidx.media3.datasource.cache.CacheDataSource.FLAG_BLOCK_ON_CACHE
            )
    }
    single { AudioPrefetcher(cacheDataSourceFactory = get()) }

    // Audio — ExoPlayer with media-playback audio attributes so the OS grants audio focus
    // and the stream isn't ducked / silenced by other system events.
    //
    // LoadControl is tuned for short-form audio but not as aggressive as the first pass:
    //   - bufferForPlaybackMs   = 1500   (was 250 — that caused mid-clip stalls because
    //                                     ExoPlayer would start before having enough audio)
    //   - bufferForPlaybackAfterRebufferMs = 3000 (gives re-buffers room to actually re-buffer)
    //
    // We also explicitly assign an audio session id and attach a [LoudnessEnhancer] with
    // +8 dB gain. Many Nostr audio posts — especially the ones Flash and others upload as
    // video clips — are encoded at a low gain. Without the loudness enhancer they play at
    // the recording's original level, which is below the ExoPlayer 1.0 software-volume
    // ceiling and feels "quiet" to the user. The enhancer raises the floor.
    single {
        val context = androidContext()
        val attrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val player = ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            // Every stream reads through the shared disk cache: replays and prefetched
            // heads play instantly instead of re-downloading.
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                    // Files on the phone (drafts, verified copies) are read directly; everything else
                    // goes through the cache.
                    androidx.media3.datasource.DefaultDataSource.Factory(
                        context, get<androidx.media3.datasource.cache.CacheDataSource.Factory>()
                    )
                )
            )
            .setAudioAttributes(attrs, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
            .build()
            .apply {
                volume = 1f
                playWhenReady = false
            }

        // Attach LoudnessEnhancer to the player's audio session so every track played
        // through this ExoPlayer is boosted. Wrapped in runCatching because some emulators
        // / unusual audio HALs reject the attach; we'd rather lose the boost than crash.
        runCatching {
            val enhancer = android.media.audiofx.LoudnessEnhancer(player.audioSessionId)
            enhancer.setTargetGain(800) // milliBels → +8 dB
            enhancer.enabled = true
        }.onFailure {
            timber.log.Timber.w(it, "[AudioPlayer] LoudnessEnhancer attach failed — quiet clips will play un-boosted")
        }

        player
    }
}
