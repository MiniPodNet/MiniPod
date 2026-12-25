import Foundation
import UIKit

// MARK: - Core Nostr Event

struct NostrEvent: Codable, Identifiable, Equatable {
    let id: String
    let pubkey: String
    let created_at: Int
    let kind: Int
    let tags: [[String]]
    let content: String
    let sig: String

    static func == (lhs: NostrEvent, rhs: NostrEvent) -> Bool { lhs.id == rhs.id }
}

// MARK: - Audio length

/// How long a clip or note says it is. The sender writes this, so anything impossible is ignored
/// and the real length is read from the audio instead.
enum AudioLength {
    private static let longest = 7 * 24 * 60 * 60

    static func seconds(_ text: String) -> Int? {
        guard let value = Double(text), value > 0, value <= Double(longest) else { return nil }
        return Int(value)
    }
}

// MARK: - Unsigned Event (before signing)

struct UnsignedEvent {
    let pubkey: String
    let created_at: Int
    let kind: Int
    let tags: [[String]]
    let content: String

    /// Serialized per NIP-01 for ID/signing.
    /// Escapes exactly the seven characters the spec mandates (and no others) so that
    /// the resulting id is byte-identical across clients/relays.
    func serialized() -> String {
        let tagsJSON = tags.map { tag in
            "[\(tag.map { "\"\(Self.escape($0))\"" }.joined(separator: ","))]"
        }.joined(separator: ",")
        return "[0,\"\(pubkey)\",\(created_at),\(kind),[\(tagsJSON)],\"\(Self.escape(content))\"]"
    }

    /// NIP-01 canonical string escaping: `"` `\` and the control characters
    /// `\n \r \t \b \f`. No other characters are escaped.
    static func escape(_ s: String) -> String {
        s.replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
            .replacingOccurrences(of: "\n", with: "\\n")
            .replacingOccurrences(of: "\r", with: "\\r")
            .replacingOccurrences(of: "\t", with: "\\t")
            .replacingOccurrences(of: "\u{08}", with: "\\b")
            .replacingOccurrences(of: "\u{0C}", with: "\\f")
    }
}

// MARK: - Nostr Filter (for REQ subscriptions)

struct NostrFilter: Codable {
    var ids: [String]?
    var authors: [String]?
    var kinds: [Int]?
    var since: Int?
    var until: Int?
    var limit: Int?
    var e: [String]?       // #e tag filter
    var p: [String]?       // #p tag filter
    var d: [String]?       // #d tag filter (NIP-51 parameterized lists)
    var t: [String]?       // #t hashtag filter
    var search: String?    // NIP-50 full-text search (relay.nostr.band etc.)

    enum CodingKeys: String, CodingKey {
        case ids, authors, kinds, since, until, limit, search
        case e = "#e"
        case p = "#p"
        case d = "#d"
        case t = "#t"
    }

    init(
        ids: [String]? = nil,
        authors: [String]? = nil,
        kinds: [Int]? = nil,
        since: Int? = nil,
        until: Int? = nil,
        limit: Int? = nil,
        e: [String]? = nil,
        p: [String]? = nil,
        d: [String]? = nil,
        search: String? = nil
    ) {
        self.ids = ids
        self.authors = authors
        self.kinds = kinds
        self.since = since
        self.until = until
        self.limit = limit
        self.e = e
        self.p = p
        self.d = d
        self.search = search
    }

    /// Whether `event` is what this filter asked for. Relays are untrusted: one can answer with
    /// someone else's event or another kind, whose signature is just as valid.
    func matches(_ event: NostrEvent) -> Bool {
        if let ids, !ids.contains(event.id) { return false }
        if let authors, !authors.contains(event.pubkey) { return false }
        if let kinds, !kinds.contains(event.kind) { return false }
        if let since, event.created_at < since { return false }
        if let until, event.created_at > until { return false }
        func tagged(_ name: String, _ wanted: [String]?, ignoringCase: Bool = false) -> Bool {
            guard let wanted else { return true }
            let wantedSet = Set(ignoringCase ? wanted.map { $0.lowercased() } : wanted)
            return event.tags.contains { $0.count > 1 && $0[0] == name && wantedSet.contains(ignoringCase ? $0[1].lowercased() : $0[1]) }
        }
        return tagged("e", e) && tagged("p", p) && tagged("d", d) && tagged("t", t, ignoringCase: true)
    }
}

