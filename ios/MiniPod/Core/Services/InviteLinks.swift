import Foundation

/// Invite links: https://minipod.net/i/<npub>#<secret>. The format is in docs/invites.md and is the
/// same on Android and the web. Everything private is after the #, which never reaches a server.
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
    /// How long a link keeps working for the person who made it.
    static let days = 7

    var url: URL? {
        guard let npub = try? NIP19.encodePubkey(hexPubkey: from) else { return nil }
        return URL(string: "https://minipod.net/i/\(npub)#\(secret)")
    }

    /// What the link says, in the message it goes in.
    var message: String {
        let link = url?.absoluteString ?? ""
        if let group { return "Join my group “\(group.name)” on MiniPod: \(link)" }
        return note != nil ? "I sent you a voice note on MiniPod. Tap to listen: \(link)" : "Talk with me on MiniPod: \(link)"
    }

    // MARK: The secret

    var secret: String {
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
        return Data(bytes).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    /// UTF-8, cut on a whole character so it fits.
    private static func shortText(_ text: String, max: Int) -> [UInt8] {
        var text = text
        while text.utf8.count > max { text.removeLast() }
        return Array(text.utf8)
    }

    /// Reads a minipod.net/i/… link (or minipod://i/…). Nil if it isn't one or is broken.
    init?(url: URL) {
        let scheme = url.scheme?.lowercased(), host = url.host?.lowercased() ?? ""
        var parts = url.pathComponents.filter { $0 != "/" }
        if scheme == "minipod" { parts.insert(host, at: 0) } else if host != "minipod.net" && host != "www.minipod.net" { return nil }
        guard parts.count == 2, parts[0] == "i",
              let decoded = try? NIP19.decode(parts[1]), decoded.hrp == "npub", decoded.hex.count == 64,
              var text = url.fragment, !text.isEmpty else { return nil }
        text = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        text += String(repeating: "=", count: (4 - text.count % 4) % 4)
        guard let data = Data(base64Encoded: text) else { return nil }
        let b = [UInt8](data)
        var at = 0
        func take(_ n: Int) -> [UInt8]? { guard at + n <= b.count else { return nil }; defer { at += n }; return Array(b[at..<at + n]) }
        guard take(1) == [1], let id = take(8), let flags = take(1)?.first else { return nil }
        self.from = decoded.hex
        self.id = NIP19.bytesToHex(id)
        if flags & 1 != 0 {
            guard let raw = take(16), let length = take(1)?.first, let name = take(Int(length)) else { return nil }
            let h = NIP19.bytesToHex(raw)
            let uuid = [h.prefix(8), h.dropFirst(8).prefix(4), h.dropFirst(12).prefix(4), h.dropFirst(16).prefix(4), h.dropFirst(20)].map(String.init).joined(separator: "-")
            let shown = String(decoding: name, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
            group = Group(id: uuid, name: shown.isEmpty ? "Group" : shown)
        }
        if flags & 2 != 0 {
            guard let sha = take(32), let key = take(32), let nonce = take(12), let d = take(2),
                  let length = take(1)?.first, let origin = take(Int(length)) else { return nil }
            let site = String(decoding: origin, as: UTF8.self)
            // Only a plain https server; anything else, and the note is left out.
            if site.range(of: #"^https://[A-Za-z0-9.-]+(:\d+)?$"#, options: .regularExpression) != nil {
                note = Note(sha256: NIP19.bytesToHex(sha), keyHex: NIP19.bytesToHex(key), nonceHex: NIP19.bytesToHex(nonce),
                            duration: Int(d[0]) << 8 | Int(d[1]), origin: site)
            }
        }
    }

    init(from: String, id: String, group: Group? = nil, note: Note? = nil) {
        self.from = from; self.id = id; self.group = group; self.note = note
    }

    /// The note as a file to download: the server in the link first, then the usual ones (files are
    /// stored under their fingerprint, so any of them may have it).
    static func file(_ note: Note) -> NIP17.FileReference {
        let servers = [note.origin] + BlossomServers.privateNotes.filter { $0 != note.origin }
        return NIP17.FileReference(url: "\(servers[0])/\(note.sha256)", mimeType: "audio/mp4", keyHex: note.keyHex, nonceHex: note.nonceHex,
                                   sha256: note.sha256, durationSeconds: note.duration > 0 ? note.duration : nil,
                                   fallbackURLs: servers.dropFirst().map { "\($0)/\(note.sha256)" })
    }
}

/// Invites made on this phone, per account, and an invite opened before there was an account.
enum InviteBook {
    struct Made: Codable, Equatable {
        let id: String
        /// The group's id here (it changes if the group moves to Marmot).
        var group: String?
        /// The group id the link carries: made for the link, so it says nothing about the group.
        var ref: String?
        let createdAt: Int
        var off = false
        var note: InviteLink.Note?
    }

    private static func key(_ me: String) -> String { "minipod.invites." + me.prefix(16) }

    static func all(_ me: String) -> [Made] {
        guard let data = UserDefaults.standard.data(forKey: key(me)) else { return [] }
        return (try? JSONDecoder().decode([Made].self, from: data)) ?? []
    }

    private static func save(_ list: [Made], _ me: String) {
        UserDefaults.standard.set(try? JSONEncoder().encode(list), forKey: key(me))
    }

    static func add(_ made: Made, _ me: String) {
        let now = Int(Date().timeIntervalSince1970)
        save(all(me).filter { now - $0.createdAt < InviteLink.days * 86400 * 4 } + [made], me)
    }

    /// One this phone made, still within its 7 days and not switched off.
    static func working(_ me: String, id: String) -> Made? {
        let now = Int(Date().timeIntervalSince1970)
        return all(me).first { $0.id == id && !$0.off && now - $0.createdAt < InviteLink.days * 86400 }
    }

    static func groupLinks(_ me: String, group: String) -> [Made] {
        all(me).filter { $0.group == group && working(me, id: $0.id) != nil }
    }

    static func switchOff(_ me: String, group: String) {
        save(all(me).map { var m = $0; if m.group == group { m.off = true }; return m }, me)
    }

    static func move(_ me: String, from: String, to: String) {
        save(all(me).map { var m = $0; if m.group == from { m.group = to }; return m }, me)
    }

    // MARK: Waiting for an account

    private static let pendingKey = "minipod.pendingInvite"
    static var pending: String? {
        get { UserDefaults.standard.string(forKey: pendingKey) }
        set { UserDefaults.standard.set(newValue, forKey: pendingKey) }
    }
}
