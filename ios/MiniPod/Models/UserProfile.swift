import Foundation

struct UserProfile: Identifiable, Equatable {
    let id: String          // pubkey hex
    var username: String
    var displayName: String?
    var avatarUrl: String?
    var bannerUrl: String?
    var bio: String?
    var nip05: String?      // NIP-05 verified identifier
    var lud16: String?      // Lightning address for zaps
    var followersCount: Int
    var followingCount: Int
    var postsCount: Int
    var avatarPattern: String  // First 6 hex chars of pubkey

    var npub: String {
        (try? NIP19.encodePubkey(hexPubkey: id)) ?? id
    }

    var displayUsername: String {
        displayName ?? username
    }
}

// MARK: - ZapRecord

struct ZapRecord: Identifiable {
    let id: String
    let senderPubkey: String
    let amount: Int    // sats
    let timestamp: Int
    let comment: String?
}

// MARK: - DraftPost

struct DraftPost: Identifiable, Codable {
    let id: String
    var fileURL: String
    let duration: TimeInterval
    var title: String
    var description: String
    var tags: [String]
    let createdAt: Date
    /// The account that recorded it. Drafts saved before this was kept have none.
    var owner: String?
}
