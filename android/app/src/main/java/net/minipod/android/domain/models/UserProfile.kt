package net.minipod.android.domain.models

data class UserProfile(
    val pubkeyHex: String,
    val name: String = "",
    val displayName: String = "",
    val about: String = "",
    val picture: String = "",
    val banner: String = "",
    val nip05: String = "",
    val lud16: String = "",
    val followersCount: Int = 0,
    val followingCount: Int = 0,
    val postCount: Int = 0
) {
    val displayNameOrName: String
        get() = displayName.trim().ifEmpty { name.trim() }.ifEmpty { net.minipod.android.core.nostr.NostrName.shortNpub(pubkeyHex) }

    /** Pattern seed for AvatarPatternView — first 6 hex chars of the pubkey. */
    val avatarPattern: String
        get() = pubkeyHex.take(6)

    /** Short @handle — used in iOS-style search rows. */
    val username: String
        get() = name.ifBlank { displayName }.ifBlank { net.minipod.android.core.nostr.NostrName.shortNpub(pubkeyHex) }
}

data class ZapRecord(
    val id: String,
    val senderPubkey: String,
    val amount: Int,
    val timestamp: Long,
    val comment: String? = null
) {
    val relativeTimestamp: String
        get() {
            val diffSeconds = (System.currentTimeMillis() / 1000) - timestamp
            return when {
                diffSeconds < 60 -> "now"
                diffSeconds < 3600 -> "${diffSeconds / 60}m"
                diffSeconds < 86400 -> "${diffSeconds / 3600}h"
                else -> "${diffSeconds / 86400}d"
            }
        }
}
