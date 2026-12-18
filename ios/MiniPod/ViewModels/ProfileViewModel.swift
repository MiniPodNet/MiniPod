import Foundation
import Combine

final class ProfileViewModel: ObservableObject {
    enum Section: String, CaseIterable {
        case audio     = "Audio"
        case followers = "Followers"
        case following = "Following"
        case zaps      = "Zaps"
        case reposts   = "Reposts"
        case saved     = "Saved"
        case drafts    = "Drafts"
    }

    @Published private(set) var profile: UserProfile?
    @Published private(set) var audioPosts: [AudioPost] = []
    @Published private(set) var followers: [UserProfile] = []
    @Published private(set) var following: [UserProfile] = []
    @Published private(set) var zaps: [ZapRecord] = []
    @Published private(set) var reposts: [AudioPost] = []
    @Published private(set) var saved: [AudioPost] = []
    @Published private(set) var drafts: [DraftPost] = []
    @Published private(set) var isLoading = false
    @Published private(set) var errorMessage: String?

    private let profileService: ProfileService
    private let feedService: FeedService
    private let bookmarkService: BookmarkService

    init(profileService: ProfileService, feedService: FeedService, bookmarkService: BookmarkService) {
        self.profileService = profileService
        self.feedService = feedService
        self.bookmarkService = bookmarkService
    }

    /// Fills in likes, replies, reposts, zaps and saves for the loaded clips.
    @MainActor
    func loadEngagement(relayPool: RelayPool, viewer: String? = nil) async {
        let ids = (audioPosts + saved).map(\.id)
        guard !ids.isEmpty else { return }
        let stats = await ReactionsService(relayPool: relayPool).fetchEngagementStats(eventIds: ids, viewerPubkey: viewer)
        let savedIds = Set(saved.map(\.id))
        func filled(_ posts: [AudioPost]) -> [AudioPost] {
            posts.map { post in
                var post = post
                // Profile cards show the same actions as the feed, so they need to know
                // what this account already liked, reposted, zapped and saved.
                if savedIds.contains(post.id) { post.isBookmarked = true }
                guard let s = stats[post.id] else { return post }
                if viewer != nil {
                    post.isLiked = s.viewerLiked
                    post.isReposted = s.viewerReposted
                    post.isZapped = s.viewerZapped
                }
                post.likes = s.likes
                post.reposts = s.reposts
                post.zaps = s.zapSats
                post.saves = s.saves
                post.commentsCount = s.comments
                return post
            }
        }
        audioPosts = filled(audioPosts)
        saved = filled(saved)
    }

    /// Drops a clip the owner just deleted.
    @MainActor
    func removePost(id: String) {
        audioPosts.removeAll { $0.id == id }
        saved.removeAll { $0.id == id }
    }

    /// - Parameters:
    ///   - lists: also loads followers, following, reposts and zaps. The profile pages
    ///     don't show them, and followers alone means downloading up to 200 other people's
    ///     follow lists, so they pass false and open the lists only when asked.
    ///   - saved: also loads the person's saved clips (only your own profile shows them).
    @MainActor
    func loadProfile(pubkey: String, lists: Bool = true, saved withSaved: Bool = true) async {
        isLoading = true
        errorMessage = nil

        async let profileTask = profileService.fetchProfile(pubkey: pubkey)
        async let audioTask = feedService.fetchUserPosts(pubkey: pubkey)
        // One small event: kept, so the Following count is right even without the list.
        async let followingTask = profileService.fetchFollowList(pubkey: pubkey)
        async let followersTask = lists ? profileService.fetchFollowers(of: pubkey) : []
        async let repostIdsTask = lists ? profileService.fetchRepostEventIds(pubkey: pubkey) : []
        async let savedIdsTask = withSaved ? bookmarkService.fetchBookmarkList(pubkey: pubkey) : []
        async let zapsTask = lists ? profileService.fetchZapRecords(recipientPubkey: pubkey) : []
        async let statsTask = profileService.fetchUserStats(pubkey: pubkey)

        let loadedProfile = await profileTask
        let loadedAudio = await audioTask
        let followingPubkeys = await followingTask
        let followerPubkeys = await followersTask
        let repostIds = await repostIdsTask
        let savedIds = await savedIdsTask
        let loadedZaps = await zapsTask
        let primalStats = await statsTask

        async let followingProfilesTask = profileService.fetchProfiles(pubkeys: lists ? followingPubkeys : [])
        async let followerProfilesTask = profileService.fetchProfiles(pubkeys: followerPubkeys)
        async let repostPostsTask = feedService.fetchPostsByIds(repostIds)
        async let savedPostsTask = feedService.fetchPostsByIds(savedIds)

        profile = loadedProfile
        audioPosts = loadedAudio.filter { !MPDeletedClips.contains($0.id) && !MPReportedClips.contains($0.id) }
        following = await followingProfilesTask
        followers = await followerProfilesTask
        reposts = (await repostPostsTask).map { var p = $0; p.isReposted = true; return p }
        saved = (await savedPostsTask).map { var p = $0; p.isBookmarked = true; return p }
        zaps = loadedZaps

        // Prefer Primal NIP-85 stats for accurate counts; fall back to locally fetched lists.
        let resolvedFollowers = primalStats?.followersCount ?? followers.count
        let resolvedFollowing = primalStats?.followingCount ?? (lists ? following.count : followingPubkeys.count)
        let resolvedPosts = (primalStats?.noteCount).flatMap { $0 > 0 ? $0 : nil } ?? audioPosts.count

        if profile == nil {
            profile = UserProfile(
                id: pubkey,
                username: NostrName.shortNpub(pubkey),
                followersCount: resolvedFollowers,
                followingCount: resolvedFollowing,
                postsCount: resolvedPosts,
                avatarPattern: String(pubkey.prefix(6))
            )
        } else {
            profile?.followersCount = resolvedFollowers
            profile?.followingCount = resolvedFollowing
            profile?.postsCount = resolvedPosts
        }

        isLoading = false
    }

    /// Immediately apply local edits — avoids waiting for relay re-fetch.
    @MainActor
    func applyEdit(displayName: String, bio: String, avatarUrl: String, bannerUrl: String) {
        guard var current = profile else { return }
        current.displayName = displayName.isEmpty ? nil : displayName
        if !displayName.isEmpty {
            current.username = displayName
        }
        current.bio = bio.isEmpty ? nil : bio
        current.avatarUrl = avatarUrl.isEmpty ? nil : avatarUrl
        current.bannerUrl = bannerUrl.isEmpty ? nil : bannerUrl
        profile = current
    }
}
