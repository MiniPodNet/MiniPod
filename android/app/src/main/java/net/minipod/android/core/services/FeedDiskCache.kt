package net.minipod.android.core.services

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minipod.android.presentation.feed.FeedFilter
import net.minipod.android.domain.models.AudioPost
import timber.log.Timber
import java.io.File

/**
 * Persists the most recent page of posts per feed query to disk, mirroring iOS `FeedCache`:
 * top [MAX_POSTS] posts as JSON, considered stale after [MAX_AGE_MS] (2 hours).
 *
 * Used as an offline / relay-outage fallback — when a fresh load fails or returns nothing,
 * the feed shows the last known posts instead of an error screen.
 *
 * MiniPicks is intentionally NOT cached (same as iOS): its contents depend on the local
 * listen history, so a stale cache would resurface clips the user has already heard.
 */
class FeedDiskCache(
    context: Context,
    private val gson: Gson
) {
    private companion object {
        const val DIR_NAME = "feed_cache"
        const val MAX_AGE_MS = 2 * 60 * 60 * 1000L
        const val MAX_POSTS = 50
    }

    private val dir = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
    private val listType = object : TypeToken<List<AudioPost>>() {}.type

    fun save(filter: FeedFilter, posts: List<AudioPost>) {
        val file = fileFor(filter) ?: return
        if (posts.isEmpty()) return
        runCatching {
            val json = gson.toJson(posts.take(MAX_POSTS))
            val tmp = File(dir, "${file.name}.tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(file)) file.writeText(json)
        }.onFailure { Timber.w(it, "[FeedDiskCache] save failed") }
    }

    /** Removes every cached feed, e.g. on sign-out. */
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    fun load(filter: FeedFilter): List<AudioPost> {
        val file = fileFor(filter) ?: return emptyList()
        if (!file.exists()) return emptyList()
        if (System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS) return emptyList()
        return runCatching {
            gson.fromJson<List<AudioPost>>(file.readText(), listType) ?: emptyList()
        }.getOrElse {
            Timber.w(it, "[FeedDiskCache] load failed")
            emptyList()
        }
    }

    private fun fileFor(filter: FeedFilter): File? {
        // MiniPicks is always read fresh from its curator.
        if (filter == FeedFilter.MiniPicks) return null
        return File(dir, "${filter.name.lowercase()}.json")
    }
}
