import Foundation
import secp256k1

// MARK: - Private notes and groups (NIP-17)
// Sends voice notes gift-wrapped to each person's inbox relays (kind 10050) and reads the
// notes waiting in the user's own inbox. Old NIP-04 chats stay readable; nothing new is sent
// with NIP-04. Groups are NIP-17 rooms of at most NIP17.maxParticipants people, the user included.

final class PrivateMessageService {
    /// Used when the user hasn't published an inbox list yet. Relays run by different people that
    /// accept gift wraps; the user's own list replaces these as soon as it exists.
    static var defaultInboxRelays: [String] {
        #if DEBUG
        // Development only: with `-mpOnlyRelay ws://localhost:…` private notes stay on the test relay too.
        let arguments = ProcessInfo.processInfo.arguments
        if let i = arguments.firstIndex(of: "-mpOnlyRelay"), let relay = arguments[safe: i + 1] { return [relay] }
        #endif
        // relay.0xchat.com was here until 29 Nov 2026; its address no longer exists.
        return ["wss://relay.primal.net", "wss://relay.damus.io", "wss://nos.lol"]
    }

    /// Lists MiniPod published as the default before; a user still on one gets the new default.
    /// (auth.nostr1.com closed for good in December 2026.)
    private static let oldDefaultInboxRelays: [Set<String>] = [
        ["wss://relay.damus.io", "wss://nos.lol", "wss://relay.0xchat.com"],
        ["wss://auth.nostr1.com", "wss://relay.damus.io", "wss://nos.lol"]
    ]

    enum SendError: LocalizedError, Equatable {
        case tooManyPeople
        case noRecipients
        /// These people haven't said where they receive private notes (no kind 10050), so
        /// NIP-17 says not to send to them.
        case noInbox([String])
        case uploadFailed
        /// These people's relays didn't accept the note.
        case notDelivered([String])

        var errorDescription: String? {
            switch self {
            case .tooManyPeople: return "This group is full."
            case .noRecipients:  return "Choose someone to send the note to."
            case .noInbox(let people):
                return people.count == 1
                    ? "This person can't receive private notes yet."
                    : "\(people.count) of these people can't receive private notes yet."
            case .uploadFailed:  return "The voice note couldn't be uploaded. Check your connection and try again."
            case .notDelivered(let people):
                return people.count == 1
                    ? "The note didn't reach this person. Try again."
                    : "The note didn't reach \(people.count) people. Try again."
            }
        }
    }

    private let relayPool: RelayPool
    private let inboxCacheLock = NSLock()
    private var inboxCache: [String: (relays: [String], fetched: Date)] = [:]
    /// Gift wraps already opened since the app started, for one account. Wraps carry blurred times,
    /// so each check gets the last two days again; opening them again would cost battery, and with
    /// a signer app two round trips each. Nil: not for us, or not readable. Memory only.
    private var openedWraps: (me: String, rumors: [String: Rumor?]) = ("", [:])
    private let openedLock = NSLock()

    private func openedRumor(_ wrap: String, me: String) -> Rumor?? {
        openedLock.lock(); defer { openedLock.unlock() }
        return openedWraps.me == me ? openedWraps.rumors[wrap] : nil
    }

    private func rememberOpened(_ wrap: String, _ rumor: Rumor?, me: String) {
        openedLock.lock(); defer { openedLock.unlock() }
        if openedWraps.me != me { openedWraps = (me, [:]) }
        openedWraps.rumors[wrap] = .some(rumor)
    }

    init(relayPool: RelayPool) {
        self.relayPool = relayPool
    }

    // MARK: Inbox relays (kind 10050)

    /// Where `pubkey` receives private notes. Empty when they haven't published a list.
    func inboxRelays(for pubkey: String, refresh: Bool = false) async -> [String] {
        if !refresh, let cached = cachedInbox(pubkey) { return cached }
        let found = await relayPool.query(
            filters: [NostrFilter(authors: [pubkey], kinds: [NIP17.inboxRelaysKind], limit: 3)],
            timeout: 6,
            eoseQuorum: 0.6
        )
        let newest = found.filter { $0.pubkey == pubkey }.max { $0.created_at < $1.created_at }
        let relays = newest.map(NIP17.inboxRelays(from:)) ?? []
        inboxCacheLock.withLock { inboxCache[pubkey] = (relays, Date()) }
        return relays
    }

