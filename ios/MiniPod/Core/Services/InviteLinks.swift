import CryptoKit
import Foundation

/// What a private short link carries: a voice note or a group (docs/invites.md). The same on Android
/// and the web.
struct InviteLink: Equatable {
    struct Group: Equatable { let id: String; let name: String }
    struct Note: Equatable, Codable {
        let sha256: String
        let keyHex: String
        let nonceHex: String
        let duration: Int
        let origin: String
    }

    /// Who made it (hex).
    let from: String
    /// 8 random bytes as hex: answers name it.
    let id: String
    var group: Group?
    var note: Note?

    static let inviteTag = "minipod-invite"
    static let joinTag = "minipod-join"
    /// "I just joined MiniPod from your link": an empty message, shown as a card, never as a chat.
    static let joinedTag = "minipod-joined"
    /// How long a voice note's link works. A group's works until it's switched off.
    static let days = 7

    // MARK: As bytes

    var bytes: Data {
        var bytes: [UInt8] = [1]
        bytes += (try? NIP19.hexToBytes(id)) ?? []
        bytes.append((group != nil ? 1 : 0) | (note != nil ? 2 : 0))
        if let group {
            bytes += (try? NIP19.hexToBytes(group.id.replacingOccurrences(of: "-", with: ""))) ?? []
            let name = Self.shortText(group.name, max: 60)
            bytes.append(UInt8(name.count)); bytes += name
        }
        if let note {
            for hex in [note.sha256, note.keyHex, note.nonceHex] {
                let part: [UInt8] = (try? NIP19.hexToBytes(hex)) ?? []
                bytes += part
            }
            let d = max(0, min(65535, note.duration))
            bytes += [UInt8(d >> 8), UInt8(d & 255)]
            let origin = Self.shortText(note.origin, max: 120)
            bytes.append(UInt8(origin.count)); bytes += origin
        }
        return Data(bytes)
    }

    /// UTF-8, cut on a whole character so it fits.
    private static func shortText(_ text: String, max: Int) -> [UInt8] {
        var text = text
        while text.utf8.count > max { text.removeLast() }
        return Array(text.utf8)
    }

    /// Nil if it's broken or a newer version.
    init?(from: String, data: Data) {
        let b = [UInt8](data)
        var at = 0
        func take(_ n: Int) -> [UInt8]? { guard at + n <= b.count else { return nil }; defer { at += n }; return Array(b[at..<at + n]) }
        guard take(1) == [1], let id = take(8), let flags = take(1)?.first else { return nil }
        self.from = from
        self.id = NIP19.bytesToHex(id)
        if flags & 1 != 0 {
            guard let raw = take(16), let length = take(1)?.first, let name = take(Int(length)) else { return nil }
            let h = NIP19.bytesToHex(raw)
            let uuid = [h.prefix(8), h.dropFirst(8).prefix(4), h.dropFirst(12).prefix(4), h.dropFirst(16).prefix(4), h.dropFirst(20)].map(String.init).joined(separator: "-")
            let shown = Self.plain(String(decoding: name, as: UTF8.self))
            group = Group(id: uuid, name: shown.isEmpty ? "Group" : shown)
        }
        if flags & 2 != 0 {
            guard let sha = take(32), let key = take(32), let nonce = take(12), let d = take(2),
                  let length = take(1)?.first, let origin = take(Int(length)) else { return nil }
            note = Note(sha256: NIP19.bytesToHex(sha), keyHex: NIP19.bytesToHex(key), nonceHex: NIP19.bytesToHex(nonce),
                        duration: Int(d[0]) << 8 | Int(d[1]), origin: String(decoding: origin, as: UTF8.self))
        }
    }

