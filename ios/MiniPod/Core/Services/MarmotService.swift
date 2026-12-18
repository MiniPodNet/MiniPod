import Foundation
import os

// MARK: - Marmot (White Noise) chats
// Marmot is MLS over Nostr, the protocol White Noise uses. It runs behind the normal Chats:
// nothing here has its own screen. Chats and notes come out as NIP17.Messages with
// `via = .marmot`, so the Chats page shows them like any other, and PrivateChatStore decides
// per person which way a note goes (Marmot when they have it, NIP-17 otherwise).
//
// The account is the user's own MiniPod key, through an external signer: MarmotKit asks MiniPod
// to sign and encrypt, so it never holds the secret key. Group keys and chat history stay in
// this app's own folder (not backed up: MLS state can't be restored onto another phone).
// Telemetry and White Noise's own services are never configured.
//
// MarmotKit needs iOS 18 and only ships for real iPhones (no Intel simulator), so it is compiled
// only with the MARMOT flag (iphoneos SDK) and started only on iOS 18+. Everywhere else the
// stand-in below says "not ready" and every note goes by NIP-17 as before.

enum MarmotConstants {
    /// Where MarmotKit publishes (relay.damus.io left out: some home broadband blocks it).
    /// Where chats and join keys go: three public relays plus White Noise's two, which take big
    /// messages (up to 4 MB), so large groups still work.
    static let defaultRelays = ["wss://nos.lol", "wss://relay.primal.net", "wss://relay.ditto.pub",
                                "wss://relay.eu.whitenoise.chat", "wss://relay.us.whitenoise.chat"]
    static let bootstrapRelays = ["wss://purplepag.es", "wss://nos.lol", "wss://relay.primal.net"]
    /// Where join keys (kind 30443) are looked for: the usual relays plus White Noise's own.
    static let joinKeyRelays = ["wss://nos.lol", "wss://relay.primal.net", "wss://relay.ditto.pub", "wss://purplepag.es",
                                "wss://relay.eu.whitenoise.chat", "wss://relay.us.whitenoise.chat"]
    static let joinKeyKind = 30443
    /// The older join key kind, still published by some apps.
    static let oldJoinKeyKind = 443
    /// Marmot group ids, as the store keys them.
    static let groupPrefix = "mls:"
}

/// A chat as MarmotKit has it: who's in it and its notes, oldest first.
struct MarmotChat {
    let groupIdHex: String
    let direct: Bool
    let name: String
    let members: Set<String>
    let messages: [NIP17.Message]
    let reactions: [MarmotReaction]
}

/// A reaction (kind 7) inside a Marmot chat.
struct MarmotReaction {
    let id: String
    let sender: String
    let target: String
    let content: String
}

enum MarmotError: LocalizedError {
    case notRunning, notFound, notDelivered
    var errorDescription: String? {
        switch self {
        case .notRunning: return "Private chats aren't ready yet. Try again in a moment."
        case .notFound: return "The voice note couldn't be found."
        case .notDelivered: return "The note couldn't be delivered. Try again."
        }
    }
}

private let marmotLog = Logger(subsystem: "net.minipod.ios", category: "MiniPodMarmot")

#if MARMOT

final class MarmotService: @unchecked Sendable {
    /// One for the whole app: MarmotKit's folder can only be open once.
    static let shared = MarmotService()
    private let lock = NSLock()
    private var marmot: Marmot?
    private var started = false
    private var watching = false
    private(set) var accountHex: String?
    private var signerKey: String?
    /// Voice note files by message id, for playing.
    private var media: [String: (String, MediaAttachmentReferenceFfi)] = [:]
    /// Direct chats by the other person's key.
    private var directByPeer: [String: String] = [:]
    /// Which chat each note is in, for hearts.
    private var groupOfMessage: [String: String] = [:]
    private var joinKeyCache: [String: (Bool, Date)] = [:]
    /// Chats a stranger invited the user to, not joined yet.
    private var waiting: Set<String> = []
    private var connecting = false

    /// Called (off the main thread) when MarmotKit has something new: a note, an invite, a member.
    var onChange: (@Sendable () -> Void)?

    /// Set once the account is logged in and running.
    var isReady: Bool { locked { marmot != nil && accountHex != nil } }

    /// MarmotKit can run here: a real iPhone on iOS 18 or later.
    static var isSupported: Bool {
        if #available(iOS 18, *) { return true }
        return false
    }