    private func cachedInbox(_ pubkey: String) -> [String]? {
        inboxCacheLock.lock(); defer { inboxCacheLock.unlock() }
        guard let entry = inboxCache[pubkey], Date().timeIntervalSince(entry.fetched) < 30 * 60 else { return nil }
        return entry.relays
    }

    /// Publishes the user's inbox list so others can send them private notes.
    func publishInboxRelays(_ relays: [String], signer: EventSigner) async throws -> Bool {
        let unsigned = UnsignedEvent(
            pubkey: signer.publicKey,
            created_at: Int(Date().timeIntervalSince1970),
            kind: NIP17.inboxRelaysKind,
            tags: relays.map { ["relay", $0] },
            content: ""
        )
        let event = try await signer.sign(event: unsigned)
        let accepted = await relayPool.publishConfirmed(event: event)
        if accepted {
            inboxCacheLock.withLock { inboxCache[signer.publicKey] = (relays, Date()) }
        }
        return accepted
    }

    /// Where to deliver a private note to `pubkey`: their NIP-17 inbox list (kind 10050) when they
    /// have one. Most people don't yet, so otherwise their own read relays (NIP-65, kind 10002) plus
    /// MiniPod's default inbox relays, as Amethyst does. The note is still end-to-end encrypted; it
    /// just sits on a few more relays.
    func deliveryRelays(for pubkey: String) async -> [String] {
        let inbox = await inboxRelays(for: pubkey)
        if !inbox.isEmpty { return Self.withDefaults(inbox) }
        let lists = await relayPool.query(
            filters: [NostrFilter(authors: [pubkey], kinds: [10002], limit: 3)], timeout: 6, eoseQuorum: 0.6)
        let newest = lists.filter { $0.pubkey == pubkey }.max { $0.created_at < $1.created_at }
        let readRelays = (newest?.tags ?? [])
            .filter { $0.first == "r" && $0.count > 1 && ($0.count == 2 || $0[2] == "read") }
            .map { $0[1] }
            .filter { $0.hasPrefix("wss://") }
        var seen = Set<String>()
        return Array((readRelays.prefix(4) + Self.defaultInboxRelays).filter { seen.insert($0).inserted })
    }

    /// An inbox list plus MiniPod's default inbox relays. Lists made by other apps often name relays
    /// that no longer exist, and some internet providers block single relays; without the extra
    /// ones a note could be "sent" and never be found.
    private static func withDefaults(_ inbox: [String]) -> [String] {
        var seen = Set<String>()
        return (inbox.prefix(8) + defaultInboxRelays)
            .map { $0.hasSuffix("/") ? String($0.dropLast()) : $0 }
            .filter { seen.insert($0).inserted }
    }

    /// The user's own inbox; publishes the default list first if they have none, so replies can reach them.
    func ensureOwnInbox(signer: EventSigner) async -> [String] {
        let existing = await inboxRelays(for: signer.publicKey)
        if !existing.isEmpty, !Self.oldDefaultInboxRelays.contains(Set(existing)) { return Self.withDefaults(existing) }
        // Not waited for, and asked once per launch: a signer app may want the person's yes first.
        let first = inboxCacheLock.withLock { announcedInbox.insert(signer.publicKey).inserted }
        if first {
            Task { _ = try? await publishInboxRelays(Self.defaultInboxRelays, signer: signer) }
        }
        return Self.defaultInboxRelays
    }
    private var announcedInbox = Set<String>()

    // MARK: Sending

