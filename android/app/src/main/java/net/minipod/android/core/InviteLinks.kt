package net.minipod.android.core

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.nostr.nips.Nip17
import net.minipod.android.core.nostr.nips.Nip19
import java.security.SecureRandom
import java.util.UUID

/**
 * What a private short link carries: a voice note or a group (docs/invites.md). The same on iPhone
 * and the web.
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

    fun bytes(): ByteArray {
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
        return out.toByteArray()
    }

    companion object {
        const val INVITE_TAG = "minipod-invite"
        const val JOIN_TAG = "minipod-join"
        /** "I just joined MiniPod from your link": an empty message, shown as a card, never as a chat. */
        const val JOINED_TAG = "minipod-joined"
        /** How long a voice note's link works. A group's works until it's switched off. */
        const val DAYS = 7

        /** UTF-8, cut on a whole character so it fits. */
        private fun shortText(text: String, max: Int): ByteArray {
            var t = text
            while (t.toByteArray(Charsets.UTF_8).size > max) t = t.substring(0, t.offsetByCodePoints(t.length, -1))
            return t.toByteArray(Charsets.UTF_8)
        }

        /** Without characters that are invisible or turn text around: they can make a name read as another. */
        private fun plain(text: String): String {
            val out = StringBuilder()
            text.codePoints().forEach { c ->
                when (Character.getType(c).toByte()) {
                    Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> {}
                    else -> out.appendCodePoint(c)
                }
            }
            return out.toString().trim()
        }

        /** Null if it's broken or a newer version. */
        fun read(from: String, b: ByteArray): InviteLink? = runCatching {
            var at = 0
            fun take(n: Int): ByteArray { require(at + n <= b.size); return b.copyOfRange(at, at + n).also { at += n } }
            fun byte() = take(1)[0].toInt() and 255
            if (byte() != 1) return null
            val id = Nip19.bytesToHex(take(8))
            val flags = byte()
            var group: Group? = null
            var note: Note? = null
            if (flags and 1 != 0) {
                val h = Nip19.bytesToHex(take(16))
                val uuid = "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
                group = Group(uuid, plain(String(take(byte()), Charsets.UTF_8)).ifEmpty { "Group" })
            }
            if (flags and 2 != 0) {
                val sha = Nip19.bytesToHex(take(32)); val key = Nip19.bytesToHex(take(32)); val nonce = Nip19.bytesToHex(take(12))
                val duration = (byte() shl 8) or byte()
                note = Note(sha, key, nonce, duration, String(take(byte()), Charsets.UTF_8))
            }
            InviteLink(from, id, group, note)
        }.getOrNull()

        /**
         * The note as a file to download. Only the usual private-note servers are ever asked: a link could
         * name any address, and just asking there would tell its owner where you are.
         */
        fun file(note: Note): Nip17.FileReference {
            val servers = BlossomUploader.PRIVATE_NOTE_SERVERS.sortedByDescending { it == note.origin }
            return Nip17.FileReference("${servers[0]}/${note.sha256}", "audio/mp4", note.keyHex, note.nonceHex, note.sha256,
                note.duration.takeIf { it > 0 }, servers.drop(1).map { "$it/${note.sha256}" })
        }

        fun newId(): String = Nip19.bytesToHex(ByteArray(8).also { SecureRandom().nextBytes(it) })
        fun newGroupRef(): String = UUID.randomUUID().toString().lowercase()
    }
}

/** Links made on this phone, per account, and one opened before there was an account. */
class InviteBook(context: Context, private val gson: Gson) {
    data class Made(
        val id: String,
        /** The group's id here. */
        val group: String?,
        /** The group id the link carries: made for the link, so it says nothing about the group. */
        val ref: String?,
        val createdAt: Long,
        val note: InviteLink.Note?,
        val url: String,
        val code: String,
        /** Ends it on the website. */
        val offKey: String,
        /** The one-time key its file was stored with: deletes the file if nobody answers. */
        val fileKey: String?,
        val off: Boolean = false,
        val answered: Boolean = false,
        /** The website (and the file servers) have been told. */
        val tidied: Boolean = false
    ) {
        private val age get() = System.currentTimeMillis() / 1000L - createdAt
        /** A note's link lasts 7 days, a group's until it's switched off. */
        val isOver get() = off || (group == null && age >= InviteLink.DAYS * 86400L)
        val isOld get() = age >= 30 * 86400L
        val daysLeft get() = maxOf(1L, InviteLink.DAYS - age / 86400L).toInt()
        /** What the message it goes in says. */
        fun message(groupName: String? = null) =
            if (groupName != null) "Join my group “$groupName” on MiniPod: $url" else "I sent you a voice note on MiniPod: $url"
    }

    private val prefs = context.getSharedPreferences("minipod.invites", Context.MODE_PRIVATE)
    private fun key(me: String) = "links." + me.take(16)

    private fun all(me: String): List<Made> = prefs.getString(key(me), null)?.let {
        runCatching { gson.fromJson<List<Made>>(it, object : TypeToken<List<Made>>() {}.type) }.getOrNull()
    }.orEmpty()

    @Synchronized private fun change(me: String, edit: (List<Made>) -> List<Made>) =
        prefs.edit().putString(key(me), gson.toJson(edit(all(me)))).apply()

    fun add(made: Made, me: String) = change(me) { list -> list.filter { !(it.isOver && it.tidied) || !it.isOld } + made }

    /** One this phone made and still working. */
    fun working(me: String, id: String): Made? = all(me).firstOrNull { it.id == id && !it.isOver }
    fun groupLink(me: String, group: String): Made? = all(me).lastOrNull { it.group == group && !it.isOver }
    /** Voice-note links nobody has answered yet, newest first. */
    fun waitingNotes(me: String): List<Made> = all(me).filter { it.group == null && !it.isOver }.sortedByDescending { it.createdAt }

    /** Answers are ignored from now on, even before the website hears. */
    fun switchOff(me: String, group: String) = change(me) { list -> list.map { if (it.group == group) it.copy(off = true) else it } }
    fun stop(me: String, id: String, answered: Boolean = false) =
        change(me) { list -> list.map { if (it.id == id) it.copy(off = true, answered = answered || it.answered) else it } }

    /** The next finished link the website hasn't been told about. */
    fun untidy(me: String): Made? = all(me).firstOrNull { it.isOver && !it.tidied }
    fun tidied(me: String, id: String) = change(me) { list -> list.map { if (it.id == id) it.copy(tidied = true, fileKey = null) else it } }

    /** Kept (for as long as a note's link lasts) so closing MiniPod before signing up doesn't lose it. */
    var pending: ShortLink?
        get() = prefs.getString("pending", null)?.takeIf { System.currentTimeMillis() - prefs.getLong("pendingAt", 0) < InviteLink.DAYS * 86_400_000L }?.let(ShortLink::parse)
        set(value) {
            if (value == null) prefs.edit().remove("pending").remove("pendingAt").apply()
            else prefs.edit().putString("pending", value.url).putLong("pendingAt", System.currentTimeMillis()).apply()
        }

    /** The account that was just made here and hasn't posted: after its first clip, sharing is offered once. */
    var newAccount: String?
        get() = prefs.getString("newAccount", null)
        set(value) = prefs.edit().putString("newAccount", value).apply()
}
