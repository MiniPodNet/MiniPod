package net.minipod.android.core

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.minipod.android.core.nostr.EventSigner
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.nostr.isValid
import net.minipod.android.core.nostr.nips.Nip19
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * minipod.net/c/… clip, /p/… person (?profile: their page, shared by anyone, not their own invite), /n/…#key voice note, /g/…#key group. For the private ones the
 * website only keeps a locked copy: the key is after the #, which is never sent anywhere. Each is
 * signed by whoever made it, and that's checked here, not only by the website. Mirrors iOS ShortLink.
 */
data class ShortLink(val kind: Kind, val code: String, val key: String? = null, val profile: Boolean = false) {
    enum class Kind(val letter: String) { Clip("c"), Person("p"), Note("n"), Group("g") }

    val isPrivate get() = kind == Kind.Note || kind == Kind.Group
    val url get() = "https://minipod.net/${kind.letter}/$code" + (if (profile) "?profile" else "") + (key?.let { "#$it" } ?: "")
    /** The key opens the note, so it never ends up in a log by printing the link. */
    override fun toString() = "ShortLink(${kind.letter}/$code)"

    companion object {
        private val WEB = Regex("^https://(?:www\\.)?minipod\\.net/([cpng])/([0-9A-Za-z]{11})/?(?:\\?[^#]*)?(?:#(.*))?$", RegexOption.IGNORE_CASE)
        private val APP = Regex("^minipod://([cpng])/([0-9A-Za-z]{11})(?:/([A-Za-z0-9_-]*))?/?(?:\\?[^#]*)?$", RegexOption.IGNORE_CASE)
        private val PROFILE = Regex("[?&]profile(?:[=&#]|$)")
        fun isProfile(text: String) = PROFILE.containsMatchIn(text)
        private val KEY = Regex("^[A-Za-z0-9_-]{22}$")

        /** https://minipod.net/n/<code>#<key>, or minipod://n/<code>/<key> from the page's "Open it" button. */
        fun parse(text: String): ShortLink? {
            val m = WEB.find(text.trim()) ?: APP.find(text.trim()) ?: return null
            val kind = Kind.entries.firstOrNull { it.letter == m.groupValues[1] } ?: return null
            val link = ShortLink(kind, m.groupValues[2], profile = kind == Kind.Person && isProfile(text.trim()))
            return if (link.isPrivate) link.copy(key = m.groupValues[3].take(22).takeIf(KEY::matches)) else link
        }
    }
}

object ShortLinks {
    sealed class Trouble(message: String) : Exception(message) {
        class Closed : Trouble("This link has ended. Ask for a new one.")
        class Broken : Trouble("This link is broken or incomplete. Ask for a new one.")
        class Offline : Trouble("Couldn't open the link. Check your connection and try again.")
    }

    private const val SITE = "https://minipod.net/api/links"
    /** Test builds only can point this at a server on the developer's Mac. */
    var server = SITE
    /** Where links already made are remembered. */
    var prefs: SharedPreferences? = null

    private val gson = Gson()
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    private val quick = http.newBuilder().callTimeout(2500, TimeUnit.MILLISECONDS).build()
    private val CODE = Regex("^[0-9A-Za-z]{11}$")
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    private suspend fun ask(path: String = "", method: String = "GET", body: Any? = null, client: OkHttpClient = http): Pair<Int, JsonObject> =
        withContext(Dispatchers.IO) {
            val sent = body?.let { gson.toJson(it).toRequestBody("application/json".toMediaType()) }
            val request = Request.Builder().url(server + path).method(method, sent).build()
            try {
                client.newCall(request).execute().use { r ->
                    val text = r.body?.string().orEmpty()
                    r.code to (runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: JsonObject())
                }
            } catch (e: java.io.IOException) { throw Trouble.Offline() }
        }

    private suspend fun read(code: String): JsonObject {
        val (status, found) = ask("/$code")
        return when (status) {
            200 -> found
            410 -> throw Trouble.Closed()
            404 -> throw Trouble.Broken()
            else -> throw Trouble.Offline()
        }
    }

    private suspend fun create(body: Any, client: OkHttpClient = http): String {
        val (status, made) = ask(method = "POST", body = body, client = client)
        return made.text("code")?.takeIf { (status == 200 || status == 201) && CODE.matches(it) } ?: throw Trouble.Offline()
    }

