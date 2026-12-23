package net.minipod.android.domain.models

import net.minipod.android.core.nostr.NostrEvent

data class AudioPost(
    val id: String,
    val pubkey: String,
    var username: String = "",
    var avatarUrl: String? = null,
    var avatarPattern: String = "",
    var title: String = "",
    var description: String = "",
    var tags: List<String> = emptyList(),
    val audioUrl: String,
    val duration: Int = 0,
    val timestamp: Long = 0L,
    var likes: Int = 0,
    /** Zapped in total, in sats. */
    var zaps: Int = 0,
    var reposts: Int = 0,
    var commentsCount: Int = 0,
    /** People who keep it in their public saved list. */
    var saves: Int = 0,
    var isLiked: Boolean = false,
    var isBookmarked: Boolean = false,
    var isZapped: Boolean = false,
    var isReposted: Boolean = false,
    var isFollowing: Boolean = false,
    var lightningAddress: String? = null,
    var replyToId: String? = null,
    val nostrEvent: NostrEvent? = null,
    /**
     * A clip a friend shared with Friends only: how many friends got it (0 when it's someone
     * else's, they don't say), or [ONLY_ME]. Null for public clips. These never touch relays or the saved feed.
     */
    val friendsOnly: Int? = null
) {
    val isFriendsOnly: Boolean get() = friendsOnly != null
    val isOnlyMe: Boolean get() = friendsOnly == ONLY_ME
    /** Whether this Friends clip is still in the list, maybe as a newer copy of the same clip. */
    fun staysIn(clips: List<AudioPost>) = clips.any { it.id == id || it.pubkey == pubkey && it.timestamp == timestamp }

    val formattedDuration: String
        get() {
            val m = duration / 60
            val s = duration % 60
            return "%d:%02d".format(m, s)
        }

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

    companion object {
        /** [friendsOnly] of a clip you kept for yourself. */
        const val ONLY_ME = -1
    }
}
