package net.minipod.android.core

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.nostr.nips.Nip19
import java.security.SecureRandom
import java.util.UUID

/**
 * Invite links: https://minipod.net/i/<npub>#<secret>. The format is in docs/invites.md and is the
 * same on iPhone and the web. Everything private is after the #, which never reaches a server.
 */
data class InviteLink(
    /** Who made it (hex). */
    val from: String,
    /** 8 random bytes as hex: answers name it. */
    val id: String,
    val group: Group? = null,
    val note: Note? = null
) {
    data class Group(val id: String, val name: String)
    data class Note(val sha256: String, val keyHex: String, val nonceHex: String, val duration: Int, val origin: String)

    val url: String get() = "https://minipod.net/i/${Nip19.encodeNpub(from)}#$secret"

    /** What the link says, in the message it goes in. */
    val message: String get() = when {
        group != null -> "Join my group “${group.name}” on MiniPod: $url"
        note != null -> "I sent you a voice note on MiniPod. Tap to listen: $url"
        else -> "Talk with me on MiniPod: $url"
    }

    val secret: String get() {
        val out = java.io.ByteArrayOutputStream()
        out.write(1)
        out.write(Nip19.hexToBytes(id))
        out.write((if (group != null) 1 else 0) or (if (note != null) 2 else 0))
        if (group != null) {
            out.write(Nip19.hexToBytes(group.id.replace("-", "")))
            val name = shortText(group.name, 60)
            out.write(name.size); out.write(name)
        }
        if (note != null) {
            out.write(Nip19.hexToBytes(note.sha256)); out.write(Nip19.hexToBytes(note.keyHex)); out.write(Nip19.hexToBytes(note.nonceHex))
            val d = note.duration.coerceIn(0, 65535)
            out.write(d shr 8); out.write(d and 255)
            val origin = shortText(note.origin, 120)
            out.write(origin.size); out.write(origin)
        }
        return Base64.encodeToString(out.toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    companion object {
        const val INVITE_TAG = "minipod-invite"
        const val JOIN_TAG = "minipod-join"
        /** How long a link keeps working for the person who made it. */
        const val DAYS = 7

        /** UTF-8, cut on a whole character so it fits. */
        private fun shortText(text: String, max: Int): ByteArray {
            var t = text
            while (t.toByteArray(Charsets.UTF_8).size > max) t = t.substring(0, t.offsetByCodePoints(t.length, -1))
            return t.toByteArray(Charsets.UTF_8)
        }

        /** Reads a minipod.net/i/… link (or minipod://i/…). Null if it isn't one or is broken. */
        fun parse(link: String): InviteLink? = runCatching { parse(Uri.parse(link.trim())) }.getOrNull()

        fun parse(uri: Uri): InviteLink? = runCatching {
            val host = uri.host?.lowercase() ?: return null
            val path = uri.pathSegments.filter { it.isNotEmpty() }
            val parts = when {
                uri.scheme?.lowercase() == "minipod" -> listOf(host) + path
                host == "minipod.net" || host == "www.minipod.net" -> path
                else -> return null
            }
            if (parts.size != 2 || parts[0] != "i") return null
            val (hrp, key) = Nip19.decode(parts[1])
            if (hrp != "npub" || key.size != 32) return null
            val fragment = uri.encodedFragment?.takeIf { it.isNotEmpty() } ?: return null
            val b = Base64.decode(fragment, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            var at = 0
            fun take(n: Int): ByteArray { require(at + n <= b.size); return b.copyOfRange(at, at + n).also { at += n } }
            if (take(1)[0].toInt() != 1) return null
            val id = Nip19.bytesToHex(take(8))
            val flags = take(1)[0].toInt()
            var group: Group? = null
            var note: Note? = null
            if (flags and 1 != 0) {
                val h = Nip19.bytesToHex(take(16))
                val uuid = "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
                val name = String(take(take(1)[0].toInt() and 255), Charsets.UTF_8).trim()
                group = Group(uuid, name.ifEmpty { "Group" })
            }
            if (flags and 2 != 0) {
                val sha = Nip19.bytesToHex(take(32)); val k = Nip19.bytesToHex(take(32)); val nonce = Nip19.bytesToHex(take(12))
                val d = take(2)
                val origin = String(take(take(1)[0].toInt() and 255), Charsets.UTF_8)
                // Only a plain https server; anything else, and the note is left out.
                if (Regex("^https://[A-Za-z0-9.-]+(:\\d+)?$").matches(origin)) {
                    note = Note(sha, k, nonce, ((d[0].toInt() and 255) shl 8) or (d[1].toInt() and 255), origin)
                }
            }
            InviteLink(Nip19.bytesToHex(key), id, group, note)
        }.getOrNull()

        /** The note as a file to download: the server in the link first, then the usual ones. */
        fun file(note: Note): Nip17.FileReference {
            val servers = listOf(note.origin) + BlossomUploader.PRIVATE_NOTE_SERVERS.filter { it != note.origin }
            return Nip17.FileReference("${servers[0]}/${note.sha256}", "audio/mp4", note.keyHex, note.nonceHex, note.sha256,
                note.duration.takeIf { it > 0 }, servers.drop(1).map { "$it/${note.sha256}" })
        }

        fun newId(): String = Nip19.bytesToHex(ByteArray(8).also { SecureRandom().nextBytes(it) })
        fun newGroupRef(): String = UUID.randomUUID().toString().lowercase()
    }
}

/** Invites made on this phone, per account, and an invite opened before there was an account. */
class InviteBook(context: Context, private val gson: Gson) {
    data class Made(val id: String, var group: String?, val ref: String?, val createdAt: Long, var off: Boolean = false, val note: InviteLink.Note? = null)

    private val prefs = context.getSharedPreferences("minipod.invites", Context.MODE_PRIVATE)
    private val now get() = System.currentTimeMillis() / 1000L
    private fun key(me: String) = "made." + me.take(16)

    fun all(me: String): List<Made> = prefs.getString(key(me), null)?.let {
        runCatching { gson.fromJson<List<Made>>(it, object : TypeToken<List<Made>>() {}.type) }.getOrNull()
    }.orEmpty()

    private fun save(list: List<Made>, me: String) = prefs.edit().putString(key(me), gson.toJson(list)).apply()

    fun add(made: Made, me: String) = save(all(me).filter { now - it.createdAt < InviteLink.DAYS * 86400L * 4 } + made, me)

    /** One this phone made, still within its 7 days and not switched off. */
    fun working(me: String, id: String): Made? = all(me).firstOrNull { it.id == id && !it.off && now - it.createdAt < InviteLink.DAYS * 86400L }

    fun groupLinks(me: String, group: String) = all(me).filter { it.group == group && working(me, it.id) != null }

    fun switchOff(me: String, group: String) = save(all(me).map { if (it.group == group) it.copy(off = true) else it }, me)
}