    /// Encrypts the audio on the phone, uploads it, and sends one gift-wrapped copy to each
    /// person's inbox, plus one to the user's own inbox so their other devices see it.
    /// Checks everyone can receive before uploading anything.
    @discardableResult
    func sendVoiceNote(
        audio: Data,
        mimeType: String,
        durationSeconds: Int?,
        to recipients: [String],
        subject: String? = nil,
        groupId: String? = nil,
        replyTo: String? = nil,
        aboutClip: String? = nil,
        invite: String? = nil,
        signer: PrivateSigner,
        blossomServers: [String]
    ) async throws -> NIP17.Message {
        let me = signer.publicKey
        var seen = Set<String>([me])
        let others = recipients.filter { seen.insert($0).inserted }
        guard !others.isEmpty else { throw SendError.noRecipients }
        guard others.count + 1 <= NIP17.maxParticipants else { throw SendError.tooManyPeople }

        // 1. Where each person receives notes. Missing lists stop the send before any upload.
        var inboxes: [String: [String]] = [:]
        await withTaskGroup(of: (String, [String]).self) { group in
            for person in others { group.addTask { (person, await self.deliveryRelays(for: person)) } }
            for await (person, relays) in group { inboxes[person] = relays }
        }
        let unreachable = others.filter { inboxes[$0]?.isEmpty ?? true }
        guard unreachable.isEmpty else { throw SendError.noInbox(unreachable) }
        inboxes[me] = await ensureOwnInbox(signer: signer)

        // 2. Encrypt, then upload. The server only ever sees scrambled bytes.
        let (file, urls) = try await encryptAndUpload(audio, signer: signer, blossomServers: blossomServers)

        // 3. One rumor, wrapped separately for every person (the user included).
        var extra: [[String]] = []
        if let groupId { extra.append([NIP17.groupTag, groupId]) }
        // NIP-17: an `e` tag makes this an answer to that note.
        if let replyTo { extra.append(["e", replyTo, ""]) }
        if let aboutClip { extra.append([NIP17.aboutClipTag, aboutClip]) }
        // The first answer to someone's link says which link (to one person only).
        if let invite, others.count == 1 { extra.append([InviteLink.inviteTag, invite]) }
        let rumor = NIP17.voiceNoteRumor(sender: me, recipients: others, url: urls[0],
                                         fallbackURLs: Array(urls.dropFirst()), file: file,
                                         mimeType: mimeType, durationSeconds: durationSeconds, subject: subject,
                                         extraTags: extra)
        let failed = await deliver(rumor, to: others, ownInbox: inboxes[me] ?? Self.defaultInboxRelays,
                                   inboxes: inboxes, signer: signer)
        guard failed.isEmpty else { throw SendError.notDelivered(failed) }
        guard let message = NIP17.parse(rumor) else { throw SendError.uploadFailed }
        return message
    }

    /// Re-sends earlier group notes to people just added, so they can hear what was said before.
    /// Each note keeps its time and points at the same scrambled file (nothing is uploaded
    /// again), says who first recorded it, and goes only to the new people. Then one notice tells
    /// the whole group. Returns the notice.
    func shareEarlierNotes(_ notes: [NIP17.Message], with newPeople: [String], members: [String],
                           groupId: String, subject: String?, signer: PrivateSigner) async throws -> NIP17.Message {
        let me = signer.publicKey
        let everyone = Array(Set(members + newPeople).subtracting([me])).sorted()
        guard everyone.count + 1 <= NIP17.maxParticipants else { throw SendError.tooManyPeople }
        var inboxes: [String: [String]] = [:]
        await withTaskGroup(of: (String, [String]).self) { group in
            for person in everyone { group.addTask { (person, await self.deliveryRelays(for: person)) } }
            for await (person, relays) in group { inboxes[person] = relays }
        }
        let unreachable = everyone.filter { inboxes[$0]?.isEmpty ?? true }
        guard unreachable.isEmpty else { throw SendError.noInbox(unreachable) }

        var shared = 0
        for note in notes {
            guard let file = note.file, note.sharedNotes == nil else { continue }
            var tags: [[String]] = everyone.map { ["p", $0] }
            if let mime = file.mimeType { tags.append(["file-type", mime]) }
            tags += [["encryption-algorithm", "aes-gcm"], ["decryption-key", file.keyHex], ["decryption-nonce", file.nonceHex]]
            if let sha = file.sha256 { tags.append(["x", sha]) }
            tags += file.fallbackURLs.map { ["fallback", $0] }
            if let d = file.durationSeconds { tags.append(["duration", String(d)]) }
            if let subject, !subject.isEmpty { tags.append(["subject", subject]) }
            tags += [[NIP17.groupTag, groupId], [NIP17.sharedFromTag, note.speaker]]
            let rumor = Rumor(pubkey: me, kind: NIP17.fileMessageKind, tags: tags, content: file.url, createdAt: note.createdAt)
            var reached = false
            await withTaskGroup(of: Bool.self) { group in
                for person in newPeople {
                    let relays = inboxes[person] ?? []
                    group.addTask {
                        guard let wrap = try? await NIP59.giftWrap(rumor, to: person, signer: signer) else { return false }
                        return !(await DirectRelay.publish(wrap, to: relays)).isEmpty
                    }
                }
                for await ok in group where ok { reached = true }
            }
            if reached { shared += 1 }
        }
        guard shared > 0 || notes.isEmpty else { throw SendError.notDelivered(newPeople) }

        var tags: [[String]] = everyone.map { ["p", $0] } + [[NIP17.groupTag, groupId], [NIP17.sharedNotesTag, String(shared)]]
        if let subject, !subject.isEmpty { tags.append(["subject", subject]) }
        let notice = Rumor(pubkey: me, kind: NIP17.chatMessageKind, tags: tags, content: "")
        _ = await deliver(notice, to: everyone, ownInbox: await ensureOwnInbox(signer: signer), inboxes: inboxes, signer: signer)
        guard let message = NIP17.parse(notice) else { throw SendError.uploadFailed }
        return message
    }

