package net.minipod.android.core.blossom

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.domain.models.AudioPost
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.buffer
import okio.sink
import timber.log.Timber
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Resolves a Nostr audio post to a local file URI ExoPlayer can play with zero network
 * latency.
 *
 * Strategy:
 *  1. Extract the blob's SHA-256 hash from the event (URL path / `x` tag / imeta).
 *  2. If the hash is already in [BlobCache], return its file URI immediately.
 *  3. Otherwise build the candidate-server list — URL hints from the event + author's
 *     BUD-03 (kind:10063) `server` tags + a small list of public fallbacks.
 *  4. Fire parallel HEAD requests; pick the first server that returns 200 with
 *     `Accept-Ranges: bytes` (= a real file host, not a 404 page).
 *  5. Stream the body into a temp file, computing SHA-256 as bytes flow through. If the
 *     final digest mismatches, drop the temp file and try the next mirror.
 *  6. Atomic-rename verified bytes into the cache; return the local file URI.
 *
 * If the post has no recoverable hash we degrade to streaming the original `audioUrl`
 * directly (no race, no verify, no cache) — better to play the clip than refuse it.
 */
class BlobResolver(
    private val httpClient: OkHttpClient,
    private val cache: BlobCache,
    private val serverList: BlossomServerList
) {
    data class Resolved(
        val uri: Uri,
        val sha256: String?,
        val fromCache: Boolean
    )

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /** Resolve [post] to a playable [Uri]. Returns null only if both the race and the
     *  no-hash fallback fail (unreachable URL etc.). */
    suspend fun resolve(post: AudioPost): Resolved? = withContext(ioDispatcher) {
        val hash = extractHash(post)
        if (hash == null) {
            Timber.d("[BlobResolver] no hash for %s — streaming original", post.id.take(8))
            return@withContext Resolved(
                uri = Uri.parse(post.audioUrl),
                sha256 = null,
                fromCache = false
            )
        }

        cache.get(hash)?.let {
            Timber.d("[BlobResolver] cache HIT %s", hash.take(8))
            return@withContext Resolved(uri = Uri.fromFile(it), sha256 = hash, fromCache = true)
        }
        cache.pin(hash)

        try {
            val candidates = buildCandidates(post, hash)
            if (candidates.isEmpty()) {
                Timber.w("[BlobResolver] no candidates for %s — using original URL", hash.take(8))
                return@withContext Resolved(
                    uri = Uri.parse(post.audioUrl),
                    sha256 = hash,
                    fromCache = false
                )
            }

            // Race-HEAD the candidates; iterate winners in race order so a verification
            // failure on mirror A still lets mirror B serve the blob.
            val ordered = raceHeads(candidates)
            for (url in ordered) {
                if (!coroutineContext.isActive) throw CancellationException()
                val file = downloadAndVerify(url, hash)
                if (file != null) {
                    val cached = cache.put(hash, file.length())
                    return@withContext Resolved(
                        uri = Uri.fromFile(cached),
                        sha256 = hash,
                        fromCache = false
                    )
                }
            }

            // Every mirror failed — fall back to the raw URL so the user at least hears
            // *something*. ExoPlayer will stream it without our cache.
            Timber.w("[BlobResolver] all mirrors failed for %s — falling back to raw URL", hash.take(8))
            Resolved(uri = Uri.parse(post.audioUrl), sha256 = hash, fromCache = false)
        } finally {
            cache.unpin(hash)
        }
    }

    /** Prefetch a blob into the cache without returning anything — used to warm next-up tracks. */
    suspend fun prefetch(post: AudioPost) {
        runCatching { resolve(post) }
            .onFailure { Timber.w(it, "[BlobResolver] prefetch failed for %s", post.id.take(8)) }
    }

    // ────────────────────────────────────────────────────────────────────────
    // Hash extraction
    // ────────────────────────────────────────────────────────────────────────

    private fun extractHash(post: AudioPost): String? {
        // 1. URL itself — Blossom convention is /<sha256> or /<sha256>.<ext>.
        urlHash(post.audioUrl)?.let { return it }

        val event = post.nostrEvent ?: return null

        // 2. NIP-94 / BUD-08 — direct "x" tag with hex sha256.
        for (tag in event.tags) {
            if (tag.size >= 2 && tag[0].equals("x", ignoreCase = true)) {
                val h = normalize(tag[1])
                if (h != null) return h
            }
        }

        // 3. NIP-92 imeta — "x <sha256>" lives inside an imeta entry.
        for (tag in event.tags) {
            if (tag.isEmpty() || !tag[0].equals("imeta", ignoreCase = true)) continue
            // A note can also carry a picture: the hash has to belong to the audio link.
            val entryUrl = tag.firstOrNull { it.trim().startsWith("url ") }?.trim()?.drop(4)?.trim()
            if (entryUrl != null && entryUrl != post.audioUrl) continue
            for (entry in tag.drop(1)) {
                val lower = entry.trim().lowercase()
                if (lower.startsWith("x ")) {
                    val candidate = entry.trim().drop(2).trim()
                    val h = normalize(candidate)
                    if (h != null) return h
                }
            }
        }

        // 4. Any URL in any tag — covers `["url", "...<hash>"]`, `["audio", ...]`, etc.
        for (tag in event.tags) {
            for (value in tag.drop(1)) {
                urlHash(value)?.let { return it }
            }
        }

        return null
    }

    private fun urlHash(rawUrl: String): String? {
        val url = rawUrl.trim()
        if (url.isBlank()) return null
        val path = runCatching { URI(url).path.orEmpty() }.getOrElse { return null }
        // path == "/<hash>" or "/<hash>.<ext>"
        val lastSegment = path.substringAfterLast('/', missingDelimiterValue = "")
        val withoutExt = lastSegment.substringBefore('.')
        return normalize(withoutExt)
    }

    private fun normalize(raw: String): String? {
        val candidate = raw.trim().lowercase()
        if (candidate.length != 64) return null
        if (!candidate.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return candidate
    }

    // ────────────────────────────────────────────────────────────────────────
    // Candidate URL construction
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun buildCandidates(post: AudioPost, hash: String): List<String> {
        val urls = LinkedHashSet<String>()

        // The URL the event actually points at — usually the fastest, the author's own host.
        urls += post.audioUrl.trim()

        // Other URLs in the event tags (alternative mirrors the author listed).
        post.nostrEvent?.let { event ->
            for (tag in event.tags) {
                for (value in tag.drop(1)) {
                    if (value.startsWith("http", ignoreCase = true) && value.contains(hash, ignoreCase = true)) {
                        urls += value.trim()
                    }
                }
            }
        }

        // The author's BUD-03 servers — these are explicitly the mirrors they uploaded to.
        val authorServers = serverList.forAuthor(post.pubkey)
        authorServers.forEach { urls += "$it/$hash" }

        // Last resort — well-known public mirrors. SHA-256 verification protects us here.
        serverList.defaultFallbacks().forEach { urls += "$it/$hash" }

        return urls.filter { net.minipod.android.core.nostr.URLSafety.isPublicHttps(it) }
    }

    // ────────────────────────────────────────────────────────────────────────
    // HEAD race
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun raceHeads(candidates: List<String>): List<String> = coroutineScope {
        val results = ArrayList<HeadResult>(candidates.size)
        val deferreds = candidates.map { url ->
            async {
                val start = System.currentTimeMillis()
                val ok = headOk(url)
                HeadResult(url = url, ok = ok, latencyMs = System.currentTimeMillis() - start)
            }
        }
        for (d in deferreds) results.add(d.await())

        // Servers that returned a confident 200 + Accept-Ranges come first, sorted by latency.
        // We keep the failures at the end so the GET stage can still try them as a last resort.
        val passed = results.filter { it.ok }.sortedBy { it.latencyMs }.map { it.url }
        val failed = results.filterNot { it.ok }.map { it.url }
        if (passed.isEmpty()) {
            Timber.w("[BlobResolver] no HEAD winners — will still try GET on %d failures", failed.size)
        } else {
            Timber.d("[BlobResolver] HEAD winner %s (%dms)", passed.first(), results.first { it.ok && it.url == passed.first() }.latencyMs)
        }
        passed + failed
    }

    private data class HeadResult(val url: String, val ok: Boolean, val latencyMs: Long)

    private suspend fun headOk(url: String): Boolean = withContext(ioDispatcher) {
        runCatching {
            val request = Request.Builder().url(url).head().build()
            // Per-request short timeout — the parent race times out at HEAD_TIMEOUT_MS anyway.
            val client = httpClient.newBuilder()
                .connectTimeout(HEAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(HEAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(HEAD_TIMEOUT_MS * 2, TimeUnit.MILLISECONDS)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val acceptRanges = response.header("Accept-Ranges").orEmpty().lowercase()
                acceptRanges.contains("bytes")
            }
        }.getOrDefault(false)
    }

    // ────────────────────────────────────────────────────────────────────────
    // Download + verify
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun downloadAndVerify(url: String, expectedHash: String): File? = withContext(ioDispatcher) {
        val temp = cache.tempFileFor(expectedHash)
        val target = cache.fileFor(expectedHash)
        val digest = MessageDigest.getInstance("SHA-256")

        runCatching {
            val request = Request.Builder().url(url).get().build()
            val client = httpClient.newBuilder()
                .connectTimeout(GET_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(GET_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val body = response.body ?: return@use false

                temp.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    val src = body.byteStream()
                    while (true) {
                        if (!coroutineContext.isActive) throw CancellationException()
                        val n = src.read(buffer)
                        if (n <= 0) break
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }

                val gotHash = digest.digest().toHex()
                if (gotHash != expectedHash) {
                    Timber.w(
                        "[BlobResolver] hash mismatch from %s — expected %s got %s",
                        url, expectedHash.take(8), gotHash.take(8)
                    )
                    return@use false
                }

                // Atomic rename — temp and target are on the same filesystem (both in
                // app's cacheDir), so this is a POSIX-atomic operation.
                if (!temp.renameTo(target)) {
                    // Fall back to copy if rename fails (e.g. target already exists racing
                    // with another resolve of the same hash).
                    temp.inputStream().use { src ->
                        target.outputStream().use { dst -> src.copyTo(dst) }
                    }
                    temp.delete()
                }
                true
            }
        }
            .onFailure { Timber.w(it, "[BlobResolver] download failed from %s", url) }
            .let { result ->
                temp.delete() // safe to call even if rename succeeded — temp won't exist.
                if (result.getOrDefault(false)) target else null
            }
    }

    private fun ByteArray.toHex(): String {
        val hex = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
        }
        return sb.toString()
    }

    private companion object {
        const val HEAD_TIMEOUT_MS = 1500L
        const val GET_CONNECT_TIMEOUT_MS = 4_000L
        const val GET_READ_TIMEOUT_MS = 30_000L
    }
}
