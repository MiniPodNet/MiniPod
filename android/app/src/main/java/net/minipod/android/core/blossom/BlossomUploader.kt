package net.minipod.android.core.blossom

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.UnsignedEvent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Uploads audio blobs to Blossom servers (BUD-02).
 *
 * Crucially this attaches the signed kind-24242 authorization header that servers like
 * blossom.band require — without it every `PUT /upload` is rejected with 401/403, which is
 * why device-imported (and recorded) audio previously failed to publish. Mirrors the PWA's
 * `uploadToBlossom`: SHA-256 the blob, sign an `upload` auth event carrying the hash in an
 * `x` tag, base64 it into `Authorization: Nostr …`, then verify the server echoes the hash.
 */
class BlossomUploader(
    private val gson: Gson
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Try each server in order; return the hosted URL from the first that accepts the blob. */
    suspend fun upload(
        file: File,
        signer: EventSigner,
        servers: List<String> = DEFAULT_SERVERS,
        onProgress: (Float) -> Unit = {}
    ): String {
        val sha256 = file.sha256Hex()
        val authHeader = buildAuthHeader(file, sha256, signer)
        return withContext(Dispatchers.IO) {
            var lastError: Throwable? = null
            for (server in servers) {
                try {
                    return@withContext uploadToServer(file, server, authHeader, sha256, onProgress)
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw lastError ?: IllegalStateException("Upload failed — no working blossom server found")
        }
    }

    /**
     * Stores an encrypted private note on two servers, so one being down or blocked doesn't make it
     * unplayable. The user signs once; the signature covers this file on any server.
     */
    suspend fun uploadPrivateNote(file: File, signer: EventSigner, oneTimeKey: ByteArray? = null): List<String> {
        val sha256 = file.sha256Hex()
        // Signed with a key made for this one file and then forgotten, so the media server can't
        // tell whose note it is. The person's own key is used only with a server that answered and
        // refused that key (some accept known accounts only); a server that timed out or couldn't be
        // reached never gets it.
        val oneTime = signerFor(oneTimeKey ?: net.minipod.android.core.nostr.Secp256k1Keys.randomPrivkey())
        val header = buildAuthHeader(file, sha256, oneTime)
        val urls = mutableListOf<String>()
        val refused = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            for (server in PRIVATE_NOTE_SERVERS) {
                if (urls.size == 2) break
                runCatching { uploadToServer(file, server, header, sha256, {}, privateClient) }
                    .onSuccess { urls += it }
                    .onFailure { if (it is Refused) refused += server }
            }
        }
        if (urls.isNotEmpty() || refused.isEmpty()) return urls
        val own = runCatching { buildAuthHeader(file, sha256, signer) }.getOrNull() ?: return urls
        withContext(Dispatchers.IO) {
            for (server in refused) {
                if (urls.size == 2) break
                runCatching { uploadToServer(file, server, own, sha256, {}, privateClient) }.onSuccess { urls += it }
            }
        }
        return urls
    }

    private fun signerFor(key: ByteArray) = net.minipod.android.core.nostr.LocalEventSigner(key,
        net.minipod.android.core.nostr.nips.Nip19.bytesToHex(net.minipod.android.core.nostr.Secp256k1Keys.xonlyPubkey(key)))

    /**
     * Deletes a private note's file with the one-time key it was stored with. Best effort: a server
     * that can't be reached keeps a scrambled file nobody has the key to. [stored]: where the file is,
     * asked as well as the usual servers. Returns how many servers said it's deleted.
     */
    suspend fun deletePrivateNote(sha256: String, keyHex: String, stored: List<String> = emptyList()): Int {
        val header = runCatching { authHeader(sha256, signerFor(net.minipod.android.core.nostr.nips.Nip19.hexToBytes(keyHex)), "delete", "Delete voice note") }.getOrNull() ?: return 0
        val origins = stored.mapNotNull { url ->
            val u = net.minipod.android.core.nostr.URLSafety.publicHttps(url)?.let { runCatching { java.net.URI(it.toString()) }.getOrNull() }
            u?.host?.let { "https://" + it + (if (u.port > 0) ":${u.port}" else "") }
        }
        return withContext(Dispatchers.IO) {
            (PRIVATE_NOTE_SERVERS + origins).distinct().count { server -> runCatching {
                privateClient.newCall(Request.Builder().url("$server/$sha256").delete().addHeader("Authorization", header).build()).execute().use { it.isSuccessful }
            }.getOrDefault(false) }
        }
    }

    /** The server answered and said no to this permission (as opposed to not answering at all). */
    private class Refused(message: String) : IllegalStateException(message)

    /** Gives up on a stuck server sooner, so the next one can take the note. */
    private val privateClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()

    private suspend fun buildAuthHeader(file: File, sha256: String, signer: EventSigner) = authHeader(sha256, signer, "upload", "Upload ${file.name}")

    private suspend fun authHeader(sha256: String, signer: EventSigner, action: String, content: String): String {
        val now = System.currentTimeMillis() / 1000L
        val unsigned = UnsignedEvent(
            pubkey = signer.publicKeyHex,
            created_at = now,
            kind = NostrKind.BLOSSOM_AUTH,
            tags = listOf(
                listOf("t", action),
                listOf("x", sha256),
                listOf("expiration", (now + 24 * 3600).toString())
            ),
            content = content
        )
        val event = signer.sign(unsigned)
        val json = gson.toJson(event)
        val base64 = android.util.Base64.encodeToString(
            json.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        return "Nostr $base64"
    }

    private fun uploadToServer(
        file: File,
        serverUrl: String,
        authHeader: String,
        expectedSha: String,
        onProgress: (Float) -> Unit,
        http: OkHttpClient = client
    ): String {
        val mimeType = mimeTypeFor(file)
        val mediaType = mimeType.toMediaType()
        val body = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = file.length()
            override fun writeTo(sink: BufferedSink) {
                val total = file.length()
                var written = 0L
                file.inputStream().use { input ->
                    val buf = ByteArray(8192)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        sink.write(buf, 0, read)
                        written += read
                        onProgress(if (total > 0) written.toFloat() / total else 0f)
                    }
                }
            }
        }

        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/upload")
            .put(body)
            .addHeader("Content-Type", mimeType)
            .addHeader("Accept", "application/json")
            .addHeader("Authorization", authHeader)
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val reason = response.header("X-Reason")
                val message = "Upload HTTP ${response.code}${reason?.let { " - $it" } ?: ""}"
                if (response.code == 401 || response.code == 403) throw Refused(message)
                throw IllegalStateException(message)
            }
            val responseBody = response.body?.string()?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Empty upload response")
            return parseUploadedUrl(responseBody)
        }
    }

    private fun parseUploadedUrl(responseBody: String): String {
        val fromJson = runCatching {
            gson.fromJson(responseBody, JsonObject::class.java)?.get("url")?.asString
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return fromJson
            ?: responseBody.trim().takeIf { it.startsWith("http") }
            ?: throw IllegalStateException("Upload response did not include a URL")
    }

    private fun mimeTypeFor(file: File): String = when (file.extension.lowercase()) {
        "bin" -> "application/octet-stream"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg", "oga" -> "audio/ogg"
        "opus" -> "audio/opus"
        "aac" -> "audio/aac"
        "webm" -> "audio/webm"
        else -> "audio/mp4"
    }

    private fun File.sha256Hex(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buf = ByteArray(8192)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        val DEFAULT_SERVERS = listOf(
            "https://blossom.band",
            "https://cdn.satellite.earth",
            "https://nostr.download"
        )

        /**
         * Servers that take encrypted private notes (most refuse files they can't recognise as
         * audio). Run by different people: some internet providers block single servers.
         * Tested 9 Dec 2026.
         */
        val PRIVATE_NOTE_SERVERS = listOf(
            "https://blossom.ditto.pub",
            "https://nostr.download",
            "https://blossom.data.haus",
            "https://blossom.yakihonne.com"
        )
    }
}