    /// Without characters that are invisible or turn text around: they can make a name read as another.
    private static func plain(_ text: String) -> String {
        String(String.UnicodeScalarView(text.unicodeScalars.filter {
            switch $0.properties.generalCategory { case .control, .format, .lineSeparator, .paragraphSeparator: return false; default: return true }
        })).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    init(from: String, id: String, group: Group? = nil, note: Note? = nil) {
        self.from = from; self.id = id; self.group = group; self.note = note
    }

    /// The note as a file to download. Only the usual private-note servers are ever asked: a link could
    /// name any address, and just asking there would tell its owner where you are.
    static func file(_ note: Note) -> NIP17.FileReference {
        let servers = BlossomServers.privateNotes.filter { $0 == note.origin } + BlossomServers.privateNotes.filter { $0 != note.origin }
        return NIP17.FileReference(url: "\(servers[0])/\(note.sha256)", mimeType: "audio/mp4", keyHex: note.keyHex, nonceHex: note.nonceHex,
                                   sha256: note.sha256, durationSeconds: note.duration > 0 ? note.duration : nil,
                                   fallbackURLs: servers.dropFirst().map { "\($0)/\(note.sha256)" })
    }
}

// MARK: - Short links

/// minipod.net/c/… clip, /p/… person (?profile: their page, shared by anyone, not their own invite), /n/…#key voice note, /g/…#key group. For the private ones the
/// website only keeps a locked copy: the key is after the #, which is never sent anywhere. Each is
/// signed by whoever made it, and that's checked here, not only by the website.
struct ShortLink: Equatable {
    enum Kind: String { case clip = "c", person = "p", note = "n", group = "g" }
    let kind: Kind
    let code: String
    var key: String?
    var profile = false

    var isPrivate: Bool { kind == .note || kind == .group }
    var url: URL { URL(string: "https://minipod.net/\(kind.rawValue)/\(code)" + (profile ? "?profile" : "") + (key.map { "#" + $0 } ?? ""))! }

    static func isProfile(_ url: URL) -> Bool {
        URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.contains { $0.name == "profile" } == true
    }

    init(kind: Kind, code: String, key: String? = nil) { self.kind = kind; self.code = code; self.key = key }

    /// https://minipod.net/n/<code>#<key>, or minipod://n/<code>/<key> from the page's "Open it" button.
    init?(url: URL) {
        let scheme = url.scheme?.lowercased(), host = url.host?.lowercased() ?? ""
        var parts = url.pathComponents.filter { $0 != "/" }
        if scheme == "minipod" { parts.insert(host, at: 0) } else if scheme != "https" || (host != "minipod.net" && host != "www.minipod.net") { return nil }
        guard parts.count == 2 || (parts.count == 3 && scheme == "minipod"), let kind = Kind(rawValue: parts[0]),
              parts[1].range(of: "^[0-9A-Za-z]{11}$", options: .regularExpression) != nil else { return nil }
        self.kind = kind
        code = parts[1]
        profile = kind == .person && Self.isProfile(url)
        guard kind == .note || kind == .group else { return }
        let found = parts.count == 3 ? parts[2] : String((url.fragment ?? "").prefix(22))
        key = found.range(of: "^[A-Za-z0-9_-]{22}$", options: .regularExpression) != nil ? found : nil
    }
}

enum ShortLinks {
    enum Trouble: LocalizedError {
        case closed, broken, offline
        var errorDescription: String? {
            switch self {
            case .closed: return "This link has ended. Ask for a new one."
            case .broken: return "This link is broken or incomplete. Ask for a new one."
            case .offline: return "Couldn't open the link. Check your connection and try again."
            }
        }
    }

    private static let site = "https://minipod.net/api/links"
    private static var server: String {
        #if DEBUG
        // Development only: `-mpLinkServer http://localhost:8099` uses a server on this Mac.
        let args = ProcessInfo.processInfo.arguments
        if let i = args.firstIndex(of: "-mpLinkServer"), i + 1 < args.count { return args[i + 1] + "/api/links" }
        #endif
        return site
    }
    /// Nothing about links is kept on disk, and no cookies.
    private static let session = URLSession(configuration: .ephemeral)