    /// Scrambles the audio on the phone and stores it on two servers, so one being down or
    /// blocked doesn't make the note unplayable.
    private func encryptAndUpload(_ audio: Data, signer: PrivateSigner,
                                  blossomServers: [String], oneTimeKey: secp256k1.Signing.PrivateKey? = nil) async throws -> (NIP17.EncryptedFile, [String]) {
        let file = try NIP17.encryptFile(audio)
        let own = blossomServers == BlossomServers.fallbacks ? [] : blossomServers
        let servers = Array(NSOrderedSet(array: own + BlossomServers.privateNotes)) as? [String] ?? BlossomServers.privateNotes
        // The upload is signed with a key made for this one file and then forgotten, so the media
        // server can't tell whose note it is. The person's own key is used only with a server that
        // answered and refused that key (some accept known accounts only); a server that timed out
        // or couldn't be reached never gets it.
        let key = try oneTimeKey ?? secp256k1.Signing.PrivateKey()
        let oneTime = LocalEventSigner(privateKeyBytes: Array(key.dataRepresentation),
                                       publicKeyHex: NIP19.bytesToHex(key.publicKey.xonly.bytes))
        var urls: [String] = []
        var refused: [String] = []
        // Never nil here: a missing header would let the uploader sign with the account itself.
        guard let permission = try await BlossomUploader.authorizationHeader(sha256: file.sha256, signer: oneTime) else { throw SendError.uploadFailed }
        for server in servers where urls.count < 2 {
            do {
                urls.append(try await BlossomUploader(serverURL: server)
                    .upload(data: file.data, mimeType: "application/octet-stream", authorization: permission, timeout: 20))
            } catch BlossomError.uploadFailed(let code, _) where code == 401 || code == 403 {
                refused.append(server)
            } catch {}
        }
        if urls.isEmpty, !refused.isEmpty, let own = (try? await BlossomUploader.authorizationHeader(sha256: file.sha256, signer: signer)) ?? nil {
            for server in refused where urls.count < 2 {
                if let uploaded = try? await BlossomUploader(serverURL: server)
                    .upload(data: file.data, mimeType: "application/octet-stream", authorization: own, timeout: 20) {
                    urls.append(uploaded)
                }
            }
        }
        if !urls.isEmpty { return (file, urls) }
        throw SendError.uploadFailed
    }

    // MARK: Clips for Friends

    /// A clip on its way to Friends. Kept until everyone has it, so trying again sends only to
    /// the people it missed and nobody gets it twice.
    final class FriendsClip {
        let id = UUID().uuidString.lowercased()
        var title: String
        let mimeType: String
        let durationSeconds: Int
        let createdAt = Int(Date().timeIntervalSince1970)
        let sender: String
        private(set) var friends: [String]
        /// Nobody else gets it, whatever the friends list says.
        let onlyMe: Bool
        fileprivate var uploaded: (NIP17.EncryptedFile, [String])?
        /// The key the file is stored with goes only in your own sealed copy, so any device of yours can
        /// delete the file. Friends are never given it.
        fileprivate var fileKey: secp256k1.Signing.PrivateKey?
        fileprivate(set) var delivered = Set<String>()
        var waiting: [String] { friends.filter { !delivered.contains($0) } }
        /// Someone taken off the list before they got the clip no longer gets it.
        func keepOnly(_ people: Set<String>) { friends = friends.filter { delivered.contains($0) || people.contains($0) } }