    private fun JsonObject.text(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    // ── Public ──

    /** Kept here once made; the long link when the website can't be asked. */
    private suspend fun link(kind: ShortLink.Kind, name: String, body: Any, long: String): String {
        val id = kind.letter + name
        prefs?.getString(id, null)?.let { return ShortLink(kind, it).url }
        val code = try { create(body, quick) } catch (e: Trouble) { return long }
        prefs?.let { p -> (if (p.all.size >= 300) p.edit().clear() else p.edit()).putString(id, code).apply() }
        return ShortLink(kind, code).url
    }

    suspend fun clip(id: String, author: String, kind: Int, relays: List<String>, long: String): String =
        link(ShortLink.Kind.Clip, id, mapOf("kind" to "c", "id" to id, "author" to author, "eventKind" to kind, "relays" to relays), long)

    suspend fun person(pubkey: String): String =
        link(ShortLink.Kind.Person, pubkey, mapOf("kind" to "p", "pubkey" to pubkey), "https://minipod.net/u/" + Nip19.encodeNpub(pubkey))

    /** For sharing someone else: it opens their page. Nobody is told they were invited, or that someone joined. */
    suspend fun profile(pubkey: String): String = person(pubkey) + "?profile"

    suspend fun openClip(code: String): String = openPublic(code, "c", "id")
    suspend fun openPerson(code: String): String = openPublic(code, "p", "pubkey")
    private suspend fun openPublic(code: String, kind: String, field: String): String {
        val found = read(code)
        return found.text(field)?.takeIf { found.text("kind") == kind && HEX64.matches(it) } ?: throw Trouble.Broken()
    }

    // ── Private ──

    private fun sha(text: String) = Nip19.bytesToHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
    private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun context(kind: String, pubkey: String) = "minipod-link:$kind:$pubkey".toByteArray(Charsets.UTF_8)
    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, context: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(context)
    }

    /**
     * Locks the contents with a new key, signs, and leaves the locked copy with the website. The second
     * value is the secret that ends the link; only this phone has it.
     */
    suspend fun make(invite: InviteLink, signer: EventSigner): Pair<ShortLink, String> {
        val kind = if (invite.group != null) ShortLink.Kind.Group else ShortLink.Kind.Note
        val key = random(16)
        val nonce = random(12)
        val body = base64(nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, context(kind.letter, signer.publicKeyHex)).doFinal(invite.bytes()))
        val off = Nip19.bytesToHex(random(32))
        val offHash = sha(off)
        val auth = signer.sign(UnsignedEvent(signer.publicKeyHex, System.currentTimeMillis() / 1000L, 27235,
            listOf(listOf("u", SITE), listOf("method", "POST"), listOf("payload", sha("${kind.letter}.$body.$offHash"))), ""))
        val code = create(mapOf("kind" to kind.letter, "body" to body, "off" to offHash, "auth" to auth))
        return ShortLink(kind, code, base64(key)) to off
    }

    /** What's inside and who really made it. */
    suspend fun open(link: ShortLink): InviteLink {
        val key = link.key ?: throw Trouble.Broken()
        return unlock(read(link.code), link.kind, key)
    }

    fun unlock(found: JsonObject, kind: ShortLink.Kind, key: String): InviteLink = try {
        val body = requireNotNull(found.text("body"))
        val off = requireNotNull(found.text("off"))
        val auth = gson.fromJson(found.getAsJsonObject("auth"), NostrEvent::class.java)
        require(found.text("kind") == kind.letter && auth.kind == 27235 && auth.isValid())
        fun tag(name: String) = auth.tags.filter { it.firstOrNull() == name }.singleOrNull()?.getOrNull(1)
        require(tag("u") == SITE && tag("payload") == sha("${kind.letter}.$body.$off"))
        val locked = Base64.getUrlDecoder().decode(body)
        val secret = Base64.getUrlDecoder().decode(key)
        require(secret.size == 16 && locked.size > 28)
        val contents = cipher(Cipher.DECRYPT_MODE, secret, locked.copyOf(12), context(kind.letter, auth.pubkey)).doFinal(locked, 12, locked.size - 12)
        val invite = requireNotNull(InviteLink.read(auth.pubkey, contents))
        require(if (kind == ShortLink.Kind.Group) invite.group != null else invite.note != null && invite.group == null)
        invite
    } catch (e: Exception) { throw Trouble.Broken() }

    /** Ends a link for good. True once the website has removed it (or no longer has it). */
    suspend fun close(code: String, off: String): Boolean =
        try { ask("/$code", "DELETE", mapOf("key" to off)).first in setOf(204, 404, 410) } catch (e: Trouble) { false }
}