    private static func ask(_ path: String = "", method: String = "GET", body: [String: Any]? = nil, timeout: TimeInterval = 10) async throws -> (Int, [String: Any]) {
        guard let url = URL(string: server + path) else { throw Trouble.broken }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method
        if let body {
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        guard let (data, response) = try? await session.data(for: request), let http = response as? HTTPURLResponse else { throw Trouble.offline }
        return (http.statusCode, (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:])
    }

    private static func read(_ code: String) async throws -> [String: Any] {
        let (status, found) = try await ask("/" + code)
        switch status {
        case 200: return found
        case 410: throw Trouble.closed
        case 404: throw Trouble.broken
        default: throw Trouble.offline
        }
    }

    private static func create(_ body: [String: Any], timeout: TimeInterval = 10) async throws -> String {
        let (status, made) = try await ask(method: "POST", body: body, timeout: timeout)
        guard status == 201 || status == 200, let code = made["code"] as? String,
              code.range(of: "^[0-9A-Za-z]{11}$", options: .regularExpression) != nil else { throw Trouble.offline }
        return code
    }

    // MARK: Public

    private static let knownKey = "minipod.shortLinks"
    /// Kept here once made; the long link when the website can't be asked.
    private static func link(_ kind: ShortLink.Kind, _ name: String, body: [String: Any], long: URL?) async -> URL? {
        var known = UserDefaults.standard.dictionary(forKey: knownKey) as? [String: String] ?? [:]
        let id = kind.rawValue + name
        if let code = known[id] { return ShortLink(kind: kind, code: code).url }
        guard let code = try? await create(body, timeout: 2.5) else { return long }
        if known.count >= 300 { known = [:] }
        known[id] = code
        UserDefaults.standard.set(known, forKey: knownKey)
        return ShortLink(kind: kind, code: code).url
    }

    static func clip(id: String, author: String, kind: Int, relays: [String], long: URL?) async -> URL? {
        await link(.clip, id, body: ["kind": "c", "id": id, "author": author, "eventKind": kind, "relays": relays], long: long)
    }
    static func person(_ pubkey: String) async -> URL? {
        let long = (try? NIP19.encodePubkey(hexPubkey: pubkey)).flatMap { URL(string: "https://minipod.net/u/" + $0) }
        return await link(.person, pubkey, body: ["kind": "p", "pubkey": pubkey], long: long)
    }

    /// For sharing someone else: it opens their page. Nobody is told they were invited, or that someone joined.
    static func profile(_ pubkey: String) async -> URL? {
        await person(pubkey).flatMap { URL(string: $0.absoluteString + "?profile") }
    }

    private static func hex64(_ value: Any?) -> String? {
        guard let text = value as? String, text.range(of: "^[0-9a-f]{64}$", options: .regularExpression) != nil else { return nil }
        return text
    }
    static func openClip(_ code: String) async throws -> String {
        let found = try await read(code)
        guard found["kind"] as? String == "c", let id = hex64(found["id"]) else { throw Trouble.broken }
        return id
    }
    static func openPerson(_ code: String) async throws -> String {
        let found = try await read(code)
        guard found["kind"] as? String == "p", let pubkey = hex64(found["pubkey"]) else { throw Trouble.broken }
        return pubkey
    }

    // MARK: Private

    private static func sha(_ text: String) -> String { NIP19.bytesToHex(Array(SHA256.hash(data: Data(text.utf8)))) }
    private static func context(_ kind: String, _ pubkey: String) -> Data { Data("minipod-link:\(kind):\(pubkey)".utf8) }
    static func base64url(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
    static func data(base64url text: String) -> Data? {
        let plain = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        return Data(base64Encoded: plain + String(repeating: "=", count: (4 - plain.count % 4) % 4))
    }

    /// Locks the contents with a new key, signs, and leaves the locked copy with the website.
    /// `off` is the secret that ends the link; only this phone has it.
    static func make(_ invite: InviteLink, signer: EventSigner) async throws -> (link: ShortLink, off: String) {
        let kind: ShortLink.Kind = invite.group != nil ? .group : .note
        let key = SymmetricKey(size: .bits128)
        let sealed = try AES.GCM.seal(invite.bytes, using: key, authenticating: context(kind.rawValue, signer.publicKey))
        guard let combined = sealed.combined else { throw Trouble.broken }
        let body = base64url(combined)
        let off = NIP19.bytesToHex((0..<32).map { _ in UInt8.random(in: 0...255) }), offHash = sha(off)
        let auth = try await signer.sign(event: UnsignedEvent(pubkey: signer.publicKey, created_at: Int(Date().timeIntervalSince1970), kind: 27235,
                                                              tags: [["u", site], ["method", "POST"], ["payload", sha("\(kind.rawValue).\(body).\(offHash)")]], content: ""))
        let signed = try JSONSerialization.jsonObject(with: JSONEncoder().encode(auth))
        let code = try await create(["kind": kind.rawValue, "body": body, "off": offHash, "auth": signed])
        return (ShortLink(kind: kind, code: code, key: base64url(key.withUnsafeBytes { Data($0) })), off)
    }

    /// What's inside and who really made it.
    static func open(_ link: ShortLink) async throws -> InviteLink {
        guard let text = link.key, let key = data(base64url: text), key.count == 16 else { throw Trouble.broken }
        return try unlock(try await read(link.code), kind: link.kind, key: key)
    }

    static func unlock(_ found: [String: Any], kind: ShortLink.Kind, key: Data) throws -> InviteLink {
        guard found["kind"] as? String == kind.rawValue, let body = found["body"] as? String, let off = found["off"] as? String,
              let raw = found["auth"] as? [String: Any], let json = try? JSONSerialization.data(withJSONObject: raw),
              let auth = try? JSONDecoder().decode(NostrEvent.self, from: json),
              auth.kind == 27235, auth.isValid() else { throw Trouble.broken }
        func tag(_ name: String) -> String? {
            let all = auth.tags.filter { $0.first == name }
            return all.count == 1 && all[0].count > 1 ? all[0][1] : nil
        }
        guard tag("u") == site, tag("payload") == sha("\(kind.rawValue).\(body).\(off)"),
              let locked = data(base64url: body), let box = try? AES.GCM.SealedBox(combined: locked),
              let contents = try? AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: context(kind.rawValue, auth.pubkey)),
              let invite = InviteLink(from: auth.pubkey, data: contents),
              kind == .group ? invite.group != nil : (invite.note != nil && invite.group == nil) else { throw Trouble.broken }
        return invite
    }

    /// Ends a link for good. True once the website has removed it (or no longer has it).
    static func close(_ code: String, off: String) async -> Bool {
        guard let (status, _) = try? await ask("/" + code, method: "DELETE", body: ["key": off]) else { return false }
        return status == 204 || status == 404 || status == 410
    }
}

/// Links made on this phone, per account, and one opened before there was an account.
enum InviteBook {
    struct Made: Codable, Equatable, Identifiable {
        let id: String
        /// The group's id here.
        var group: String?
        /// The group id the link carries: made for the link, so it says nothing about the group.
        var ref: String?
        let createdAt: Int
        var note: InviteLink.Note?
        let url: String
        let code: String
        /// Ends it on the website.
        let offKey: String
        /// The one-time key its file was stored with: deletes the file if nobody answers.
        var fileKey: String?
        var off = false
        var answered = false
        /// The website (and the file servers) have been told.
        var tidied = false

