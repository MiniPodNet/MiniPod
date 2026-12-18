package net.minipod.android.core.nostr.nips

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.URLSafety
import net.minipod.android.core.nostr.textUpTo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Checks a "name@domain" address: it counts only when that domain says the name is this person. */
object Nip05 {
    private val known = ConcurrentHashMap<String, Boolean>()
    private val address = Regex("([a-z0-9._-]+)@((?:[a-z0-9-]+\\.)+[a-z0-9-]+)")

    suspend fun belongs(raw: String, pubkey: String, client: OkHttpClient): Boolean {
        val key = "$raw $pubkey"
        known[key]?.let { return it }
        // No answer (offline, say): not proven, and asked again next time.
        val answer = withContext(Dispatchers.IO) { runCatching { ask(raw, pubkey, client) }.getOrNull() } ?: return false
        known[key] = answer
        return answer
    }

    private fun ask(raw: String, pubkey: String, client: OkHttpClient): Boolean {
        val (name, domain) = address.matchEntire(raw.trim().lowercase())?.destructured ?: return false
        val url = URLSafety.publicHttps("https://$domain/.well-known/nostr.json?name=$name") ?: return false
        val quiet = client.newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(10, TimeUnit.SECONDS).build()
        quiet.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return false
            val names = JSONObject(response.body?.textUpTo() ?: return false).optJSONObject("names") ?: return false
            return names.keys().asSequence().any { it.lowercase() == name && names.optString(it).lowercase() == pubkey }
        }
    }
}
