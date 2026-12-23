import Foundation

struct AudioPost: Identifiable, Equatable, Codable {
    let id: String
    let pubkey: String
    var username: String
    var avatarUrl: String?
    var avatarPattern: String       // First 6 hex chars of pubkey
    var title: String
    var description: String
    var tags: [String]
    let audioUrl: String
    let duration: Int               // seconds
    var waveformData: [Double]      // Precomputed bars, 36 values 0-1
    let timestamp: Int              // Unix timestamp

    // Social counts
    var likes: Int
    /// Zapped in total, in sats.
    var zaps: Int
    var reposts: Int
    var commentsCount: Int
    /// People who keep it in their public saved list. Optional so clips cached before this still load.
    var saves: Int?

    // User interaction state
    var isLiked: Bool
    var isBookmarked: Bool
    var isZapped: Bool
    var isReposted: Bool

    // Lightning address (lud16) from creator's profile, used for zaps
    var lightningAddress: String?

    // Reply metadata: set when this post is a voice reply (kind 31338)
    var replyToId: String?

    /// A clip a friend shared with Friends only: how many friends got it (0 when it's someone
    /// else's, they don't say), or `onlyMe`. Nil for public clips. These never touch relays or the saved feed.
    var friendsOnly: Int?
    var isFriendsOnly: Bool { friendsOnly != nil }
    /// `friendsOnly` of a clip you kept for yourself.
    static let onlyMe = -1
    var isOnlyMe: Bool { friendsOnly == Self.onlyMe }
    /// Whether this Friends clip is still in the list, maybe as a newer copy of the same clip.
    func stays(in clips: [AudioPost]) -> Bool { clips.contains { $0.id == id || $0.pubkey == pubkey && $0.timestamp == timestamp } }

    // Reference to raw Nostr event
    let nostrEvent: NostrEvent?

    /// A video, played as sound.
    var isVideo: Bool { VideoFile.isVideo(link: audioUrl, event: nostrEvent) }

    func isMine(_ me: String) -> Bool { pubkey == me }

    var formattedDuration: String {
        let m = duration / 60
        let s = duration % 60
        return String(format: "%d:%02d", m, s)
    }

    var relativeTimestamp: String {
        let date = Date(timeIntervalSince1970: TimeInterval(timestamp))
        let now = Date()
        let diff = now.timeIntervalSince(date)
        if diff < 60 { return "now" }
        if diff < 3600 { return "\(Int(diff / 60))m" }
        if diff < 86400 { return "\(Int(diff / 3600))h" }
        return "\(Int(diff / 86400))d"
    }
}