extension Array where Element == NostrFilter {
    func match(_ event: NostrEvent) -> Bool { contains { $0.matches(event) } }
}

// MARK: - Event Kind Constants

enum NostrKind {
    static let metadata = 0
    static let textNote = 1
    static let contactList = 3
    /// NIP-51 follow set (parameterized); MiniPod keeps private follows in one.
    static let followSet = 30000
    static let repost = 6
    /// Reposts of anything but a text note (NIP-18), such as voice clips.
    static let genericRepost = 16
    static let reaction = 7
    static let zapReceipt = 9735
    static let audioPost = 1222
    static let voiceComment = 31338
    static let bookmarkList = 10003
    static let bookmarkSet = 30003
    static let primalUserStats = 30382  // NIP-85 user statistics published by Primal
    static let blossomServerList = 10063
    static let blossomAuth = 24242
}

// MARK: - Primal Config

enum PrimalConfig {
    /// Primal's pubkey that publishes NIP-85 kind 30382 user stats on relay.primal.net.
    static let statsPubkey = "532d830dffe09c13e75e8b145c825718fc678a4f2a38eed97e1a07869de8e20f"
}

// MARK: - Primal User Stats (NIP-85)

struct PrimalUserStats {
    let followersCount: Int
    let followingCount: Int
    let noteCount: Int
}

// MARK: - Custom Feed Config

enum CustomFeedConfig {
    /// Pubkeys (64-char hex) whose audio posts make up the "Custom" feed tab.
    /// Currently a single curated channel; extend this array to add more.
    static let authorPubkeys: [String] = [
        // npub1f4uyypghstsd8l4sxng4ptwzk6awfm3mf9ux0yallfrgkm6mj6es50r407
        "4d7842051782e0d3feb034d150adc2b6bae4ee3b49786793bffa468b6f5b96b3"
    ]
}

// MARK: - MiniPicks Curation Config

enum MiniPicksConfig {
    /// 64-char hex pubkey of the curator whose own audio posts make up MiniPicks. If this is
    /// empty, the tab falls back to recent titled audio posts.
    // npub1mf3ht0g8z0utdu0wkk5wm9cxa8mj0hca20tvssfvs5sse6pvccps62vkep
    static let ownerPubkey: String = {
        #if DEBUG
        // Development only: `-mpPicksOwner <hex>` tries approving clips with a test account.
        let arguments = ProcessInfo.processInfo.arguments
        if let i = arguments.firstIndex(of: "-mpPicksOwner"), let test = arguments[safe: i + 1] { return test }
        #endif
        return "da6375bd0713f8b6f1eeb5a8ed9706e9f727df1d53d6c8412c85210ce82cc603"
    }()

    /// Relays that hold the curator's clips. The app always connects to these, even when the
    /// user has chosen their own relays, so the default feed can't silently go empty.
    /// NoorNode used to host them but was emptied in 2026. They're kept on several relays so
    /// one relay going down (or missing newer clips, as relay.nostr.net did) can't empty it.
    static let relays = ["wss://relay.nostr.net", "wss://relay.ditto.pub", "wss://relay.primal.net", "wss://nos.lol"]
}

// MARK: - Shareable Clip Links

/// Builds https://minipod.net/clip/<nevent> URLs — the shareable web player
/// page for a clip. The web player resolves the nevent's relay hints, so links
/// stay playable even for events outside the default relay set.
enum ClipLink {
    static let base = "https://minipod.net/clip/"

    static func url(for post: AudioPost, relayHints: [String]) -> URL? {
        // The relays that hold the most audio first, so the web player finds the clip even when
        // it isn't on this listener's own relays.
        var seen = Set<String>()
        let hints = Array((MiniPicksConfig.relays + relayHints).filter { seen.insert($0).inserted }.prefix(4))
        let identifier: String
        if let nevent = try? NIP19.encodeEvent(
            hexId: post.id,
            relays: hints,
            authorHex: post.pubkey,
            kind: post.nostrEvent?.kind ?? 1222
        ) {
            identifier = nevent
        } else if let note = try? NIP19.encodeNote(hexId: post.id) {
            identifier = note
        } else {
            identifier = post.id
        }
        return URL(string: base + identifier)
    }