    private static let keychainService = "net.minipod.marmot"
    private static var folder: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("marmot", isDirectory: true)
    }

    /// Set while everything is being deleted, so a deletion cut short is finished at the next launch.
    private static let deletingKey = "minipod.marmot.deleting"

    init() { if UserDefaults.standard.bool(forKey: Self.deletingKey) { Self.deleteFiles() } }

    /// True when both the folder and the keys are gone; until then the next launch tries again.
    @discardableResult
    private static func deleteFiles() -> Bool {
        try? FileManager.default.removeItem(at: folder)
        let status = SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: keychainService,
                                    kSecAttrSynchronizable: kSecAttrSynchronizableAny] as CFDictionary)
        let gone = !FileManager.default.fileExists(atPath: folder.path) && (status == errSecSuccess || status == errSecItemNotFound)
        if gone { UserDefaults.standard.removeObject(forKey: deletingKey) }
        return gone
    }

    private func locked<T>(_ work: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return work() }

    private func runtime() throws -> Marmot {
        if let m = locked({ marmot }) { return m }
        var deployment = marmotDeploymentNeutral()
        // Only relays and two file servers: no White Noise ranking, moderation or telemetry.
        deployment.discoveryIndexerRelays = MarmotConstants.bootstrapRelays
        deployment.newGroupMediaEndpoints = ["https://blossom.ditto.pub", "https://nostr.download"]
        deployment.keychainService = Self.keychainService
        var root = Self.folder
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? root.setResourceValues(values)
        let m = try Marmot(rootPath: root.path, relayUrls: MarmotConstants.defaultRelays, deployment: deployment)
        return locked { if let existing = marmot { return existing }; marmot = m; return m }
    }

    /// Logs the user's key in (the first time) or hands MarmotKit the signer again (each launch).
    /// `inbox` is the user's private-notes inbox (kind 10050), passed so MarmotKit keeps the same
    /// list rather than publishing its own over it. Slow the first time; safe to call often.
    func connect(signer: PrivateSigner, inbox: [String]) async throws {
        guard Self.isSupported else { throw MarmotError.notRunning }
        let me = signer.publicKey
        let busy: Bool = locked {
            if (accountHex == me && signerKey == me) || connecting { return true }
            connecting = true
            return false
        }
        if busy { return }
        defer { locked { connecting = false } }
        marmotLog.info("[Marmot] connecting \(me.prefix(8), privacy: .private)")
        let m = try runtime()
        if !locked({ started }) { try await m.start(); locked { started = true } }
        let adapter = SignerAdapter(signer: signer)
        if try m.listAccounts().contains(where: { $0.accountIdHex == me }) {
            try await m.registerExternalSigner(accountRef: me, signer: adapter)
            marmotLog.info("[Marmot] signer registered for \(me.prefix(8), privacy: .private)")
        } else {
            // Other accounts on this phone (a previous sign-in) are left alone but not used.
            let summary = try await m.loginExternalSigner(publicKey: me, signer: adapter,
                                                          defaultRelays: MarmotConstants.defaultRelays,
                                                          bootstrapRelays: MarmotConstants.bootstrapRelays,
                                                          inboxRelays: inbox)
            marmotLog.info("[Marmot] logged in \(summary.accountIdHex.prefix(8), privacy: .private)")
        }
        locked {
            accountHex = me; signerKey = me
            directByPeer = [:]; media = [:]; waiting = []
        }
        watch(m)
    }

    private func watch(_ m: Marmot) {
        let already: Bool = locked { if watching { return true }; watching = true; return false }
        if already { return }
        Task.detached { [weak self] in
            let events = m.subscribeEvents()
            var last = Date.distantPast
            while let event = await events.next() {
                guard let self else { return }
                if String(describing: event).hasPrefix("relayHealth") { continue }
                // Events come in bursts; one refresh for each half second is enough.
                if Date().timeIntervalSince(last) < 0.5 { continue }
                last = Date()
                self.onChange?()
            }
            self?.locked { self?.watching = false }
        }
        // MarmotKit's own sync runs in the background; this only makes sure the list is read
        // again now and then even if no event came.
        Task.detached { [weak self] in
            while true {
                try? await Task.sleep(nanoseconds: 15_000_000_000)
                guard let self, self.locked({ self.watching }) else { return }
                if self.isReady { self.onChange?() }
            }
        }
    }

    private func running() throws -> (Marmot, String) {
        let pair: (Marmot, String)? = locked {
            guard let m = marmot, let acc = accountHex else { return nil }
            return (m, acc)
        }
        guard let pair else { throw MarmotError.notRunning }
        return pair
    }

    // MARK: Reading

    /// Every chat the user is in, with its notes. Invites from `known` people, and to groups in
    /// `joined`, are accepted here. A stranger's waits in Requests and isn't answered until the user
    /// says yes; `blocked` people's are declined.
    func chats(blocked: Set<String>, known: Set<String>, joined: Set<String>) async -> [MarmotChat] {
        guard let (m, acc) = try? running() else { return [] }
        let rows: [ChatListRowFfi]
        do { rows = try m.chatList(accountRef: acc, includeArchived: false) } catch {
            marmotLog.error("[Marmot] chat list: \(String(describing: error), privacy: .private)")
            return []
        }
        var out: [MarmotChat] = []
        for row in rows where row.selfMembership == .member {
            let gid = row.groupIdHex
            let found = (try? await m.groupMembers(accountRef: acc, groupIdHex: gid)) ?? []
            let members = Set(found.map { Self.hex($0.memberIdHex) }.filter { $0.count == 64 }).union([acc])
            var invitedBy: String?
            if row.pendingConfirmation {
                let others = members.subtracting([acc])
                let welcomer = (try? await m.groupDetails(accountRef: acc, groupIdHex: gid))?.group.welcomerAccountIdHex.map(Self.hex)
                let inviter = welcomer ?? (others.count == 1 ? others.first : nil)
                if inviter.map(blocked.contains) == true || (!others.isEmpty && others.allSatisfy(blocked.contains)) {
                    _ = try? await m.declineGroupInvite(accountRef: acc, groupIdHex: gid)
                    continue
                }
                locked { _ = waiting.insert(gid) }
                if joined.contains(gid) || inviter.map(known.contains) == true { await join(gid) }
                if locked({ waiting.contains(gid) }) { invitedBy = inviter ?? others.sorted().first }
            }
            let name = row.groupName.isEmpty ? row.title : row.groupName
            let direct = row.conversationKind == .direct
                || (row.conversationKind == .unknown && members.count == 2 && row.groupName.isEmpty)
            if direct, let peer = members.subtracting([acc]).first { locked { directByPeer[peer] = gid } }
            let records = ((try? m.messages(accountRef: acc, groupIdHex: gid, limit: 300, kinds: [9, 7])) ?? [])
                .filter { !$0.invalidated }
            let notes = records.filter { $0.kind == 9 }
                .compactMap { toMessage($0, members: members, direct: direct, name: name) }
                .sorted { $0.createdAt < $1.createdAt }
                + (invitedBy.map { [invitation(row, from: $0, members: members, direct: direct, name: name)] } ?? [])
            locked { for note in notes { groupOfMessage[note.id] = gid } }
            let reactions = records.filter { $0.kind == 7 }.compactMap { r -> MarmotReaction? in
                guard let target = r.tags.last(where: { $0.values.first == "e" })?.values.dropFirst().first else { return nil }
                return MarmotReaction(id: r.messageIdHex, sender: Self.hex(r.sender), target: target, content: r.plaintext)
            }
            out.append(MarmotChat(groupIdHex: gid, direct: direct, name: name, members: members,
                                  messages: notes, reactions: reactions))
        }
        marmotLog.info("[Marmot] \(out.count) chats, \(out.reduce(0) { $0 + $1.messages.count }) notes")
        return out
    }

    /// The line that stands for an invite not accepted yet, so it shows in Requests without any notes.
    private func invitation(_ row: ChatListRowFfi, from inviter: String, members: Set<String>, direct: Bool, name: String) -> NIP17.Message {
        let at = row.conversationCreatedAt
        let seconds = at > 100_000_000_000 ? Int(at / 1000) : Int(at)
        return NIP17.Message(id: "invite:" + row.groupIdHex, sender: inviter, participants: members.union([inviter]),
                             createdAt: min(seconds, Int(Date().timeIntervalSince1970)), text: "Invited you to a private chat", file: nil,
                             subject: direct || name.isEmpty ? nil : name, replyTo: nil, via: .marmot,
                             groupId: direct ? nil : MarmotConstants.groupPrefix + row.groupIdHex)
    }

    /// Says yes to a waiting invite; writing to the chat does too.
    private func join(_ gid: String) async {
        guard let (m, acc) = try? running(), locked({ waiting.contains(gid) }) else { return }
        do {
            _ = try await m.acceptGroupInvite(accountRef: acc, groupIdHex: gid)
            locked { _ = waiting.remove(gid) }
            marmotLog.info("[Marmot] joined \(gid.prefix(8), privacy: .private)")
        } catch {
            marmotLog.error("[Marmot] accept: \(String(describing: error), privacy: .private)")
        }
    }

    private func toMessage(_ r: AppMessageRecordFfi, members: Set<String>, direct: Bool, name: String) -> NIP17.Message? {
        let sender = Self.hex(r.sender)
        guard sender.count == 64 else { return nil }
        let refs = r.tags.filter { $0.values.first == "imeta" }
            .compactMap { try? parseMediaImetaTag(tag: $0, sourceEpoch: r.sourceEpoch ?? 0) }
        let audio = refs.first { $0.mediaType.hasPrefix("audio/") } ?? refs.first
        let seconds = r.tags.first { $0.values.first == "duration" }.flatMap { $0.values.dropFirst().first }.flatMap(AudioLength.seconds)
        var file: NIP17.FileReference?
        if let audio {
            locked { media[r.messageIdHex] = (r.groupIdHex, audio) }
            file = NIP17.FileReference(url: audio.locators.first { $0.value.hasPrefix("https://") }?.value ?? "",
                                       mimeType: audio.mediaType, keyHex: "", nonceHex: audio.nonceHex,
                                       sha256: audio.ciphertextSha256, durationSeconds: seconds)
        }
        let text = r.plaintext.trimmingCharacters(in: .whitespacesAndNewlines)
        if file == nil && text.isEmpty { return nil }
        let at = r.recordedAt > 100_000_000_000 ? Int(r.recordedAt / 1000) : Int(r.recordedAt)
        return NIP17.Message(id: r.messageIdHex, sender: sender, participants: members.union([sender]), createdAt: at,
                             text: file != nil ? nil : text, file: file,
                             subject: direct || name.isEmpty ? nil : name, replyTo: nil, via: .marmot,
                             groupId: direct ? nil : MarmotConstants.groupPrefix + r.groupIdHex)
    }

    // MARK: Choosing the way

    /// Whether `pubkey` can be reached with Marmot: they publish a join key (kind 30443).
    func hasJoinKey(_ pubkey: String) async -> Bool {
        if let (yes, at) = locked({ joinKeyCache[pubkey] }), Date().timeIntervalSince(at) < 30 * 60 { return yes }
        let found = await DirectRelay.query([NostrFilter(authors: [pubkey],
                                                         kinds: [MarmotConstants.joinKeyKind, MarmotConstants.oldJoinKeyKind],
                                                         limit: 2)],
                                            on: MarmotConstants.joinKeyRelays, timeout: 5)
        let yes = found.contains { $0.pubkey == pubkey }
        marmotLog.info("[Marmot] join key for \(pubkey.prefix(8), privacy: .private): \(yes)")
        locked { joinKeyCache[pubkey] = (yes, Date()) }
        return yes
    }

    func everyoneHasJoinKey(_ people: [String]) async -> Bool {
        guard !people.isEmpty else { return false }
        return await withTaskGroup(of: Bool.self) { group in
            for person in people { group.addTask { await self.hasJoinKey(person) } }
            for await yes in group where !yes { group.cancelAll(); return false }
            return true
        }
    }

    /// The direct Marmot chat with `peer`, when there is one.
    func directChat(_ peer: String) -> String? { locked { directByPeer[peer] } }

    // MARK: Sending

    /// Opens a direct chat (MarmotKit sends the invite), or returns the one already open.
    func startDirect(_ peer: String) async throws -> String {
        if let gid = directChat(peer) { return gid }
        let (m, acc) = try running()
        if let existing = try await m.existingDirectConversation(accountRef: acc, peerAccountId: peer), existing.reusable {
            locked { directByPeer[peer] = existing.groupIdHex }
            return existing.groupIdHex
        }
        let gid = try await m.startDirectConversation(accountRef: acc, peerAccountId: peer)
        locked { directByPeer[peer] = gid }
        return gid
    }

    /// Makes a group with these people; returns its id. Fails when nobody could be added.
    func createGroup(name: String, people: [String]) async throws -> String {
        let (m, acc) = try running()
        let result = try await m.createGroup(accountRef: acc, name: name, memberRefs: people, description: nil)
        guard let gid = result.groupIdHex else { throw MarmotError.notDelivered }
        return gid
    }

    /// Sends a voice note into a Marmot chat. Returns the new note's id.
    func sendVoiceNote(groupIdHex: String, audio: Data, mimeType: String, seconds: Int?) async throws -> String? {
        let (m, acc) = try running()
        await join(groupIdHex)
        let ext = mimeType.contains("mp4") || mimeType.contains("m4a") ? "m4a" : (mimeType.components(separatedBy: "/").last ?? "m4a")
        let request = MediaUploadRequestFfi(
            attachments: [MediaUploadAttachmentRequestFfi(fileName: "voice-note.\(ext)", mediaType: mimeType,
                                                          plaintext: audio, dim: nil, thumbhash: nil)],
            caption: nil, send: true, blossomServer: nil,
            messageTags: seconds.map { [["duration", String($0)]] } ?? [])
        let result = try await m.uploadMedia(accountRef: acc, groupIdHex: groupIdHex, request: request)
        guard let sent = result.sent, sent.published > 0 else { throw MarmotError.notDelivered }
        return sent.messageIds.first
    }

    /// A heart on a Marmot note.
    func react(_ messageId: String, emoji: String) async -> Bool {
        guard let (m, acc) = try? running(), let gid = locked({ groupOfMessage[messageId] }) else { return false }
        await join(gid)
        return ((try? await m.reactToMessage(accountRef: acc, groupIdHex: gid, targetMessageId: messageId, emoji: emoji))?.published ?? 0) > 0
    }

    /// Takes a reaction back (deletes it for everyone in the chat).
    func unreact(_ reactionId: String, on messageId: String) async -> Bool {
        guard let (m, acc) = try? running(), let gid = locked({ groupOfMessage[messageId] }) else { return false }
        return ((try? await m.deleteMessage(accountRef: acc, groupIdHex: gid, targetMessageId: reactionId))?.published ?? 0) > 0
    }

    /// Adds people to a Marmot group (MarmotKit sends their invites).
    @discardableResult
    func invite(groupIdHex: String, people: [String]) async -> Bool {
        guard let (m, acc) = try? running() else { return false }
        await join(groupIdHex)
        do { _ = try await m.inviteMembers(accountRef: acc, groupIdHex: groupIdHex, memberRefs: people); return true } catch {
            marmotLog.error("[Marmot] invite: \(String(describing: error), privacy: .private)")
            return false
        }
    }

    /// Leaves a Marmot group, so its other people see you went. An invite never accepted is declined.
    func leave(groupIdHex: String) async {
        guard let (m, acc) = try? running() else { return }
        if locked({ waiting.contains(groupIdHex) }) {
            _ = try? await m.declineGroupInvite(accountRef: acc, groupIdHex: groupIdHex)
            locked { _ = waiting.remove(groupIdHex) }
            return
        }
        _ = try? await m.leaveGroup(accountRef: acc, groupIdHex: groupIdHex)
    }

    /// Plays a note: downloads and decrypts it. Only on play, as with NIP-17 notes.
    func download(_ messageId: String) async throws -> Data {
        let (m, acc) = try running()
        guard let (gid, ref) = locked({ media[messageId] }) else { throw MarmotError.notFound }
        return try await m.downloadMedia(accountRef: acc, groupIdHex: gid, reference: ref).plaintext
    }

    // MARK: Deleting

    /// Deletes one account's Marmot chats and keys from this phone. True when they're gone.
    func forget(_ pubkey: String) async -> Bool {
        guard Self.isSupported, FileManager.default.fileExists(atPath: Self.folder.path) else { return true }
        stopUsing(pubkey)
        guard let m = try? runtime(), let accounts = try? m.listAccounts() else { return false }
        guard accounts.contains(where: { $0.accountIdHex == pubkey }) else { return true }
        // The only account here: everything goes, which also clears what removing one would leave.
        if accounts.count == 1 { return await forgetAll() }
        do { try await m.removeAccount(accountRef: pubkey); return true } catch {
            marmotLog.error("[Marmot] remove: \(String(describing: error), privacy: .private)")
            return false
        }
    }

    /// Deletes every account's Marmot chats, files and keys from this phone. True when they're gone;
    /// otherwise the next launch finishes the job.
    @discardableResult
    func forgetAll() async -> Bool {
        stopUsing(nil)
        UserDefaults.standard.set(true, forKey: Self.deletingKey)
        let m: Marmot? = locked { defer { marmot = nil; started = false }; return marmot }
        // Closed first, so nothing is written back after the folder is gone.
        if let m { try? await m.shutdownAndClose() }
        return Self.deleteFiles()
    }

    private func stopUsing(_ pubkey: String?) {
        locked {
            guard pubkey == nil || accountHex == pubkey else { return }
            accountHex = nil; signerKey = nil
            directByPeer = [:]; media = [:]; groupOfMessage = [:]; waiting = []
        }
    }

    private static func hex(_ key: String) -> String {
        if key.hasPrefix("npub1") { return (try? NIP19.decode(key))?.hex ?? "" }
        return key.lowercased()
    }
}

