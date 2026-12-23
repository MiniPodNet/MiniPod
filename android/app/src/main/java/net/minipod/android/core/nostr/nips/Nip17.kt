package net.minipod.android.core.nostr.nips

import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.URLSafety
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// NIP-17: Private Direct Messages. Kind 14 = text, kind 15 = file (MiniPod sends voice notes as
// kind 15 and shows kind 14 text other apps send). Both travel gift-wrapped (NIP-59). A "room" is
// the sender plus every `p` tag. Mirrors iOS NIP17.swift.

object Nip17 {
    const val CHAT_MESSAGE_KIND = 14
    const val FILE_MESSAGE_KIND = 15
    const val INBOX_RELAYS_KIND = 10050
    /** NIP-17 says bigger groups should use another scheme. Counts everyone, you included. */
    /** A quiet limit on group size, never shown as a number: past it people see "This group is full". */
    const val MAX_PARTICIPANTS = 50
    /** MiniPod's own tag inside the encrypted note: keeps a group one chat across member changes. */
    const val GROUP_TAG = "minipod-group"
    /**
     * MiniPod's tag on a zap inside a chat: a kind 14 note ("⚡ Zapped 100 sats") that carries the
     * amount and the paid invoice. MiniPod shows it on the note it points to; other apps show the
     * text. Nothing about the payment is published outside the room.
     */
    const val ZAP_TAG = "minipod-zap"
    /**
     * MiniPod's tag on a clip for Friends: one id shared by every friend's copy. Each friend gets
     * their own note addressed only to them, so nobody sees who else got it. Other apps show it as
     * a normal private voice note. In the sender's own copy a second value counts the friends.
     */
    const val CLIP_TAG = "minipod-clip"
    /** In your own copy of a clip for Friends or only you: the one-time key its file was stored with, which can delete it. */
    const val FILE_KEY_TAG = "minipod-file-key"
    /** Deletes your own clip, by its clip id, on every device of yours (sealed like the rest). */
    const val DELETE_KIND = 5
    /**
     * On an answer, heart or zap: the Friends clip it's about. The sender's copy of the clip has
     * another note id than the friend's, so the `e` tag alone would point to nothing there.
     */
    const val ABOUT_CLIP_TAG = "minipod-about-clip"
    /** On an earlier note re-sent to someone added to a group: who first recorded it. */
    const val SHARED_FROM_TAG = "minipod-shared-from"
    /** On the group notice that earlier notes were shared: how many. */
    const val SHARED_NOTES_TAG = "minipod-shared-notes"

    /** A zap inside a chat: who paid, how much, on which note. */
    data class ChatZap(val id: String, val sender: String, val target: String, val sats: Long)

    /** The amount must match the invoice it carries, so a wrong tag can't show another number. */
    fun parseZap(rumor: Rumor): ChatZap? {
        if (rumor.kind != CHAT_MESSAGE_KIND) return null
        val sats = rumor.value(ZAP_TAG)?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val target = rumor.tags.lastOrNull { it.size > 1 && it[0] == "e" }?.get(1) ?: return null
        val invoice = rumor.value("bolt11")
        if (invoice != null && net.minipod.android.core.nostr.Bolt11.amountMsats(invoice) != sats * 1_000L) return null
        return ChatZap(rumor.id, rumor.pubkey, rumor.value(ABOUT_CLIP_TAG) ?: target, sats)
    }

    class EncryptedFile(
        val data: ByteArray,
        val keyHex: String,
        val nonceHex: String,
        /** SHA-256 of the encrypted bytes (the Blossom address). */
        val sha256: String,
        /** SHA-256 of the original audio. */
        val originalSha256: String
    )

    class FileError(message: String) : Exception(message)

    /** AES-256-GCM with a 12-byte nonce; the output is ciphertext followed by the 16-byte tag. */
    fun encryptFile(plain: ByteArray): EncryptedFile {
        val random = SecureRandom()
        val key = ByteArray(32).also { random.nextBytes(it) }
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val data = cipher.doFinal(plain) // Java appends the 16-byte tag, as NIP-17 expects.
        return EncryptedFile(data, Nip19.bytesToHex(key), Nip19.bytesToHex(nonce), sha256Hex(data), sha256Hex(plain))
    }

