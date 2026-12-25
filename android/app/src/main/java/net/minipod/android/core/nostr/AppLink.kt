package net.minipod.android.core.nostr

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import net.minipod.android.core.InviteLink
import net.minipod.android.core.ShortLink
import net.minipod.android.core.nostr.nips.Nip19

/**
 * A minipod.net link opened in the app: a short one, or /clip/<nevent, note or hex id> or /u/<npub>. The same with
 * minipod:// in front, as the invite page's "I have MiniPod" button sends. Mirrors iOS AppLink.
 */
sealed interface AppLink {
    data class Clip(val id: String) : AppLink
    /** Their own invite: opens a chat with them. */
    data class Person(val pubkey: String) : AppLink
    /** Their page, shared by anyone. */
    data class Profile(val pubkey: String) : AppLink
    /** /c, /p, /n or /g: what it's for has to be asked for first (docs/invites.md). */
    data class Short(val link: ShortLink) : AppLink
    /** A voice note or group from a short link, opened and checked. */
    data class Invite(val link: InviteLink) : AppLink

    companion object {
        /** The link that opened the app (or arrived while it was open), waiting to be handled. */
        val pending = MutableStateFlow<AppLink?>(null)

        fun parse(uri: Uri?): AppLink? {
            uri ?: return null
            ShortLink.parse(uri.toString())?.let { return Short(it) }
            val host = uri.host?.lowercase() ?: return null
            val path = uri.pathSegments.filter { it.isNotEmpty() }
            val parts = when {
                uri.scheme?.lowercase() == "minipod" -> listOf(host) + path // the first part is the host there
                host == "minipod.net" || host == "www.minipod.net" -> path
                else -> return null
            }
            if (parts.size != 2) return null
            val value = parts[1].trim()
            return when (parts[0]) {
                "clip" -> eventId(value)?.let { Clip(it) }
                "u" -> person(value)?.let { if (ShortLink.isProfile(uri.toString())) Profile(it.pubkey) else it }
                else -> null
            }
        }

        /** The invite inside what the Play Store says about an install: "invite=npub1…" among other things. */
        fun fromReferrer(text: String?): AppLink? = text?.let { inviteFromReferrer(it) } ?: personFromReferrer(text)

        /** "invite=https://minipod.net/n/…#…" (sent encoded once or twice). */
        private fun inviteFromReferrer(text: String): Short? {
            var t = text
            repeat(3) {
                Regex("(?:^|&)invite=(https://[^\\s&]+)").find(t)?.let { m ->
                    ShortLink.parse(m.groupValues[1])?.let { return Short(it) }
                }
                t = runCatching { java.net.URLDecoder.decode(t, "UTF-8") }.getOrDefault(t)
            }
            return null
        }

        private fun personFromReferrer(text: String?): Person? =
            text?.let { Regex("(?:^|&|%26)invite(?:=|%3D)(npub1[0-9a-z]+)", RegexOption.IGNORE_CASE).find(it) }?.let { person(it.groupValues[1].lowercase()) }

        private fun person(npub: String): Person? = runCatching { Nip19.decode(npub) }.getOrNull()
            ?.takeIf { it.first == "npub" && it.second.size == 32 }
            ?.let { Person(hex(it.second)) }

        private fun eventId(value: String): String? {
            if (value.length == 64 && value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return value.lowercase()
            val (hrp, bytes) = runCatching { Nip19.decode(value) }.getOrNull() ?: return null
            return when (hrp) {
                "note" -> if (bytes.size == 32) hex(bytes) else null
                // TLV: the event id is entry type 0, 32 bytes long, and comes first.
                "nevent" -> if (bytes.size >= 34 && bytes[0] == 0.toByte() && bytes[1] == 32.toByte()) hex(bytes.copyOfRange(2, 34)) else null
                else -> null
            }
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