/// MarmotKit's signer, backed by MiniPod's. MarmotKit calls it on its own threads and waits,
/// so each async call is run to the end here.
private final class SignerAdapter: ExternalAccountSignerFfi, @unchecked Sendable {
    private let signer: PrivateSigner
    init(signer: PrivateSigner) { self.signer = signer }

    func publicKey() throws -> String { signer.publicKey }

    func signEvent(unsignedEventJson: String) throws -> String {
        let object = (try JSONSerialization.jsonObject(with: Data(unsignedEventJson.utf8))) as? [String: Any] ?? [:]
        let event = UnsignedEvent(pubkey: signer.publicKey,
                                  created_at: (object["created_at"] as? NSNumber)?.intValue ?? Int(Date().timeIntervalSince1970),
                                  kind: (object["kind"] as? NSNumber)?.intValue ?? 0,
                                  tags: object["tags"] as? [[String]] ?? [],
                                  content: object["content"] as? String ?? "")
        let signer = self.signer
        let signed = try Self.wait { try await signer.sign(event: event) }
        return String(decoding: try JSONEncoder().encode(signed), as: UTF8.self)
    }

    func nip04Encrypt(publicKey: String, content: String) throws -> String {
        throw MarmotError.notRunning   // MiniPod doesn't send NIP-04
    }