    /** Decrypts a downloaded file; when the message names the encrypted hash (`x`), the bytes must match it. */
    fun decryptFile(data: ByteArray, keyHex: String, nonceHex: String, expectedSha256: String? = null): ByteArray {
        val expected = expectedSha256?.lowercase()
        if (!expected.isNullOrEmpty() && sha256Hex(data) != expected) throw FileError("The downloaded voice note doesn't match the message")
        val key = runCatching { Nip19.hexToBytes(keyHex) }.getOrNull()
        val nonce = runCatching { Nip19.hexToBytes(nonceHex) }.getOrNull()
        if (key == null || key.size != 32 || nonce == null || nonce.size != 12 || data.size <= 16) throw FileError("The voice note's key is missing or broken")
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.doFinal(data)
        } catch (e: Exception) {
            throw FileError("The voice note could not be decrypted")
        }
    }

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** Kind 15 rumor for a voice note already encrypted and uploaded to [url]. */
    fun voiceNoteRumor(
        sender: String,
        recipients: List<String>,
        url: String,
        file: EncryptedFile,
        mimeType: String,
        durationSeconds: Int?,
        subject: String? = null,
        extraTags: List<List<String>> = emptyList(),
        createdAt: Long = System.currentTimeMillis() / 1000L,
        /** Other servers holding the same encrypted file (NIP-17 `fallback` tags). */
        fallbackUrls: List<String> = emptyList()
    ): Rumor {
        val tags = recipients.map { listOf("p", it) }.toMutableList()
        tags += listOf(
            listOf("file-type", mimeType),
            listOf("encryption-algorithm", "aes-gcm"),
            listOf("decryption-key", file.keyHex),
            listOf("decryption-nonce", file.nonceHex),
            listOf("x", file.sha256),
            listOf("ox", file.originalSha256),
            listOf("size", file.data.size.toString())
        )
        if (durationSeconds != null) tags += listOf("duration", durationSeconds.toString())
        if (!subject.isNullOrEmpty()) tags += listOf("subject", subject)
        tags += fallbackUrls.map { listOf("fallback", it) }
        tags += extraTags
        return Rumor(sender, FILE_MESSAGE_KIND, tags, url, createdAt)
    }

    data class FileReference(
        val url: String,
        val mimeType: String?,
        val keyHex: String,
        val nonceHex: String,
        val sha256: String?,
        val durationSeconds: Int?,
        /** Where else the same file is stored, for when [url] can't be reached. */
        val fallbackUrls: List<String> = emptyList()
    ) {
        val isAudio: Boolean get() = mimeType?.startsWith("audio/") ?: false
    }

    /** MARMOT: an MLS chat (White Noise and other Marmot apps), read through MarmotService. */
    enum class Transport { NIP17, NIP04, MARMOT }

    data class Message(
        /** The rumor id (NIP-17) or event id (NIP-04). */
        val id: String,
        val sender: String,
        /** Everyone in the room, the sender included. */
        val participants: Set<String>,
        val createdAt: Long,
        val text: String?,
        val file: FileReference?,
        val subject: String?,
        val replyTo: String?,
        val via: Transport,
        /** MiniPod's group id, when the note came from a MiniPod group. */
        val groupId: String? = null,
        /** Set when the note is a clip for Friends, with its title and (own copy only) how many got it. */
        val clipId: String? = null,
        val title: String? = null,
        val friendCount: Int? = null,
        /** The Friends clip this note answers. */
        val aboutClip: String? = null,
        /** An earlier note re-sent by [sender] to someone new in the group: who first recorded it.
         *  It can't be proven, so it always shows as "shared by" the sender. */
        val sharedFrom: String? = null,
        /** A notice, not a note: [sender] shared this many earlier notes with the people just added. */
        val sharedNotes: Int? = null,
        /** Answers an invite link (docs/invites.md): its id. With [join], it asks to join that group. */
        val invite: String? = null,
        val join: String? = null,
        /** They joined MiniPod from your link: a card in Chats, not a note. */
        val joined: Boolean = false,
        /** The voice note an invite link carried: kept only on this phone, never sent, so it can't be hearted. */
        val fromInvite: Boolean = false,
        /** Your own copy of a clip: the key its file was stored with, which can delete it. */
        val fileKey: String? = null
    ) {
        /** Who is speaking in the note. */
        val speaker: String get() = sharedFrom ?: sender
        /** What hearts and zaps are counted under: the same for the sender and every friend. */
        val reactionKey: String get() = clipId ?: id
        /** Same people, same room. */
        val roomKey: String get() = participants.sorted().joinToString(",")
        val isGroup: Boolean get() = participants.size > 2
        val isVoiceNote: Boolean get() = file?.isAudio ?: false
    }

    /** Reads a kind 14 or 15 rumor. Anything else, or a file without a key, is ignored. */
    fun parse(rumor: Rumor): Message? {
        val m = parseNote(rumor)?.let { withInvite(it, rumor) } ?: return null
        return if (m.participants.size == 2 && m.join == null && rumor.kind == CHAT_MESSAGE_KIND && rumor.content.isEmpty() &&
            rumor.value(net.minipod.android.core.InviteLink.JOINED_TAG) == "1") m.copy(joined = true) else m
    }

    private fun withInvite(m: Message, rumor: Rumor): Message {
        // Only between two people: an answer to a link goes to the one who made it.
        val invite = rumor.value(net.minipod.android.core.InviteLink.INVITE_TAG)?.lowercase()
            ?.takeIf { m.participants.size == 2 && it.length == 16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: return m
        return m.copy(invite = invite, join = rumor.value(net.minipod.android.core.InviteLink.JOIN_TAG)?.lowercase()?.takeIf { it.length == 36 })
    }

    private fun parseNote(rumor: Rumor): Message? {
        val participants = (rumor.values("p") + rumor.pubkey).toSet()
        val subject = rumor.value("subject")
        val replyTo = rumor.tags.firstOrNull { it.size > 1 && it[0] == "e" }?.get(1)
        val groupId = rumor.value(GROUP_TAG)
        return when (rumor.kind) {
            CHAT_MESSAGE_KIND -> if (rumor.value(ZAP_TAG) != null) null
                // Shown as a line in the group, never as a note.
                else if (groupId != null && rumor.value(SHARED_NOTES_TAG)?.toIntOrNull() != null) Message(rumor.id, rumor.pubkey, participants, rumor.sentAt, null, null,
                    subject, null, Transport.NIP17, groupId, sharedNotes = rumor.value(SHARED_NOTES_TAG)!!.toInt().coerceIn(0, 10_000))
                else Message(rumor.id, rumor.pubkey, participants, rumor.sentAt, rumor.content, null,
                subject, replyTo, Transport.NIP17, groupId)
            FILE_MESSAGE_KIND -> {
                val key = rumor.value("decryption-key") ?: return null
                val nonce = rumor.value("decryption-nonce") ?: return null
                if ((rumor.value("encryption-algorithm")?.lowercase() ?: "aes-gcm") != "aes-gcm") return null
                if (URLSafety.publicHttps(rumor.content) == null) return null
                val file = FileReference(rumor.content, rumor.value("file-type"), key, nonce, rumor.value("x"),
                    rumor.value("duration")?.toIntOrNull(), rumor.values("fallback").take(4))
                val friendCount = rumor.tags.firstOrNull { it.size > 2 && it[0] == CLIP_TAG }?.get(2)?.toIntOrNull()
                Message(rumor.id, rumor.pubkey, participants, rumor.sentAt, null, file, subject, replyTo, Transport.NIP17, groupId,
                    clipId(rumor), rumor.value("title")?.take(200),
                    friendCount, rumor.value(ABOUT_CLIP_TAG),
                    sharedFrom = if (groupId == null) null else rumor.value(SHARED_FROM_TAG)?.lowercase()?.takeIf { v ->
                        v.length == 64 && v.all { it in '0'..'9' || it in 'a'..'f' } && v != rumor.pubkey.lowercase()
                    },
                    fileKey = rumor.value(FILE_KEY_TAG)?.takeIf { k ->
                        friendCount != null && clipId(rumor) != null && k.length == 64 && k.all { it in '0'..'9' || it in 'a'..'f' }
                    })
            }
            else -> null
        }
    }

    /** The clip id in your note that you deleted a clip of yours. */
    fun deletedClip(rumor: Rumor): String? = if (rumor.kind == DELETE_KIND) clipId(rumor) else null

    /** Only a note to one person (or the sender's own copy) can be a Friends clip. */
    private fun clipId(rumor: Rumor): String? =
        if (rumor.value(GROUP_TAG) != null || rumor.values("p").size > 1) null
        else rumor.value(CLIP_TAG)?.takeIf { it.isNotEmpty() && it.length <= 64 }

    /** Kind 10050 relay list: `["relay", "wss://…"]` tags. */
    fun inboxRelays(event: NostrEvent): List<String> {
        if (event.kind != INBOX_RELAYS_KIND) return emptyList()
        return event.tags.filter { it.size > 1 && it[0] == "relay" }.map { it[1].trim() }
            .filter { it.startsWith("wss://") || it.startsWith("ws://") }.distinct()
    }
}
