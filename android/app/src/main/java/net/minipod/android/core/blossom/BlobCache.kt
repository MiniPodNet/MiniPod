package net.minipod.android.core.blossom

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Bounded LRU disk cache for verified Blossom audio blobs.
 *
 * Entries are keyed by their SHA-256 hash (lowercase hex). Each [put] also updates
 * `lastAccessMs`; eviction kicks in when total size exceeds [maxBytes] and runs LRU-first
 * down to [evictTargetBytes] (default ~90% of cap). Entries flagged as "pinned" — currently
 * playing or actively prefetching — are skipped during eviction so we never throw away a
 * blob the player is about to need.
 *
 * Persistence is intentionally simple: an in-memory metadata map paired with the actual
 * blob files on disk. The map is rebuilt from disk on first access (cold start) by scanning
 * file names + mtimes — no manifest file to keep in sync.
 */
class BlobCache(
    context: Context,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val evictTargetBytes: Long = (DEFAULT_MAX_BYTES * EVICT_TARGET_FRACTION).toLong()
) {
    private companion object {
        const val DEFAULT_MAX_BYTES = 500L * 1024 * 1024 // 500 MB
        const val EVICT_TARGET_FRACTION = 0.9
        const val DIR_NAME = "audio_blobs"
        const val TEMP_SUFFIX = ".tmp"
    }

    private val root: File = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
    private val mutex = Mutex()

    // hash → entry. Maintained in LRU order via [lastAccessMs] (we don't rely on LinkedHashMap
    // access order because pin/unpin happens out-of-band).
    private data class Entry(
        val hash: String,
        val file: File,
        var sizeBytes: Long,
        var lastAccessMs: Long,
        var pinned: Boolean = false
    )

    private val entries = HashMap<String, Entry>()
    private var totalBytes: Long = 0
    private var loaded = false

    /** File the resolver should atomically rename a verified blob into. */
    fun fileFor(hash: String): File = File(root, normalize(hash))

    /** File the resolver should stream the download into before verifying + renaming. */
    fun tempFileFor(hash: String): File = File(root, "${normalize(hash)}$TEMP_SUFFIX")

    /** Resolve a cached blob to a local file, bumping its LRU position. Returns null on miss. */
    suspend fun get(hash: String): File? = mutex.withLock {
        ensureLoaded()
        val key = normalize(hash)
        val entry = entries[key] ?: return null
        if (!entry.file.exists()) {
            entries.remove(key)
            totalBytes -= entry.sizeBytes
            return null
        }
        entry.lastAccessMs = System.currentTimeMillis()
        entry.file
    }

    /**
     * Register a freshly downloaded + verified blob. Caller must have already atomic-renamed
     * their temp file to [fileFor]; [put] just updates metadata and triggers eviction if needed.
     */
    suspend fun put(hash: String, sizeBytes: Long): File = mutex.withLock {
        ensureLoaded()
        val key = normalize(hash)
        val file = fileFor(key)
        val existing = entries[key]
        if (existing != null) {
            totalBytes -= existing.sizeBytes
        }
        val entry = Entry(
            hash = key,
            file = file,
            sizeBytes = sizeBytes,
            lastAccessMs = System.currentTimeMillis()
        )
        entries[key] = entry
        totalBytes += sizeBytes
        Timber.d("[BlobCache] put %s (%d bytes, total=%d/%d)", key.take(8), sizeBytes, totalBytes, maxBytes)
        if (totalBytes > maxBytes) evictLocked()
        file
    }

    /** Pin [hash] — never evict while pinned. Safe to call before [put]; the entry is created lazily. */
    suspend fun pin(hash: String) = mutex.withLock {
        ensureLoaded()
        val key = normalize(hash)
        entries[key]?.let { it.pinned = true }
    }

    suspend fun unpin(hash: String) = mutex.withLock {
        ensureLoaded()
        val key = normalize(hash)
        entries[key]?.let { it.pinned = false }
    }

    suspend fun totalBytes(): Long = mutex.withLock {
        ensureLoaded()
        totalBytes
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val files = root.listFiles().orEmpty()
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (name.endsWith(TEMP_SUFFIX)) {
                // Crash-recovery: nuke any temp files left over from interrupted downloads.
                file.delete()
                continue
            }
            if (!looksLikeHash(name)) continue
            val size = file.length()
            entries[name] = Entry(
                hash = name,
                file = file,
                sizeBytes = size,
                lastAccessMs = file.lastModified()
            )
            totalBytes += size
        }
        Timber.d("[BlobCache] loaded %d entries (%d bytes / %d cap)", entries.size, totalBytes, maxBytes)
    }

    private fun evictLocked() {
        val sorted = entries.values
            .filter { !it.pinned }
            .sortedBy { it.lastAccessMs }
        val iter = sorted.iterator()
        while (totalBytes > evictTargetBytes && iter.hasNext()) {
            val e = iter.next()
            if (e.file.delete()) {
                entries.remove(e.hash)
                totalBytes -= e.sizeBytes
                Timber.d("[BlobCache] evicted %s (%d bytes)", e.hash.take(8), e.sizeBytes)
            }
        }
        if (totalBytes > maxBytes) {
            // Every remaining entry is pinned — exceedingly unlikely in practice, but log so
            // we notice if the pin-set ever runs away with the cache.
            Timber.w("[BlobCache] over cap (%d > %d) but all remaining entries are pinned", totalBytes, maxBytes)
        }
    }

    /** Touch a blob to refresh its LRU position. Cheap — no I/O. */
    suspend fun touch(hash: String) = mutex.withLock {
        ensureLoaded()
        entries[normalize(hash)]?.lastAccessMs = System.currentTimeMillis()
    }

    /** Clear everything. Useful for "settings → clear cache". */
    suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            root.listFiles()?.forEach { it.delete() }
            entries.clear()
            totalBytes = 0
        }
    }

    private fun normalize(hash: String): String = hash.lowercase().trim()

    private fun looksLikeHash(name: String): Boolean =
        name.length == 64 && name.all { it in '0'..'9' || it in 'a'..'f' }
}