    func nip04Decrypt(publicKey: String, encryptedContent: String) throws -> String {
        let signer = self.signer
        return try Self.wait { try await signer.nip04Decrypt(encryptedContent, from: publicKey) }
    }

    func nip44Encrypt(publicKey: String, content: String) throws -> String {
        let signer = self.signer
        return try Self.wait { try await signer.nip44Encrypt(content, to: publicKey) }
    }

    func nip44Decrypt(publicKey: String, payload: String) throws -> String {
        let signer = self.signer
        return try Self.wait { try await signer.nip44Decrypt(payload, from: publicKey) }
    }

    private final class Box<T>: @unchecked Sendable { var result: Result<T, Error>? }

    private static func wait<T>(_ work: @escaping @Sendable () async throws -> T) throws -> T {
        let done = DispatchSemaphore(value: 0)
        let box = Box<T>()
        Task.detached {
            do { box.result = .success(try await work()) } catch { box.result = .failure(error) }
            done.signal()
        }
        if done.wait(timeout: .now() + 60) == .timedOut { throw MarmotError.notRunning }
        return try box.result!.get()
    }
}

#else

/// Simulator builds and devices without MarmotKit: never ready, so every note goes by NIP-17.
final class MarmotService: @unchecked Sendable {
    static let shared = MarmotService()
    var onChange: (@Sendable () -> Void)?
    var isReady: Bool { false }
    var accountHex: String? { nil }
    static var isSupported: Bool { false }
    func connect(signer: PrivateSigner, inbox: [String]) async throws { throw MarmotError.notRunning }
    func chats(blocked: Set<String>, known: Set<String>, joined: Set<String>) async -> [MarmotChat] { [] }
    func forget(_ pubkey: String) async -> Bool { true }
    @discardableResult func forgetAll() async -> Bool { true }
    func hasJoinKey(_ pubkey: String) async -> Bool { false }
    func everyoneHasJoinKey(_ people: [String]) async -> Bool { false }
    func directChat(_ peer: String) -> String? { nil }
    func startDirect(_ peer: String) async throws -> String { throw MarmotError.notRunning }
    func createGroup(name: String, people: [String]) async throws -> String { throw MarmotError.notRunning }
    func sendVoiceNote(groupIdHex: String, audio: Data, mimeType: String, seconds: Int?) async throws -> String? { throw MarmotError.notRunning }
    func react(_ messageId: String, emoji: String) async -> Bool { false }
    func unreact(_ reactionId: String, on messageId: String) async -> Bool { false }
    @discardableResult func invite(groupIdHex: String, people: [String]) async -> Bool { false }
    func leave(groupIdHex: String) async {}
    func download(_ messageId: String) async throws -> Data { throw MarmotError.notFound }
}

#endif