        /// A note's link lasts 7 days, a group's until it's switched off.
        var isOver: Bool { off || (group == nil && age >= InviteLink.days * 86400) }
        fileprivate var age: Int { Int(Date().timeIntervalSince1970) - createdAt }
        var daysLeft: Int { max(1, InviteLink.days - age / 86400) }
        /// What the message it goes in says.
        func message(group name: String? = nil) -> String {
            name.map { "Join my group “\($0)” on MiniPod: \(url)" } ?? "I sent you a voice note on MiniPod: \(url)"
        }
    }

    private static func key(_ me: String) -> String { "minipod.invites." + me.prefix(16) }

    private static func all(_ me: String) -> [Made] {
        guard let data = UserDefaults.standard.data(forKey: key(me)) else { return [] }
        return (try? JSONDecoder().decode([Made].self, from: data)) ?? []
    }
    private static func save(_ list: [Made], _ me: String) {
        UserDefaults.standard.set(try? JSONEncoder().encode(list), forKey: key(me))
    }
    private static func change(_ me: String, _ edit: (inout Made) -> Void) {
        save(all(me).map { var m = $0; edit(&m); return m }, me)
    }

    static func add(_ made: Made, _ me: String) {
        save(all(me).filter { !($0.isOver && $0.tidied) || $0.age < 30 * 86400 } + [made], me)
    }