        init(title: String, mimeType: String, durationSeconds: Int, sender: String, friends: [String], onlyMe: Bool = false) {
            self.onlyMe = onlyMe
            self.title = title
            self.mimeType = mimeType
            self.durationSeconds = durationSeconds
            self.sender = sender
            self.friends = friends
        }
    }

    /// Sends a clip to Friends as separate private notes, a few people at a time, then keeps one
    /// copy for the user. Returns that copy; `clip.waiting` holds anyone it didn't reach.
    func send(_ clip: FriendsClip, audio: () throws -> Data, signer: PrivateSigner, blossomServers: [String],
              progress: @escaping @MainActor (Int) -> Void) async throws -> NIP17.Message {
        let me = signer.publicKey
        guard !clip.onlyMe, me == clip.sender, !clip.friends.isEmpty else { throw SendError.noRecipients }
        let rumor = try await rumors(for: clip, audio: audio, signer: signer, blossomServers: blossomServers)
        let waiting = clip.waiting
        for start in stride(from: 0, to: waiting.count, by: 4) {
            let few = Array(waiting[start..<min(start + 4, waiting.count)])
            await withTaskGroup(of: (String, Bool).self) { group in
                for person in few {
                    let note = rumor(person, [NIP17.clipTag, clip.id])
                    group.addTask {
                        let relays = await self.deliveryRelays(for: person)
                        guard !relays.isEmpty, let wrap = try? await NIP59.giftWrap(note, to: person, signer: signer) else { return (person, false) }
                        return (person, !(await DirectRelay.publish(wrap, to: relays)).isEmpty)
                    }
                }
                for await (person, ok) in group where ok { clip.delivered.insert(person) }
            }
            await progress(clip.delivered.count)
        }
        guard !clip.delivered.isEmpty else { throw SendError.notDelivered(clip.waiting) }
        let mine = rumor(me, [NIP17.clipTag, clip.id, String(clip.delivered.count)])
        if let wrap = try? await NIP59.giftWrap(mine, to: me, signer: signer) {
            PushNotifications.noteSent()
            _ = await DirectRelay.publish(wrap, to: await ensureOwnInbox(signer: signer))
        }
        guard let message = NIP17.parse(mine) else { throw SendError.uploadFailed }
        return message
    }

    /// Encrypts and uploads the clip once, then makes the private note for one person.
    private func rumors(for clip: FriendsClip, audio: () throws -> Data, signer: PrivateSigner,
                        blossomServers: [String]) async throws -> (_ person: String, _ tag: [String]) -> Rumor {
        if clip.uploaded == nil {
            let key = try secp256k1.Signing.PrivateKey()
            clip.uploaded = try await encryptAndUpload(try audio(), signer: signer, blossomServers: blossomServers, oneTimeKey: key)
            clip.fileKey = key
        }
        guard let (file, urls) = clip.uploaded else { throw SendError.uploadFailed }
        let title = clip.title.isEmpty ? [] : [["title", clip.title]]
        let fileKey = clip.fileKey.map { [[NIP17.fileKeyTag, NIP19.bytesToHex(Array($0.dataRepresentation))]] } ?? []
        return { person, tag in
            NIP17.voiceNoteRumor(sender: clip.sender, recipients: [person], url: urls[0], fallbackURLs: Array(urls.dropFirst()),
                                 file: file, mimeType: clip.mimeType, durationSeconds: clip.durationSeconds,
                                 extraTags: [tag] + title + (person == clip.sender ? fileKey : []), createdAt: clip.createdAt)
        }
    }

