package net.minipod.android.core.audio

import android.content.SharedPreferences
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.PrivateSigner
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.UnsignedEvent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

// Talk sign-in (NIP-98) and Talk's memory. Mirrors the end of iOS TalkSession.swift.

/**
 * Proves who is talking with an event signed by the person's key (NIP-98, kind 27235). The bridge
 * checks it, so Talk's limits are per person. A proof names the address and works once, for a minute.
 */
object TalkAuth {
    suspend fun proof(url: String, method: String, signer: EventSigner, body: ByteArray? = null): String {
        val tags = mutableListOf(listOf("u", url), listOf("method", method))
        if (body != null) tags += listOf("payload", sha256Hex(body))
        val event = signer.sign(UnsignedEvent(signer.publicKeyHex, System.currentTimeMillis() / 1000, 27235, tags, ""))
        val json = JSONObject()
            .put("id", event.id).put("pubkey", event.pubkey).put("created_at", event.created_at)
            .put("kind", event.kind).put("tags", JSONArray(event.tags.map { JSONArray(it) }))
            .put("content", event.content).put("sig", event.sig)
        return Base64.encodeToString(json.toString().toByteArray(), Base64.NO_WRAP)
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** What Talk knows about the person: their own instructions and a short memory Gemini keeps up to date. */
data class TalkMemoryData(
    val instructions: String = "",
    val memory: String = "",
    val remember: Boolean = true,
    val updated: Long = 0
) {
    fun toJson(): String = JSONObject().put("instructions", instructions).put("memory", memory)
        .put("remember", remember).put("updated", updated).toString()

    companion object {
        fun fromJson(json: String): TalkMemoryData? = runCatching {
            val o = JSONObject(json)
            TalkMemoryData(o.optString("instructions"), o.optString("memory"), o.optBoolean("remember", true), o.optLong("updated"))
        }.getOrNull()
    }
}

/**
 * Kept on this phone and, encrypted to the person (NIP-44), on their relays as app data (NIP-78), so it
 * follows them to a new phone and only their key can read it. MiniPod's server keeps none of it.
 */
object TalkMemory {
    const val D_TAG = "minipod/talk"

    var data by mutableStateOf(TalkMemoryData()); private set
    var owner = ""; private set

    /** Memory updates outlive the Talk screen (they run after the conversation ends). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

    private fun key(pubkey: String) = "minipod.talk.memory.$pubkey"

    fun load(pubkey: String, prefs: SharedPreferences) {
        if (pubkey.isEmpty() || pubkey == owner) return
        owner = pubkey
        data = prefs.getString(key(pubkey), null)?.let { TalkMemoryData.fromJson(it) } ?: TalkMemoryData()
    }

    /** Drops what's in memory, when everything on this phone is deleted. */
    fun forget() { owner = ""; data = TalkMemoryData() }

    fun save(new: TalkMemoryData, signer: PrivateSigner?, pool: RelayPool, prefs: SharedPreferences) {
        if (owner.isEmpty()) return
        val saved = new.copy(updated = maxOf(System.currentTimeMillis() / 1000, data.updated + 1))
        data = saved
        val json = saved.toJson()
        prefs.edit().putString(key(owner), json).apply()
        if (signer == null || signer.publicKeyHex != owner) return
        scope.launch {
            runCatching {
                val content = signer.nip44Encrypt(json, signer.publicKeyHex)
                val event = signer.sign(UnsignedEvent(signer.publicKeyHex, saved.updated, 30078, listOf(listOf("d", D_TAG)), content))
                pool.publishConfirmed(event)
            }.getOrDefault(false).let { sent ->
                // Not on the relays yet: sent again at the next sync, so other phones forget too.
                prefs.edit().putBoolean(pendingKey(signer.publicKeyHex), !sent).apply()
            }
        }
    }

    private fun pendingKey(pubkey: String) = "minipod.talk.memory.pending.$pubkey"

    /** Picks up a newer copy saved on another phone. */
    suspend fun sync(signer: PrivateSigner?, pool: RelayPool, prefs: SharedPreferences) {
        if (signer == null || signer.publicKeyHex != owner) return
        val account = owner
        if (prefs.getBoolean(pendingKey(account), false)) { save(data, signer, pool, prefs); return }
        val events = pool.query(listOf(NostrFilter(authors = listOf(account), kinds = listOf(30078), limit = 1, d = listOf(D_TAG))), timeoutMs = 5_000)
        val latest = events.filter { it.pubkey == account }.maxByOrNull { it.created_at } ?: return
        val json = runCatching { signer.nip44Decrypt(latest.content, account) }.getOrNull() ?: return
        val remote = TalkMemoryData.fromJson(json) ?: return
        if (owner != account) return   // another account took over while waiting
        if (remote.updated <= data.updated) return
        data = remote
        prefs.edit().putString(key(account), remote.toJson()).apply()
    }

    /**
     * After a conversation: Gemini (through the bridge, which keeps nothing) rewrites the memory from
     * what was said. Skipped when the person turned remembering off.
     */
    fun learn(transcript: List<Map<String, String>>, bridge: String, signer: PrivateSigner, pool: RelayPool, prefs: SharedPreferences) {
        if (!data.remember || transcript.isEmpty() || signer.publicKeyHex != owner) return
        val url = TalkSession.memoryUrlOf(bridge) ?: return
        val base = data
        scope.launch {
            val body = JSONObject().put("memory", base.memory)
                .put("transcript", JSONArray(transcript.map { JSONObject(it) })).toString().toByteArray()
            val memory = runCatching {
                val auth = TalkAuth.proof(url, "POST", signer, body)
                withContext(Dispatchers.IO) {
                    val request = Request.Builder().url(url)
                        .header("Authorization", "Nostr $auth")
                        .post(body.toRequestBody("application/json".toMediaType())).build()
                    http.newCall(request).execute().use { r ->
                        if (r.code != 200) null else JSONObject(r.body?.string().orEmpty()).optString("memory", null as String?)
                    }
                }
            }.getOrNull() ?: return@launch
            if (owner != signer.publicKeyHex) return@launch   // never one account's memory into another's
            // Only onto the memory this was worked out from: if it was edited, forgotten or turned off
            // meanwhile, that wins and this answer is dropped.
            if (data.updated != base.updated || !data.remember || memory == base.memory) return@launch
            save(data.copy(memory = memory), signer, pool, prefs)
        }
    }
}
