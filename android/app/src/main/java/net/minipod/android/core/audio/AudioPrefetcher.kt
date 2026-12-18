package net.minipod.android.core.audio

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import timber.log.Timber

/**
 * Warms the shared Media3 disk cache with the first chunk of upcoming feed posts, so
 * swiping to the next clip starts instantly instead of opening a cold HTTPS stream.
 *
 * Mirrors the iOS policy: only the *head* of each upcoming file is fetched
 * ([PREFETCH_BYTES]), never the whole thing — a full background download would steal
 * bandwidth from the track currently playing. The remainder streams (and lands in the
 * same cache) once the user actually reaches the post.
 */
// Media3's cache classes are marked unstable (they may change between versions); used knowingly.
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class AudioPrefetcher(
    private val cacheDataSourceFactory: CacheDataSource.Factory
) {
    private companion object {
        // 768 KB covers several seconds even of uncompressed WAV voice clips — enough to
        // start playback immediately while the rest streams.
        const val PREFETCH_BYTES = 768L * 1024
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = HashMap<String, Job>()

    /**
     * Ensure the head of each [urls] entry is cached. Prefetches already running for URLs
     * not in [urls] are cancelled — the lookahead window moved past them.
     */
    fun prefetch(urls: List<String>) {
        val wanted = urls.filter { it.startsWith("http", ignoreCase = true) }.distinct()
        synchronized(lock) {
            val keep = wanted.toSet()
            val iterator = jobs.entries.iterator()
            while (iterator.hasNext()) {
                val (url, job) = iterator.next()
                if (url !in keep) {
                    job.cancel()
                    iterator.remove()
                }
            }
            for (url in wanted) {
                if (jobs.containsKey(url)) continue
                jobs[url] = launchPrefetch(url)
            }
        }
    }

    private fun launchPrefetch(url: String): Job = scope.launch {
        val dataSpec = DataSpec.Builder()
            .setUri(url)
            .setPosition(0)
            .setLength(PREFETCH_BYTES)
            .build()
        // CacheWriter skips ranges that are already cached, so re-prefetching a warm URL
        // is a cheap no-op.
        val writer = CacheWriter(cacheDataSourceFactory.createDataSource(), dataSpec, null, null)
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) writer.cancel()
        }
        try {
            runInterruptible { writer.cache() }
            Timber.d("[AudioPrefetcher] warmed %s", url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Prefetch is best-effort: a range-request failure or dead mirror must never
            // surface anywhere — the player falls back to plain streaming.
            Timber.d("[AudioPrefetcher] prefetch failed for %s: %s", url, e.message)
        } finally {
            cancelHook?.dispose()
            synchronized(lock) { jobs.remove(url) }
        }
    }
}