    /// Keeps a clip for this account alone: the same copy as above, with no friends counted. It's the
    /// only copy, so unlike there it must be stored before this returns.
    func keepForMe(_ clip: FriendsClip, audio: () throws -> Data, signer: PrivateSigner, blossomServers: [String]) async throws -> NIP17.Message {
        let me = signer.publicKey
        guard clip.onlyMe, me == clip.sender else { throw SendError.uploadFailed }
        let mine = try await rumors(for: clip, audio: audio, signer: signer, blossomServers: blossomServers)(me, [NIP17.clipTag, clip.id, "0"])
        guard let message = NIP17.parse(mine) else { throw SendError.uploadFailed }
        let wrap = try await NIP59.giftWrap(mine, to: me, signer: signer)
        PushNotifications.noteSent()
        guard !(await DirectRelay.publish(wrap, to: await ensureOwnInbox(signer: signer))).isEmpty else { throw SendError.notDelivered([me]) }
        return message
    }

    /// Deletes your own clip: first a sealed note to yourself, so your other devices drop it too (until
    /// a relay has that, nothing is deleted), then its file. Returns whether every stored copy is gone.
    func deleteClip(_ message: NIP17.Message, signer: PrivateSigner) async throws -> Bool {
        let me = signer.publicKey
        guard let clipId = message.clipId, message.sender == me else { throw SendError.uploadFailed }
        let note = Rumor(pubkey: me, kind: NIP17.deleteKind,
                         tags: [["p", me], ["e", message.id], ["k", String(NIP17.fileMessageKind)], [NIP17.clipTag, clipId]], content: "")
        let wrap = try await NIP59.giftWrap(note, to: me, signer: signer)
        PushNotifications.noteSent()
        guard !(await DirectRelay.publish(wrap, to: await ensureOwnInbox(signer: signer))).isEmpty else { throw SendError.notDelivered([me]) }
        // Saved before clips kept this key: the file can't be deleted.
        guard let file = message.file, let key = message.fileKey, let sha256 = file.sha256 else { return false }
        let urls = [file.url] + file.fallbackURLs
        return await BlossomUploader.deletePrivateNote(sha256: sha256, keyHex: key, stored: urls) >= urls.count
    }

    private func aboutClip(_ message: NIP17.Message) -> [[String]] {
        message.clipId.map { [[NIP17.aboutClipTag, $0]] } ?? []
    }

    /// Wraps `rumor` once for each person and once for the user, and sends each copy to that
    /// person's inbox. Returns the people it didn't reach.
    private func deliver(_ rumor: Rumor, to others: [String], ownInbox: [String],
                         inboxes: [String: [String]], signer: PrivateSigner) async -> [String] {
        let me = signer.publicKey
        var failed: [String] = []
        await withTaskGroup(of: (String, Bool).self) { group in
            for person in others + [me] {
                let relays = person == me ? ownInbox : (inboxes[person] ?? [])
                group.addTask {
                    guard let wrap = try? await NIP59.giftWrap(rumor, to: person, signer: signer) else { return (person, false) }
                    if person == me { PushNotifications.noteSent() }
                    return (person, !(await DirectRelay.publish(wrap, to: relays)).isEmpty)
                }
            }
            for await (person, ok) in group where !ok && person != me { failed.append(person) }
        }
        return failed
    }

    // MARK: Invite links

    /// Scrambles a note for an invite link and stores it on the usual private-note servers.
    /// Also returns the one-time key it was stored with, which can delete it. Only the usual servers are
    /// used, not the person's own: those are the only ones an app that opens the link will ask.
    func uploadForInvite(_ audio: Data, signer: PrivateSigner) async throws -> (note: InviteLink.Note, fileKey: String) {
        let key = try secp256k1.Signing.PrivateKey()
        let (file, urls) = try await encryptAndUpload(audio, signer: signer, blossomServers: [], oneTimeKey: key)
        guard let first = URL(string: urls[0]), let host = first.host else { throw SendError.uploadFailed }
        let origin = "https://" + host + (first.port.map { ":\($0)" } ?? "")
        return (InviteLink.Note(sha256: file.sha256, keyHex: file.keyHex, nonceHex: file.nonceHex, duration: 0, origin: origin),
                NIP19.bytesToHex(Array(key.dataRepresentation)))
    }

    /// Tells whoever's link brought you that you've joined. Only sent right after making an account.
    func sendJoined(to inviter: String, invite: String?, signer: PrivateSigner) async -> Bool {
        let rumor = Rumor(pubkey: signer.publicKey, kind: NIP17.chatMessageKind,
                          tags: [["p", inviter]] + (invite.map { [[InviteLink.inviteTag, $0]] } ?? []) + [[InviteLink.joinedTag, "1"]], content: "")
        return await sendInRoom(rumor, to: [inviter], signer: signer)
    }

