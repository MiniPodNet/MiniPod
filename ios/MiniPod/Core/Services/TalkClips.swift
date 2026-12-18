import Foundation

// MARK: - Ask: finding and playing clips
// Ask can do two things in the app, and only these: look for public clips, and play one it found.
// The app does the looking on this phone and tells Gemini the titles; it never sees private chats
// or Friends clips.

@MainActor
final class TalkClips: ObservableObject {
    /// The clips found last, numbered from 1 as Ask reads them out.
    private(set) var found: [AudioPost] = []
    /// The same clips while they're on screen. The next question hides them, but "play it" still works.
    @Published private(set) var shown: [AudioPost] = []
    /// Plays a clip and closes the conversation.
    var onPlay: (AudioPost) -> Void = { _ in }

    private static let limit = 5

    func clear() { found = []; shown = [] }
    func hide() { shown = [] }

    /// Answers one request from Gemini.
    func run(_ name: String, _ args: [String: Any], relayPool: RelayPool, follows: Set<String>, blocked: Set<String>) async -> [String: Any] {
        switch name {
        case "find_clips":
            let query = String(((args["query"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(80))
            let following = (args["from"] as? String) == "following"
            let posts = await find(query, following: following, relayPool: relayPool, follows: follows, blocked: blocked)
            guard !Task.isCancelled else { return ["error": "cancelled"] }
            found = posts
            shown = posts
            if posts.isEmpty {
                return ["clips": [Any](), "note": following && follows.isEmpty ? "The person doesn't follow anyone yet." : "Nothing found."]
            }
            return ["clips": posts.enumerated().map { index, post in
                ["number": index + 1, "title": Self.title(post), "by": post.username, "seconds": post.duration, "posted": post.relativeTimestamp]
            }]
        case "play_clip":
            let number = (args["number"] as? NSNumber)?.intValue ?? 0
            guard found.indices.contains(number - 1) else { return ["error": "No clip with that number. Find clips first."] }
            onPlay(found[number - 1])
            return ["ok": true]
        default:
            return ["error": "Unknown"]
        }
    }

    static func title(_ post: AudioPost) -> String {
        let title = post.title.trimmingCharacters(in: .whitespacesAndNewlines)
        if !title.isEmpty { return String(title.prefix(140)) }
        let text = post.description.trimmingCharacters(in: .whitespacesAndNewlines)
        return text.isEmpty ? "Untitled clip" : String(text.prefix(140))
    }

    private func find(_ query: String, following: Bool, relayPool: RelayPool, follows: Set<String>, blocked: Set<String>) async -> [AudioPost] {
        let feed = FeedService(relayPool: relayPool)
        let words = Self.words(query)
        var posts: [AudioPost]
        if following {
            posts = await feed.fetchFollowingFeed(pubkeys: Array(follows), limit: words.isEmpty ? 20 : 100, allowVideo: false)
        } else {
            async let picks = feed.fetchMiniPicksFeed(limit: words.isEmpty ? 20 : 200)
            async let others = Self.search(words, feed)
            posts = await picks + others
        }
        var seen = Set<String>()
        posts = posts.filter { seen.insert($0.id).inserted && !blocked.contains($0.pubkey) && feed.isLikelyPlayable($0) }
        if words.isEmpty {
            posts.sort { $0.timestamp > $1.timestamp }
        } else {
            // The clips that match most of what was asked for, the newest first among equals.
            let scored = posts.map { (post: $0, score: Self.score($0, words)) }.filter { $0.score > 0 }
            posts = scored.sorted { ($0.score, $0.post.timestamp) > ($1.score, $1.post.timestamp) }.map(\.post)
        }
        posts = Array(posts.prefix(Self.limit))
        let profiles = await ProfileService(relayPool: relayPool).fetchProfiles(pubkeys: Array(Set(posts.map(\.pubkey))))
        let names = Dictionary(profiles.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        return posts.map { post in
            guard let profile = names[post.pubkey] else { return post }
            var named = post
            named.username = profile.displayName.flatMap { $0.isEmpty ? nil : $0 } ?? profile.username
            named.avatarUrl = profile.avatarUrl ?? post.avatarUrl
            named.lightningAddress = profile.lud16 ?? post.lightningAddress
            return named
        }
    }

    private static func search(_ words: [String], _ feed: FeedService) async -> [AudioPost] {
        await withTaskGroup(of: [AudioPost].self) { group in
            for word in words.prefix(3) {
                group.addTask { await feed.searchAudioPostsClientSide(query: word) }
                group.addTask { await feed.searchAudioPostsByHashtag(word) }
            }
            return await group.reduce(into: []) { $0 += $1 }
        }
    }

    private static let smallWords: Set<String> = ["the", "and", "for", "about", "with", "from", "some", "any", "clip", "clips", "audio", "new", "latest"]
    private static func words(_ query: String) -> [String] {
        let all = query.lowercased().split { !$0.isLetter && !$0.isNumber }.map(String.init)
        let useful = all.filter { $0.count > 1 && !smallWords.contains($0) }
        return useful
    }

    /// Whole words count, and so do word beginnings ("ferment" finds "fermentation").
    private static func score(_ post: AudioPost, _ words: [String]) -> Int {
        func tokens(_ text: String) -> [String] { text.lowercased().split { !$0.isLetter && !$0.isNumber }.map(String.init) }
        let title = tokens(post.title), rest = tokens(post.description) + post.tags.flatMap(tokens)
        return words.reduce(0) { sum, word in
            let starts = { (token: String) in token == word || (word.count > 3 && token.hasPrefix(word)) }
            return sum + (title.contains(where: starts) ? 3 : rest.contains(where: starts) ? 1 : 0)
        }
    }
}

/// How this version of the app works, sent with each conversation so Ask's help matches what's on screen.
enum TalkGuide {
    static let text = """
    This is the MiniPod iPhone app. The bar at the bottom has four tabs: Home, Chats, Ask, Profile.
    Home: public clips play one after another. Tap the feed's name at the top to switch between MiniPicks (clips picked by MiniPod), Follow (people you follow, and clips friends shared with you) and Global (everyone), or to choose topics and time. The magnifying glass at the top left searches people, clips and topics.
    Record a clip: on Home, tap the orange plus at the top right. Hold the mic to talk, or tap to start and tap to stop, up to 2 minutes, or upload an audio file. Listen back, add a title if you like, then choose who hears it: Everyone (public) or Friends (private, only people you picked). Then tap post or send.
    On a clip: heart to like, speech bubble for replies, arrows to repost, lightning to zap (send sats to the maker from a Lightning wallet), bookmark to save, and the share button. Reply answers with your voice. 1.0x changes the speed.
    Chats: private voice notes with one person or a group. Only the people in the chat can hear them. New chat starts one, Invite sends a link. Hold the button and talk, let go to send. Notes from people you don't follow wait in Requests.
    Profile: your clips, saved clips and drafts. Edit profile, Share and Friends are buttons there. Friends is the list of people who hear your Friends clips. Tap your name to switch or add an account. The bell shows notifications, the gear opens Settings.
    Settings: themes, account and key backup, notifications, Ask's voice and style and what it remembers, blocked people, relays, and delete account.
    Public clips can't be fully taken back once posted. Your account is a Nostr key: back it up in Settings, because nobody can recover it for you.
    """
}