    /// One this phone made and still working.
    static func working(_ me: String, id: String) -> Made? { all(me).first { $0.id == id && !$0.isOver } }
    static func groupLink(_ me: String, group: String) -> Made? { all(me).last { $0.group == group && !$0.isOver } }
    /// Voice-note links nobody has answered yet, newest first.
    static func waitingNotes(_ me: String) -> [Made] { all(me).filter { $0.group == nil && !$0.isOver }.sorted { $0.createdAt > $1.createdAt } }

    /// Stops this group's links. Answers are ignored from now on, even before the website hears.
    static func switchOff(_ me: String, group: String) {
        change(me) { if $0.group == group { $0.off = true } }
        Task { await tidy(me) }
    }
    static func stop(_ me: String, id: String, answered: Bool = false) {
        change(me) { if $0.id == id { $0.off = true; $0.answered = answered || $0.answered } }
        Task { await tidy(me) }
    }

    @MainActor private static var tidying = false
    /// Ends finished links on the website, and deletes the files of notes nobody answered. What
    /// couldn't be reached is tried again next time. (An answered note stays: both have it in their chat.)
    @MainActor static func tidy(_ me: String) async {
        guard !tidying, !me.isEmpty else { return }
        tidying = true
        defer { tidying = false }
        while let m = all(me).first(where: { $0.isOver && !$0.tidied }) {
            guard await ShortLinks.close(m.code, off: m.offKey) else { return }
            if let note = m.note, let fileKey = m.fileKey, !m.answered { await BlossomUploader.deletePrivateNote(sha256: note.sha256, keyHex: fileKey) }
            change(me) { if $0.id == m.id { $0.tidied = true; $0.fileKey = nil } }
        }
    }

    // MARK: Waiting for an account

    private static let pendingKey = "minipod.pendingInvite"
    /// Kept (for as long as a note's link lasts) so closing MiniPod before signing up doesn't lose it.
    static var pending: URL? {
        get {
            guard let kept = UserDefaults.standard.dictionary(forKey: pendingKey), let at = kept["at"] as? Double, let link = kept["link"] as? String,
                  Date().timeIntervalSince1970 - at < Double(InviteLink.days * 86400) else { return nil }
            return URL(string: link)
        }
        set {
            guard let newValue else { UserDefaults.standard.removeObject(forKey: pendingKey); return }
            UserDefaults.standard.set(["link": newValue.absoluteString, "at": Date().timeIntervalSince1970] as [String: Any], forKey: pendingKey)
        }
    }

    // MARK: A new person's first clip

    /// The account that was just made here and hasn't posted: after its first clip, sharing is offered once.
    static var newAccount: String? {
        get { UserDefaults.standard.string(forKey: "minipod.newAccount") }
        set { UserDefaults.standard.set(newValue, forKey: "minipod.newAccount") }
    }
}