    /// Asks the person who made a link to add you to their group: one empty note with the link's id.
    func sendJoinRequest(to inviter: String, invite: String, group: String, signer: PrivateSigner) async -> NIP17.Message? {
        let rumor = Rumor(pubkey: signer.publicKey, kind: NIP17.chatMessageKind,
                          tags: [["p", inviter], [InviteLink.inviteTag, invite], [InviteLink.joinTag, group]], content: "")
        return await sendInRoom(rumor, to: [inviter], signer: signer) ? NIP17.parse(rumor) : nil
    }

    /// A heart on a private note: a kind 7 reaction sent inside the same room, so only the
    /// people in it ever see it.
    func sendReaction(to message: NIP17.Message, content: String = "❤️", signer: PrivateSigner) async -> Bool {
        let me = signer.publicKey
        let others = message.participants.filter { $0 != me }.sorted()
        let rumor = Rumor(pubkey: me, kind: NostrKind.reaction,
                          tags: others.map { ["p", $0] } + [["e", message.id], ["k", String(NIP17.fileMessageKind)]] + aboutClip(message),
                          content: content)
        return await sendInRoom(rumor, to: others, signer: signer)
    }

    /// A zap on a private note, told only to the room: a kind 14 note with the amount and the
    /// paid invoice. The payment itself went straight from the wallet to the person; no zap
    /// receipt is published, so nobody outside the chat learns who paid whom.
    func sendZapNote(to message: NIP17.Message, sats: Int, invoice: String, signer: PrivateSigner) async -> Rumor? {
        let me = signer.publicKey
        let others = message.participants.filter { $0 != me }.sorted()
        var tags = others.map { ["p", $0] } + [["e", message.id], [NIP17.zapTag, String(sats)], ["bolt11", invoice]] + aboutClip(message)
        if let groupId = message.groupId { tags.append([NIP17.groupTag, groupId]) }
        if let subject = message.subject { tags.append(["subject", subject]) }
        let rumor = Rumor(pubkey: me, kind: NIP17.chatMessageKind, tags: tags, content: "⚡ Zapped \(sats) sats")
        return await sendInRoom(rumor, to: others, signer: signer) ? rumor : nil
    }

    /// Sends a small note to everyone in the room (and a copy to the sender's own inbox).
    private func sendInRoom(_ rumor: Rumor, to others: [String], signer: PrivateSigner) async -> Bool {
        var inboxes: [String: [String]] = [:]
        for person in others { inboxes[person] = await deliveryRelays(for: person) }
        let reachable = others.filter { !(inboxes[$0]?.isEmpty ?? true) }
        guard !reachable.isEmpty else { return false }
        let failed = await deliver(rumor, to: reachable, ownInbox: await ensureOwnInbox(signer: signer),
                                   inboxes: inboxes, signer: signer)
        return failed.count < reachable.count
    }

    // MARK: Reading