    /// The short link, or the long one when the website can't be asked.
    static func short(for post: AudioPost, relayHints: [String]) async -> URL? {
        var seen = Set<String>()
        let hints = Array((MiniPicksConfig.relays + relayHints).filter { seen.insert($0).inserted }.prefix(4))
        return await ShortLinks.clip(id: post.id, author: post.pubkey, kind: post.nostrEvent?.kind ?? 1222, relays: hints,
                                     long: url(for: post, relayHints: relayHints))
    }

    @MainActor static func share(_ post: AudioPost, relayHints: [String]) {
        Task {
            guard let url = await short(for: post, relayHints: relayHints) else { return }
            ShareSheet.present(UIActivityViewController(activityItems: [url], applicationActivities: nil))
        }
    }

    @MainActor static func copy(_ post: AudioPost, relayHints: [String], done: @escaping () -> Void) {
        Task {
            guard let url = await short(for: post, relayHints: relayHints) else { return }
            UIPasteboard.general.url = url
            done()
        }
    }
}

/// A minipod.net link opened in the app: a short one, or /clip/<nevent, note or hex id> or /u/<npub>.
enum AppLink: Equatable {
    case clip(id: String)
    /// Their own invite: opens a chat with them.
    case person(pubkey: String)
    /// Their page, shared by anyone.
    case profile(pubkey: String)
    /// /c, /p, /n or /g: what it's for has to be asked for first (docs/invites.md).
    case short(ShortLink)
    /// A voice note or group from a short link, opened and checked.
    case invite(InviteLink)

    init?(url: URL) {
        if let short = ShortLink(url: url) { self = .short(short); return }
        guard let host = url.host?.lowercased() else { return nil }
        var parts = url.pathComponents.filter { $0 != "/" }
        // minipod://u/<npub>: the "I have MiniPod" button on the invite page. The first part is the host there.
        if url.scheme?.lowercased() == "minipod" {
            parts.insert(host, at: 0)
        } else if host != "minipod.net" && host != "www.minipod.net" {
            return nil
        }
        guard parts.count == 2 else { return nil }
        let value = parts[1].trimmingCharacters(in: .whitespaces)
        switch parts[0] {
        case "clip":
            guard let id = Self.eventId(value) else { return nil }
            self = .clip(id: id)
        case "u":
            guard let decoded = try? NIP19.decode(value), decoded.hrp == "npub", decoded.hex.count == 64 else { return nil }
            self = ShortLink.isProfile(url) ? .profile(pubkey: decoded.hex) : .person(pubkey: decoded.hex)
        default:
            return nil
        }
    }

    /// The first MiniPod link in some pasted text.
    init?(in text: String) {
        let found = text.split(whereSeparator: \.isWhitespace).lazy.compactMap { URL(string: String($0)).flatMap { AppLink(url: $0) } }.first
        guard let found else { return nil }
        self = found
    }

    private static func eventId(_ value: String) -> String? {
        if value.count == 64, value.allSatisfy(\.isHexDigit) { return value.lowercased() }
        guard let decoded = try? NIP19.decode(value) else { return nil }
        switch decoded.hrp {
        case "note":
            return decoded.hex.count == 64 ? decoded.hex : nil
        case "nevent":
            // TLV: the event id is entry type 0, 32 bytes long, and comes first.
            guard decoded.hex.hasPrefix("0020"), decoded.hex.count >= 68 else { return nil }
            return String(decoded.hex.dropFirst(4).prefix(64))
        default:
            return nil
        }
    }
}

// MARK: - Default Relays

enum DefaultRelays {
    static let urls: [String] = [
        // Six relays run by six different operators, so no single relay holds everything a
        // user publishes or reads. Checked 2026-11-09 for speed and voice-post (kind 1222)
        // coverage: relay.ditto.pub and nos.lol held the most recent clips. relay.nostr.net
        // holds the MiniPicks archive. relay.nostr.band and relay.snort.social were dropped:
        // neither accepts connections any more.
        "wss://relay.nostr.net",
        "wss://relay.primal.net",
        "wss://relay.damus.io",
        "wss://nos.lol",
        "wss://relay.ditto.pub",
        "wss://nostr.mom"
    ]

    /// Relays that no longer accept connections. They're removed from saved relay lists so the
    /// app stops retrying them in the background.
    static let dead: Set<String> = [
        "wss://relay.nostr.band",
        "wss://relay.snort.social",
        "wss://relay.twominutes.app"
    ]
}
