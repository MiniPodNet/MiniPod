package net.minipod.android.core.feed

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.domain.models.AudioPost
import timber.log.Timber
import java.io.File

/**
 * Every Global audio post the app has seen, kept on disk for 14 days. Most audio on Nostr is
 * posted as ordinary notes, and a relay scan only reaches a short stretch of them, so a clip
 * found once may not be found again. Keeping it means Global never loses it. Mirrors the
 * archive in iOS FeedCache.
 */
class GlobalArchive(context: Context, private val gson: Gson) {
    private companion object {
        const val LIMIT = 600
        const val MAX_AGE_SECONDS = 14 * 24 * 3600L
        const val CURSOR_PREFIX = "cursor."
    }

    private val file = File(context.cacheDir, "global_archive.json")
    private val cursors = context.getSharedPreferences("minipod_audio_scan", Context.MODE_PRIVATE)
    private val type = object : TypeToken<List<AudioPost>>() {}.type
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var posts: MutableMap<String, AudioPost>? = null
    private var writeScheduled = false

    /** Adds top-level audio posts. Replies are left out, as in Global. */
    fun add(found: List<AudioPost>) {
        val topLevel = found.filter { it.replyToId == null }
        if (topLevel.isEmpty()) return
        synchronized(lock) {
            val current = loaded()
            topLevel.forEach { current[it.id] = it }
            posts = pruned(current.values)
            if (!writeScheduled) {
                writeScheduled = true
                scope.launch { delay(3_000); write() }
            }
        }
    }

    /** Loads from disk now, so a missing archive resets the scan cursors before a scan sets them. */
    fun prepare() { synchronized(lock) { loaded() } }

    /** The newest posts not newer than [until] (or the newest overall). */
    fun newest(until: Long?, limit: Int): List<AudioPost> = synchronized(lock) {
        loaded().values.filter { until == null || it.timestamp <= until }
            .sortedByDescending { it.timestamp }.take(limit)
    }

    /** People whose ordinary notes carried audio lately, most recent first. */
    fun noteAuthors(limit: Int): List<String> = synchronized(lock) {
        loaded().values.filter { it.nostrEvent?.kind == NostrKind.TEXT_NOTE }
            .sortedByDescending { it.timestamp }.map { it.pubkey }.distinct().take(limit)
    }

    fun cursor(host: String): Long = cursors.getLong(CURSOR_PREFIX + host, 0L)
    fun setCursor(host: String, at: Long) { cursors.edit().putLong(CURSOR_PREFIX + host, at).apply() }

    fun clear() {
        synchronized(lock) {
            posts = mutableMapOf()
            cursors.edit().clear().apply()
            file.delete()
        }
    }

    private fun loaded(): MutableMap<String, AudioPost> {
        posts?.let { return it }
        val list = runCatching { gson.fromJson<List<AudioPost>>(file.readText(), type) }.getOrNull()
        // No archive on disk (first run, or Android cleared the cache): the cursors would claim
        // audio was found that is no longer kept, so start over.
        if (list == null) cursors.edit().clear().apply()
        return pruned(list.orEmpty()).also { posts = it }
    }

    private fun pruned(all: Collection<AudioPost>): MutableMap<String, AudioPost> {
        val floor = System.currentTimeMillis() / 1000 - MAX_AGE_SECONDS
        return all.filter { it.timestamp >= floor }.sortedByDescending { it.timestamp }.take(LIMIT)
            .associateByTo(HashMap()) { it.id }
    }

    private fun write() {
        val snapshot = synchronized(lock) { writeScheduled = false; posts?.values?.toList() } ?: return
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(gson.toJson(snapshot))
            if (!tmp.renameTo(file)) file.writeText(gson.toJson(snapshot))
        }.onFailure { Timber.w(it, "[GlobalArchive] write failed") }
    }
}