    /// Everything waiting in the user's inbox, opened and checked: messages (kind 14/15) and
    /// reactions (kind 7). Wraps carry blurred times up to two days back, so the search starts
    /// two days before `since`. Wraps that fail any check are dropped. Nil when no relay
    /// answered, so the caller asks for the same period again.
    /// `arrived` gets the notes of each relay as it answers, without waiting for the slowest one.
    func fetchRumors(since: Int? = nil, signer: PrivateSigner,
                     arrived: (@MainActor ([Rumor]) -> Void)? = nil) async -> [Rumor]? {
        let me = signer.publicKey
        let relays = await ensureOwnInbox(signer: signer)
        var filter = NostrFilter(kinds: [NIP59.giftWrapKind], limit: 500, p: [me])
        if let since { filter.since = since - 2 * 24 * 60 * 60 }
        // Login-protected inboxes only hand the user's notes to the user, so log in as them.
        let search = filter
        var feed: AsyncStream<[NostrEvent]>.Continuation!
        let batches = AsyncStream<[NostrEvent]> { feed = $0 }
        let answers: AsyncStream<[NostrEvent]>.Continuation = feed
        async let everything: [NostrEvent]? = {
            let found = await DirectRelay.queryIfAnswered([search], on: relays, authAs: signer) { answers.yield($0) }
            if let found { answers.yield(found) }
            answers.finish()
            return found
        }()

        var opened = Set<String>()
        var noAnswer = 0   // requests in a row the signer app left unanswered
        var unopened = 0   // notes the signer didn't open: the check isn't complete until it has
        var rumors: [String: Rumor] = [:]
        for await batch in batches {
            var new: [Rumor] = []
            for wrap in batch where opened.insert(wrap.id).inserted
                && wrap.tags.contains(where: { $0.count > 1 && $0[0] == "p" && $0[1] == me }) {
                let known = openedRumor(wrap.id, me: me)
                if known == nil, noAnswer >= 2 { unopened += 1; continue }
                var rumor = known ?? nil
                if known == nil {
                    do {
                        let found = try await NIP59.unwrap(wrap, cipher: signer)
                        noAnswer = 0
                        rumor = found.pubkey == me || found.values("p").contains(me) ? found : nil
                    } catch let error as NIP46Error where error.signerIsAway {
                        // Asking for every other note as well would only wait as long each time.
                        noAnswer += 1
                        unopened += 1
                        continue
                    } catch is CancellationError {
                        unopened += 1
                        continue
                    } catch {}
                    rememberOpened(wrap.id, rumor, me: me)
                }
                guard let rumor else { continue }
                if rumors.updateValue(rumor, forKey: rumor.id) == nil { new.append(rumor) }
            }
            if !new.isEmpty { await arrived?(new) }
        }
        // Nil when the signer app didn't answer too: the notes left unopened are asked for again.
        return await everything == nil || unopened > 0 ? nil : Array(rumors.values)
    }

    /// The user's most recent old NIP-04 messages with anyone, so chats from before NIP-17
    /// survive. Kept small: a signer app has to decrypt each one.
    func fetchAllLegacyMessages(signer: PrivateSigner, limit: Int = 60) async -> [NIP17.Message] {
        let me = signer.publicKey
        let events = await relayPool.query(filters: [
            NostrFilter(authors: [me], kinds: [4], limit: limit),
            NostrFilter(kinds: [4], limit: limit, p: [me])
        ])
        var messages: [NIP17.Message] = []
        for event in events.sorted(by: { $0.created_at > $1.created_at }).prefix(limit) {
            let other = event.pubkey == me
                ? (event.tags.first { $0.count > 1 && $0[0] == "p" }?[1] ?? "")
                : event.pubkey
            guard event.kind == 4, other.count == 64, other != me,
                  event.pubkey == me || event.tags.contains(where: { $0.count > 1 && $0[0] == "p" && $0[1] == me }),
                  let text = try? await signer.nip04Decrypt(event.content, from: other) else { continue }
            messages.append(NIP17.Message(id: event.id, sender: event.pubkey, participants: [me, other],
                                          createdAt: event.created_at, text: text, file: nil, subject: nil,
                                          replyTo: nil, via: .nip04))
        }
        return messages
    }

    // MARK: Voice note files

    /// Downloads and decrypts a voice note. Only call this when the user taps play: fetching
    /// a stranger's file would show the file server the user's address.
    /// The apps record and import up to 100 MB. A server (or a stranger's link) that sends more is cut off.
    private static let largestVoiceNote = 101 * 1024 * 1024

    func loadVoiceNote(_ file: NIP17.FileReference, session: URLSession = .shared) async throws -> Data {
        var lastError: Error = NIP17.FileError.badKey
        for address in [file.url] + file.fallbackURLs {
            guard let url = URLSafety.publicHTTPS(address) else { continue }
            do {
                let (data, response) = try await CappedDownload.data(for: URLRequest(url: url, timeoutInterval: 20), limit: Self.largestVoiceNote, session: session)
                guard let http = response as? HTTPURLResponse, 200..<300 ~= http.statusCode else {
                    throw URLError(.badServerResponse)
                }
                return try NIP17.decryptFile(data, keyHex: file.keyHex, nonceHex: file.nonceHex, expectedSha256: file.sha256)
            } catch { lastError = error }
        }
        throw lastError
    }
}
