import Foundation

// MARK: - Private chats (one to one)
// Turns the private notes in the user's inbox into chats: who you talk to, newest first,
// with unheard dots. Notes from people you don't follow wait in Requests until accepted.
// What stays on this phone only: who you accepted, what you saved, what you've heard, and
// the "only people I follow" choice. Nothing here is published.

@MainActor
final class PrivateChatStore: ObservableObject {
    struct Conversation: Identifiable, Equatable {
        let peer: String
        let messages: [NIP17.Message]   // newest first
        var id: String { peer }
        var latest: NIP17.Message { messages[0] }
    }

    @Published private(set) var messages: [NIP17.Message] = []
    /// Hearts by message id: who reacted.
    @Published private(set) var hearts: [String: Set<String>] = [:]
    /// Zaps inside chats, by zap note id (so our own copy coming back isn't counted twice).
    @Published private(set) var chatZaps: [String: NIP17.ChatZap] = [:]
    @Published private(set) var profiles: [String: UserProfile] = [:]
    @Published private(set) var isLoading = false
    @Published private(set) var lastError: String?
    /// The inbox was read at least once, so an empty list really means no chats.
    @Published private(set) var hasChecked = false
    /// No relay answered the last check.
    @Published private(set) var couldNotCheck = false
    @Published private(set) var accepted: Set<String> = []
    @Published private(set) var saved: Set<String> = []
    @Published private(set) var heard: Set<String> = []
    @Published var onlyPeopleIFollow = false { didSet { persist() } }

    // Groups (on this phone only): groups made here before their first note, name and member
    // changes waiting for the next note, and which groups were joined, left or muted.
    struct LocalGroup: Codable, Equatable {
        var name: String
        var members: [String]
        var updatedAt: Int
    }
    @Published var localGroups: [String: LocalGroup] = [:]
    @Published var acceptedGroups: Set<String> = []
    @Published var leftGroups: Set<String> = []
    @Published var mutedGroups: Set<String> = []
    /// Private chats muted on this phone: no unheard count, and no alert where the phone can tell.
    @Published var mutedPeers: Set<String> = []

    /// People whose Friends clips play in Follow: those you follow, accepted or chose as friends.
    /// A clip from anyone else waits in Requests like any other note.
    @Published var friendsAndFollows: Set<String> = []

    /// MiniPicks clips already decided on, by clip id: "published" or "deleted".
    @Published var decidedPicks: [String: String] = [:]

    /// Your clips you deleted, by clip id: relays may still have the sealed note.
    private var deletedClips: Set<String> = []

    private(set) var myPubkey = ""
    /// Marmot (White Noise) chats, behind the same screens.
    let marmot = MarmotService.shared
    /// MiniPod groups that went out as Marmot groups: Marmot group id -> MiniPod group id.
    @Published var marmotGroups: [String: String] = [:]
    /// Requests to join your groups (from links you made) you said "Not now" to or answered.
    @Published var doneJoins: Set<String> = []
    /// The newest note from someone new, or invite to a group, that was there when Chats was last opened.
    @Published private(set) var newPeopleSeenAt = 0
    /// Groups you asked to join from someone's link, by the link's group reference.
    struct Asked: Codable, Equatable { let name: String; let from: String; let at: Int }
    @Published var asked: [String: Asked] = [:]
    /// Voice notes from invite links, kept only on this phone (the inbox never has them).
    struct LinkNote: Codable, Equatable { let id: String; let from: String; let to: String; let at: Int; let note: InviteLink.Note }
    private var linkNotes: [LinkNote] = []
    /// The account Marmot was last started for.
    private var marmotFor = ""
    /// Our own hearts on Marmot notes: note id -> the reaction's id, so it can be taken back.
    private var myMarmotHearts: [String: String] = [:]
    private var service: PrivateMessageService?
    private var profileService: ProfileService?
    private var lastFetch: Int?
    private var lastRefresh: Date?
    /// Someone asked for a check (a tapped alert) while one was still running.
    private var refreshAgain = false

    // MARK: Setup

    func configure(relayPool: RelayPool, pubkey: String) {
        if service == nil {
            service = PrivateMessageService(relayPool: relayPool)
            profileService = ProfileService(relayPool: relayPool)
        }
        guard pubkey != myPubkey else { return }
        myPubkey = pubkey
        messages = []
        hearts = [:]
        chatZaps = [:]
        lastFetch = nil
        lastRefresh = nil
        hasChecked = false
        couldNotCheck = false
        myMarmotHearts = [:]
        marmotFor = ""
        load()
    }

    // MARK: Chats

    /// One-to-one chats only (groups come separately), newest first, blocked people left out.
    func conversations(follows: Set<String>, blocked: Set<String>) -> [Conversation] {
        Dictionary(grouping: messages.filter { !isFriendsClip($0) && !isPick($0) && $0.participants.count == 2 && $0.groupId == nil && $0.join == nil && !$0.joined && $0.participants.contains(myPubkey) }) {
            $0.participants.first { $0 != myPubkey } ?? ""
        }
        .filter { !$0.key.isEmpty && !blocked.contains($0.key) }
        .map { Conversation(peer: $0.key, messages: $0.value.sorted { $0.createdAt > $1.createdAt }) }
        .sorted { $0.latest.createdAt > $1.latest.createdAt }
    }

    /// A stranger: not followed, not accepted, and never written to by the user.
    func isRequest(_ conversation: Conversation, follows: Set<String>) -> Bool {
        !follows.contains(conversation.peer) && !accepted.contains(conversation.peer)
            && !friendsAndFollows.contains(conversation.peer)
            && !conversation.messages.contains { $0.sender == myPubkey }
    }

    // MARK: Clips for Friends

    /// A clip that belongs in Follow rather than in a chat.
    func isFriendsClip(_ message: NIP17.Message) -> Bool {
        message.clipId != nil && message.isVoiceNote
            && (message.sender == myPubkey || friendsAndFollows.contains(message.sender) || accepted.contains(message.sender))
    }

    /// Your own clip that went to nobody else.
    func isOnlyMe(_ message: NIP17.Message) -> Bool {
        message.sender == myPubkey && message.clipId != nil && message.friendCount == 0
    }

    /// Clips friends shared with you, and your own, newest first. One per clip: sending again after
    /// a missed friend leaves a second copy of your own.
    func friendsClips(blocked: Set<String>) -> [NIP17.Message] {
        var seen = Set<String>()
        return messages.filter { isFriendsClip($0) && !blocked.contains($0.sender) }
            .sorted { ($0.createdAt, $0.friendCount ?? 0) > ($1.createdAt, $1.friendCount ?? 0) }
            .filter { seen.insert($0.sender + ($0.clipId ?? $0.id)).inserted }
    }

    /// The title of the Friends clip a note answers, when that clip is known here.
    func clipTitle(_ message: NIP17.Message) -> String? {
        guard let about = message.aboutClip else { return nil }
        let clip = messages.first { $0.clipId == about && ($0.sender == myPubkey || $0.sender == message.participants.first { $0 != myPubkey }) }
        return clip.map { $0.title ?? "Voice note" } ?? "a clip for friends"
    }

    /// Sends the clip to everyone still waiting for it, and keeps your own copy. One for only you is just kept.
    func sendToFriends(_ clip: PrivateMessageService.FriendsClip, fileURL: URL, signer: PrivateSigner,
                       blossomServers: [String], progress: @escaping @MainActor (Int) -> Void) async throws {
        guard let service, signer.publicKey == myPubkey else { throw PrivateMessageService.SendError.uploadFailed }
        let audio = { try Data(contentsOf: fileURL) }
        let message = clip.onlyMe
            ? try await service.keepForMe(clip, audio: audio, signer: signer, blossomServers: blossomServers)
            : try await service.send(clip, audio: audio, signer: signer, blossomServers: blossomServers, progress: progress)
        guard signer.publicKey == myPubkey else { return }
        try? FileManager.default.copyItem(at: fileURL, to: newLocalFile(for: message.id, like: fileURL))
        messages.insert(message, at: 0)
        heard.insert(message.id)
        persist()
    }

    func chats(follows: Set<String>, blocked: Set<String>) -> [Conversation] {
        conversations(follows: follows, blocked: blocked).filter { !isRequest($0, follows: follows) }
    }

    func requests(follows: Set<String>, blocked: Set<String>) -> [Conversation] {
        guard !onlyPeopleIFollow else { return [] }
        return conversations(follows: follows, blocked: blocked).filter { isRequest($0, follows: follows) }
    }

    /// Notes from people you don't follow and invites to groups that came since Chats was last opened,
    /// for the dot on Chats: someone new here follows nobody yet, so a friend's first note lands there.
    func newPeopleCount(follows: Set<String>, blocked: Set<String>) -> Int {
        newPeopleTimes(follows: follows, blocked: blocked).filter { $0 > newPeopleSeenAt }.count
    }

    func markNewPeopleSeen(follows: Set<String>, blocked: Set<String>) {
        guard let newest = newPeopleTimes(follows: follows, blocked: blocked).max(), newest > newPeopleSeenAt else { return }
        newPeopleSeenAt = newest
        persist()
    }

    private func newPeopleTimes(follows: Set<String>, blocked: Set<String>) -> [Int] {
        requests(follows: follows, blocked: blocked).map(\.latest.createdAt)
            + groupInvites(follows: follows, blocked: blocked).compactMap { $0.latest?.createdAt }
    }

    func conversation(with peer: String) -> Conversation? {
        let found = messages.filter { $0.participants == [myPubkey, peer] && $0.groupId == nil && !isFriendsClip($0) && !isPick($0) }.sorted { $0.createdAt > $1.createdAt }
        return found.isEmpty ? nil : Conversation(peer: peer, messages: found)
    }

    func isUnheard(_ message: NIP17.Message) -> Bool {
        message.sender != myPubkey && !heard.contains(message.id)
    }

    func unheardCount(follows: Set<String>, blocked: Set<String>) -> Int {
        chats(follows: follows, blocked: blocked).filter { !mutedPeers.contains($0.peer) }
            .reduce(0) { $0 + $1.messages.filter(isUnheard).count }
    }

    func toggleMute(peer: String) {
        if mutedPeers.contains(peer) { mutedPeers.remove(peer) } else { mutedPeers.insert(peer) }
        persist()
    }

    func name(for pubkey: String) -> String {
        if pubkey == myPubkey { return "You" }
        if let profile = profiles[pubkey] {
            if let name = profile.displayName, !name.isEmpty { return name }
            if !profile.username.isEmpty, profile.username != NostrName.shortNpub(pubkey) { return profile.username }
        }
        // Someone with no profile name: a plain label, with the key's last 4 characters so two
        // unknown people can still be told apart.
        return "New person …" + String(NostrName.shortNpub(pubkey).suffix(4))
    }

    /// "Sam" from "Sam Lee"; a "New person …xypc" label stays whole.
    func firstName(for pubkey: String) -> String {
        let name = name(for: pubkey)
        return name.hasPrefix("New person …") ? name : (name.components(separatedBy: " ").first ?? "")
    }

    func avatar(for pubkey: String) -> URL? { profiles[pubkey]?.avatarUrl.flatMap(URL.init(string:)) }

    // MARK: Loading

    /// Checks the inbox. A check that ran moments ago is skipped unless `force`, so opening a
    /// menu doesn't redraw it under the user's finger.
    func refresh(signer: PrivateSigner, force: Bool = false) async {
        guard let service else { return }
        startMarmot(signer: signer)
        if isLoading { if force { refreshAgain = true }; return }
        if !force, let lastRefresh, Date().timeIntervalSince(lastRefresh) < 20 { return }
        isLoading = true
        defer { isLoading = false }
        repeat {
            refreshAgain = false
            lastRefresh = Date()
            await checkInbox(service, signer: signer)
        } while refreshAgain && signer.publicKey == myPubkey
    }

    private func checkInbox(_ service: PrivateMessageService, signer: PrivateSigner) async {
        let since = lastFetch
        let started = Int(Date().timeIntervalSince1970)
        async let rumorsTask = service.fetchRumors(since: since, signer: signer) { [weak self] rumors in
            guard let self, signer.publicKey == self.myPubkey else { return }
            self.add(rumors)
            Task { await self.loadProfiles() }
        }
        async let legacyTask: [NIP17.Message] = since == nil ? service.fetchAllLegacyMessages(signer: signer) : []
        let (found, legacy) = await (rumorsTask, legacyTask)
        // Another account took over while waiting: these notes aren't for it.
        guard signer.publicKey == myPubkey else { lastRefresh = nil; return }
        // No relay answered: ask for the same period next time, or a note sent meanwhile is missed.
        if found != nil { lastFetch = started; hasChecked = true }
        couldNotCheck = found == nil
        // Hearts can be added and taken back, so the whole answer is applied again in order.
        add(found ?? [], legacy: legacy)
        await loadProfiles()
    }

    private func add(_ unsorted: [Rumor], legacy: [NIP17.Message] = []) {
        let rumors = unsorted.sorted { $0.created_at < $1.created_at }
        var byId = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        for message in rumors.compactMap(NIP17.parse) + legacy { byId[message.id] = message }
        // Only your own word deletes a clip, and only one of yours.
        let deletions = rumors.filter { $0.pubkey == myPubkey }.compactMap(NIP17.deletedClip)
        if !deletedClips.isSuperset(of: deletions) { deletedClips.formUnion(deletions); persist() }
        let gone = byId.values.filter { $0.sender == myPubkey && deletedClips.contains($0.clipId ?? "") }
        for message in gone { byId[message.id] = nil; forgetFile(message) }
        messages = byId.values.sorted { $0.createdAt > $1.createdAt }

        var newHearts = hearts
        for rumor in rumors where rumor.kind == NostrKind.reaction {
            guard let target = rumor.value(NIP17.aboutClipTag)
                    ?? rumor.tags.last(where: { $0.count > 1 && $0[0] == "e" })?[1] else { continue }
            if rumor.content == "-" { newHearts[target]?.remove(rumor.pubkey) } else { newHearts[target, default: []].insert(rumor.pubkey) }
        }
        hearts = newHearts
        var newZaps = chatZaps
        for zap in rumors.compactMap(NIP17.parseZap) { newZaps[zap.id] = zap }
        chatZaps = newZaps
        answeredInvites(rumors.compactMap(NIP17.parse))
    }

    /// Deletes one of your Friends or Only me clips from your devices and the servers. Throws, with nothing deleted, when no relay took it.
    /// Returns whether the servers confirmed its file is gone too.
    func deleteOwnClip(_ message: NIP17.Message, signer: PrivateSigner) async throws -> Bool {
        guard let service, signer.publicKey == myPubkey, message.sender == myPubkey, let clipId = message.clipId else { throw PrivateMessageService.SendError.uploadFailed }
        let clean = try await service.deleteClip(message, signer: signer)
        guard signer.publicKey == myPubkey else { return clean }
        deletedClips.insert(clipId)
        for copy in messages where copy.sender == myPubkey && copy.clipId == clipId {
            saved.remove(copy.id)
            forgetFile(copy)
        }
        messages.removeAll { $0.sender == myPubkey && $0.clipId == clipId }
        persist()
        return clean
    }

    private func forgetFile(_ message: NIP17.Message) {
        try? FileManager.default.removeItem(at: localFile(for: message.id))
    }

    // MARK: Invite links (docs/invites.md)

    private func linkMessage(_ n: LinkNote) -> NIP17.Message {
        NIP17.Message(id: n.id, sender: n.from, participants: [n.from, n.to], createdAt: n.at, text: nil,
                      file: InviteLink.file(n.note), subject: nil, replyTo: nil, via: .nip17, fromInvite: true)
    }

    private func keep(_ n: LinkNote) {
        guard !linkNotes.contains(where: { $0.id == n.id }) else { return }
        linkNotes.append(n)
        messages = (messages + [linkMessage(n)]).sorted { $0.createdAt > $1.createdAt }
    }

    /// Someone answered a link you made: they're no longer a stranger, and the note from the link
    /// joins your chat with them. Only links still working count (7 days). A note's link is for one
    /// person, so their first reply also ends it.
    private func answeredInvites(_ found: [NIP17.Message]) {
        var changed = false
        for m in found where m.join == nil && m.sender != myPubkey {
            guard let id = m.invite, let mine = InviteBook.working(myPubkey, id: id), mine.group == nil else { continue }
            if !m.joined { InviteBook.stop(myPubkey, id: id, answered: true) }
            if accepted.contains(m.sender) { continue }
            accepted.insert(m.sender)
            if let note = mine.note { keep(LinkNote(id: "link-\(id)-\(m.sender.prefix(8))", from: myPubkey, to: m.sender, at: mine.createdAt, note: note)) }
            changed = true
        }
        if changed { persist() }
    }

    /// Someone's link opened here: they count as someone you chose, and their note waits in your chat.
    func openInvite(_ link: InviteLink) {
        guard !myPubkey.isEmpty, link.from != myPubkey else { return }
        accepted.insert(link.from)
        if let note = link.note, link.group == nil {
            let n = LinkNote(id: "link-\(link.id)-\(myPubkey.prefix(8))", from: link.from, to: myPubkey, at: Int(Date().timeIntervalSince1970), note: note)
            keep(n)
            heard.remove(n.id)
        }
        persist()
        Task { await loadProfiles([link.from]) }
    }

    /// The id of the link to name in the first note back to someone whose link brought you here.
    func inviteToAnswer(_ peer: String) -> String? {
        guard let link = messages.first(where: { $0.fromInvite && $0.sender == peer }),
              !messages.contains(where: { $0.sender == myPubkey && $0.participants.contains(peer) && !$0.fromInvite && !$0.joined }) else { return nil }
        return link.id.split(separator: "-").dropFirst().first.map(String.init)
    }

    /// Asks the link's maker to add you to their group.
    func askToJoin(_ link: InviteLink, signer: PrivateSigner) async throws {
        guard let group = link.group, let service else { return }
        let owner = myPubkey
        guard let sent = await service.sendJoinRequest(to: link.from, invite: link.id, group: group.id, signer: signer) else {
            throw PrivateMessageService.SendError.uploadFailed
        }
        guard myPubkey == owner else { return }
        messages.insert(sent, at: 0)
        asked[group.id] = Asked(name: group.name, from: link.from, at: Int(Date().timeIntervalSince1970))
        persist()
    }

    /// People asking to join one of your groups by a link you made, newest first.
    func joinRequests(blocked: Set<String>) -> [(message: NIP17.Message, group: Group)] {
        let all = allGroups(blocked: blocked)
        var seen = Set<String>()
        return messages.compactMap { m in
            guard let join = m.join, let id = m.invite, m.sender != myPubkey, !doneJoins.contains(m.id), !blocked.contains(m.sender),
                  let mine = InviteBook.working(myPubkey, id: id), mine.ref == join,
                  let group = all.first(where: { $0.id == mine.group }), !group.members.contains(m.sender),
                  seen.insert(m.sender + group.id).inserted else { return nil }
            return (m, group)
        }
    }

    /// People who joined MiniPod from a link of yours, newest first. A few at most: your own link is
    /// public, so strangers could send these too.
    func joinedFromLinks(blocked: Set<String>) -> [NIP17.Message] {
        let now = Int(Date().timeIntervalSince1970)
        var seen = Set<String>()
        return Array(messages.filter {
            $0.joined && $0.sender != myPubkey && !doneJoins.contains($0.id) && !blocked.contains($0.sender)
                && now - $0.createdAt < 30 * 86400 && seen.insert($0.sender).inserted
        }.prefix(3))
    }

    /// Says yes to someone: their notes come to Chats, not Requests.
    func acceptPerson(_ pubkey: String) {
        accepted.insert(pubkey)
        persist()
    }

    /// A new account made from someone's link lets that person know.
    func tellInviter(_ inviter: String, invite: String?, signer: PrivateSigner) async {
        for _ in 0..<3 {
            if let service, await service.sendJoined(to: inviter, invite: invite, signer: signer) { return }
            try? await Task.sleep(nanoseconds: 4_000_000_000)
        }
    }

    func doneWithJoin(_ id: String) {
        doneJoins.insert(id)
        persist()
    }

    /// Groups you asked to join and aren't in yet (for 7 days).
    func waitingToJoin(blocked: Set<String>) -> [(id: String, asked: Asked)] {
        let now = Int(Date().timeIntervalSince1970)
        let all = allGroups(blocked: blocked)
        return asked.filter { _, a in now - a.at < InviteLink.days * 86400 && !all.contains { $0.members.contains(a.from) && $0.lastActivity >= a.at } }
            .map { ($0.key, $0.value) }.sorted { $0.asked.at > $1.asked.at }
    }

    /// The link's voice note, downloaded and unscrambled into a file to play.
    func linkAudio(_ link: InviteLink) async throws -> URL {
        guard let note = link.note, let service else { throw NIP17.FileError.badKey }
        let data = try await service.loadVoiceNote(InviteLink.file(note))
        let url = newLocalFile(for: "link-" + link.id, type: Self.audioType(of: data))
        try data.write(to: url, options: [.atomic, .completeFileProtection])
        return url
    }

    /// A link that carries this voice note, for one person not on MiniPod yet. The note goes up scrambled.
    func makeNoteLink(_ audio: URL, seconds: Int, signer: PrivateSigner) async throws -> InviteBook.Made {
        guard let service else { throw PrivateMessageService.SendError.uploadFailed }
        let up = try await service.uploadForInvite(try Data(contentsOf: audio), signer: signer)
        let note = InviteLink.Note(sha256: up.note.sha256, keyHex: up.note.keyHex, nonceHex: up.note.nonceHex, duration: seconds, origin: up.note.origin)
        do { return try await makeLink(InviteLink(from: myPubkey, id: Self.linkId(), note: note), group: nil, fileKey: up.fileKey, signer: signer) } catch {
            await BlossomUploader.deletePrivateNote(sha256: note.sha256, keyHex: up.fileKey)
            throw error
        }
    }

    /// The group's link: the one it has, or a new one.
    func groupLink(_ group: Group, signer: PrivateSigner) async throws -> InviteBook.Made {
        if let there = InviteBook.groupLink(myPubkey, group: group.id) { return there }
        let inside = InviteLink.Group(id: UUID().uuidString.lowercased(), name: group.name.isEmpty ? "Group" : group.name)
        return try await makeLink(InviteLink(from: myPubkey, id: Self.linkId(), group: inside), group: group.id, fileKey: nil, signer: signer)
    }

    private static func linkId() -> String { NIP19.bytesToHex((0..<8).map { _ in UInt8.random(in: 0...255) }) }
    private func makeLink(_ invite: InviteLink, group: String?, fileKey: String?, signer: PrivateSigner) async throws -> InviteBook.Made {
        // The signer's own account, even if another one is chosen while this waits.
        let me = signer.publicKey
        guard me == invite.from else { throw ShortLinks.Trouble.offline }
        let made = try await ShortLinks.make(invite, signer: signer)
        let kept = InviteBook.Made(id: invite.id, group: group, ref: invite.group?.id, createdAt: Int(Date().timeIntervalSince1970), note: invite.note,
                                   url: made.link.url.absoluteString, code: made.link.code, offKey: made.off, fileKey: fileKey)
        InviteBook.add(kept, me)
        return kept
    }

    private func loadProfiles() async {
        guard let profileService else { return }
        let people = Set(messages.flatMap(\.participants)).subtracting([myPubkey]).subtracting(profiles.keys)
        guard !people.isEmpty else { return }
        for profile in await profileService.fetchProfiles(pubkeys: Array(people)) { profiles[profile.id] = profile }
    }

    /// Finds people to message who aren't followed: a pasted npub (or hex key), or a name search.
    func searchPeople(_ raw: String) async -> [String] {
        var query = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if query.lowercased().hasPrefix("nostr:") { query = String(query.dropFirst(6)) }
        if query.lowercased().hasPrefix("npub1"), let decoded = try? NIP19.decode(query), decoded.hrp == "npub" {
            await loadProfiles([decoded.hex])
            return [decoded.hex]
        }
        if query.count == 64, query.allSatisfy(\.isHexDigit) {
            await loadProfiles([query.lowercased()])
            return [query.lowercased()]
        }
        guard query.count >= 2, let profileService else { return [] }
        let found = await profileService.searchProfiles(query: query, limit: 12)
        for profile in found { profiles[profile.id] = profile }
        return found.map(\.id).filter { $0 != myPubkey }
    }

    func loadProfiles(_ pubkeys: [String]) async {
        guard let profileService else { return }
        let missing = pubkeys.filter { profiles[$0] == nil }
        guard !missing.isEmpty else { return }
        for profile in await profileService.fetchProfiles(pubkeys: missing) { profiles[profile.id] = profile }
    }

    // MARK: Marmot

    /// Starts Marmot for this account in the background; its chats join the list when ready.
    private func startMarmot(signer: PrivateSigner) {
        let me = signer.publicKey
        guard MarmotService.isSupported, me == myPubkey, marmotFor != me, let service else { return }
        marmotFor = me
        Task {
            do {
                let inbox = await service.ensureOwnInbox(signer: signer)
                try await marmot.connect(signer: signer, inbox: inbox)
                marmot.onChange = { [weak self] in Task { @MainActor in await self?.syncMarmot() } }
                await syncMarmot()
            } catch {
                print("[Marmot] couldn't start: \(error)")
                if marmotFor == me { marmotFor = "" }   // tried again at the next check
            }
        }
    }

    var marmotReady: Bool { marmot.isReady && marmot.accountHex == myPubkey }

    /// Puts Marmot's chats into `messages`, next to the NIP-17 ones.
    func syncMarmot() async {
        let me = myPubkey
        guard marmotReady else { return }
        let joined = acceptedGroups.compactMap { marmotGroup(of: $0) }
        let chats = await marmot.chats(blocked: BlockList.current, known: friendsAndFollows.union(accepted), joined: Set(joined))
        guard myPubkey == me else { return }
        let notes: [NIP17.Message] = chats.flatMap { chat in
            chat.messages.map { note in
                guard let local = marmotGroups[chat.groupIdHex], note.groupId != nil else { return note }
                var mapped = note
                mapped.groupId = local
                return mapped
            }
        }
        messages = (messages.filter { $0.via != .marmot } + notes).sorted { $0.createdAt > $1.createdAt }
        // Hearts: the latest reaction of each person on each note counts; "-" takes it back.
        var newHearts: [String: Set<String>] = [:]
        var mine: [String: String] = [:]
        for r in chats.flatMap(\.reactions) {
            if r.content == "-" { newHearts[r.target, default: []].remove(r.sender) } else { newHearts[r.target, default: []].insert(r.sender) }
            if r.sender == me { if r.content == "-" { mine[r.target] = nil } else { mine[r.target] = r.id } }
        }
        myMarmotHearts = mine
        let marmotIds = Set(notes.map(\.id))
        hearts = hearts.filter { !marmotIds.contains($0.key) }.merging(newHearts.filter { marmotIds.contains($0.key) }) { _, new in new }
        await loadProfiles(Array(Set(notes.flatMap(\.participants))))
    }

    /// The Marmot group behind a group id, when it is one.
    func marmotGroup(of groupId: String) -> String? {
        if groupId.hasPrefix(MarmotConstants.groupPrefix) { return String(groupId.dropFirst(MarmotConstants.groupPrefix.count)) }
        return marmotGroups.first { $0.value == groupId }?.key
    }

    /// Whether a note to `peer` goes by Marmot: when a Marmot chat with them is open already, or
    /// they publish a Marmot join key (so White Noise people get it). Otherwise NIP-17, as before.
    private func goesByMarmot(_ peer: String) async -> Bool {
        guard marmotReady else { return false }
        if marmot.directChat(peer) != nil { return true }
        return await marmot.hasJoinKey(peer)
    }

    func sendByMarmot(fileURL: URL, mimeType: String, duration: Int, groupIdHex: () async throws -> String) async throws {
        // Sending waits; someone may switch accounts meanwhile. The result is only kept here while
        // the account that sent it is still the one in use (it shows when that account is back).
        let owner = myPubkey
        let audio = try Data(contentsOf: fileURL)
        let gid = try await groupIdHex()
        guard myPubkey == owner else { throw PrivateMessageService.SendError.uploadFailed }
        if let id = try await marmot.sendVoiceNote(groupIdHex: gid, audio: audio, mimeType: mimeType, seconds: duration),
           myPubkey == owner {
            try? FileManager.default.copyItem(at: fileURL, to: newLocalFile(for: id, like: fileURL))
            heard.insert(id)
            persist()
        }
        await syncMarmot()
    }

    // MARK: Sending

    func sendVoiceNote(fileURL: URL, mimeType: String, duration: Int, to recipients: [String],
                       subject: String? = nil, groupId: String? = nil, replyTo: String? = nil, aboutClip: String? = nil,
                       signer: PrivateSigner, blossomServers: [String]) async throws {
        guard let service else { return }
        let people = Array(Set(recipients).subtracting([myPubkey]))
        // The first answer to someone's link goes as NIP-17: it has to name the link.
        if groupId == nil, aboutClip == nil, people.count == 1, Set(recipients).count == 1, inviteToAnswer(people[0]) == nil, await goesByMarmot(people[0]) {
            let peer = people[0]
            try await sendByMarmot(fileURL: fileURL, mimeType: mimeType, duration: duration) { try await self.marmot.startDirect(peer) }
            return
        }
        let owner = myPubkey
        guard signer.publicKey == owner else { throw PrivateMessageService.SendError.uploadFailed }
        let audio = try Data(contentsOf: fileURL)
        let answering = groupId == nil && people.count == 1 ? inviteToAnswer(people[0]) : nil
        let message = try await service.sendVoiceNote(audio: audio, mimeType: mimeType, durationSeconds: duration,
                                                      to: recipients, subject: subject, groupId: groupId, replyTo: replyTo, aboutClip: aboutClip,
                                                      invite: answering,
                                                      signer: signer, blossomServers: blossomServers)
        // Sent. Kept here only for the account that sent it; another account in use by now never gets it.
        guard myPubkey == owner else { return }
        // Our own note plays straight from the recording; no need to download it again.
        try? FileManager.default.copyItem(at: fileURL, to: newLocalFile(for: message.id, like: fileURL))
        messages.insert(message, at: 0)
        heard.insert(message.id)
        persist()
    }

    /// Re-sends earlier notes to people just added. `last` nil means all of them.
    func shareEarlierNotes(in groupId: String, with people: [String], last: Int?, signer: PrivateSigner,
                           blocked: Set<String>) async throws -> Int {
        // Marmot groups don't pass history on: new people hear what's sent from now on.
        guard let service, marmotGroup(of: groupId) == nil,
              let group = group(groupId, blocked: blocked), groupId.hasPrefix("room:") == false else { return 0 }
        let voice = group.messages.filter { $0.isVoiceNote && !people.contains($0.speaker) }   // newest first
        let notes = Array((last.map { Array(voice.prefix($0)) } ?? voice).reversed())
        guard !notes.isEmpty, signer.publicKey == myPubkey else { return 0 }
        let owner = myPubkey
        let notice = try await service.shareEarlierNotes(notes, with: people, members: Array(group.members),
                                                         groupId: groupId, subject: group.name, signer: signer)
        guard myPubkey == owner else { return notice.sharedNotes ?? 0 }
        messages.insert(notice, at: 0)
        persist()
        return notice.sharedNotes ?? 0
    }

    func toggleHeart(_ message: NIP17.Message, signer: PrivateSigner) async -> Bool {
        guard let service, signer.publicKey == myPubkey else { return false }
        let owner = myPubkey
        let key = message.reactionKey
        let wasOn = hearts[key]?.contains(myPubkey) ?? false
        if wasOn { hearts[key]?.remove(myPubkey) } else { hearts[key, default: []].insert(myPubkey) }
        let ok: Bool
        if message.via == .marmot {
            if wasOn, let reaction = myMarmotHearts[message.id] { ok = await marmot.unreact(reaction, on: message.id) }
            else if wasOn { ok = true }
            else { ok = await marmot.react(message.id, emoji: "❤️") }
        } else {
            ok = await service.sendReaction(to: message, content: wasOn ? "-" : "❤️", signer: signer)
        }
        guard myPubkey == owner else { return ok }
        if !ok { if wasOn { hearts[key, default: []].insert(myPubkey) } else { hearts[key]?.remove(myPubkey) } }
        return ok
    }

    func hasHeart(_ message: NIP17.Message) -> Bool { hearts[message.reactionKey]?.contains(myPubkey) ?? false }

    // MARK: Zaps

    /// Sats zapped on a note, by everyone in the chat.
    func zapSats(_ message: NIP17.Message) -> Int {
        chatZaps.values.filter { $0.target == message.reactionKey }
            .reduce(0) { min(Bolt11.maxSats, $0 + min(Bolt11.maxSats, $1.sats)) }
    }

    func hasZapped(_ message: NIP17.Message) -> Bool {
        chatZaps.values.contains { $0.target == message.reactionKey && $0.sender == myPubkey }
    }

    /// The Lightning address of the person who sent the note, from their public profile.
    func lightningAddress(for pubkey: String) -> String? {
        guard let address = profiles[pubkey]?.lud16?.trimmingCharacters(in: .whitespaces), !address.isEmpty else { return nil }
        return address
    }

    /// Pays the note's sender from the connected wallet, then tells the room. The payment goes
    /// straight to their Lightning address; no public zap receipt is made.
    func zap(_ message: NIP17.Message, sats: Int, wallet: NWCClient, signer: PrivateSigner) async throws {
        guard let service else { return }
        // Paid by, told as and shown for the account that tapped zap, never one switched to meanwhile.
        let payer = myPubkey
        guard signer.publicKey == payer else { throw ChatZapError.accountChanged }
        guard let address = lightningAddress(for: message.sender) else { throw ZapError.noLightningAddress }
        let invoice = try await LNURLPay.invoice(lightningAddress: address, amountSats: sats)
        guard myPubkey == payer else { throw ChatZapError.accountChanged }
        _ = try await wallet.payInvoice(invoice)
        guard myPubkey == payer else { return }
        // Paid: show it here even if telling the room fails.
        let local = Rumor(pubkey: payer, kind: NIP17.chatMessageKind,
                          tags: [["e", message.reactionKey], [NIP17.zapTag, String(sats)], ["bolt11", invoice]], content: "")
        if let sent = await service.sendZapNote(to: message, sats: sats, invoice: invoice, signer: signer),
           let zap = NIP17.parseZap(sent) {
            chatZaps[zap.id] = zap
        } else if let zap = NIP17.parseZap(local) {
            chatZaps[zap.id] = zap
            throw ChatZapError.paidButNotTold
        }
    }

    enum ChatZapError: LocalizedError {
        case paidButNotTold, accountChanged
        var errorDescription: String? {
            switch self {
            case .paidButNotTold: return "Paid, but the chat couldn't be told. Only you can see this zap."
            case .accountChanged: return "You switched accounts while this was getting ready, so nothing was paid."
            }
        }
    }

    // MARK: On this phone only

    func accept(_ peer: String) {
        accepted.insert(peer)
        persist()
        Task { await syncMarmot() }   // joins their chat now, if it was an invite
    }

    func toggleSaved(_ message: NIP17.Message) {
        if saved.contains(message.id) { saved.remove(message.id) } else { saved.insert(message.id) }
        persist()
    }

    func markHeard(_ message: NIP17.Message) {
        guard !heard.contains(message.id) else { return }
        heard.insert(message.id)
        persist()
    }

    // MARK: Voice note files

    /// The decrypted note on this phone, downloading it first if needed. Only called when the
    /// user plays it, so a stranger's file server never learns the user's address unasked.
    func audioFile(for message: NIP17.Message) async throws -> URL {
        let url = localFile(for: message.id)
        if FileManager.default.fileExists(atPath: url.path) {
            // Saved by an older version, which called every file .m4a.
            let named = newLocalFile(for: message.id, like: url)
            guard named != url else { return url }
            try FileManager.default.moveItem(at: url, to: named)
            return named
        }
        let data: Data
        if message.via == .marmot {
            data = try await marmot.download(message.id)
        } else {
            guard let service, let file = message.file else { throw NIP17.FileError.badKey }
            data = try await service.loadVoiceNote(file)
        }
        let saved = newLocalFile(for: message.id, type: Self.audioType(of: data))
        try data.write(to: saved, options: [.atomic, .completeFileProtection])
        return saved
    }

    /// Where the note's audio is on this phone, or will be. iPhones open a file by its name's ending,
    /// and notes from the website or an uploaded file can be MP3 or WAV.
    func localFile(for id: String) -> URL {
        let usual = newLocalFile(for: id)
        if FileManager.default.fileExists(atPath: usual.path) { return usual }
        return Self.otherTypes.lazy.map { self.newLocalFile(for: id, type: $0) }
            .first { FileManager.default.fileExists(atPath: $0.path) } ?? usual
    }

    private static let otherTypes = ["mp3", "wav", "aac", "caf", "aif", "flac"]

    func newLocalFile(for id: String, like original: URL) -> URL {
        let head = (try? FileHandle(forReadingFrom: original)).flatMap { handle -> Data? in
            defer { try? handle.close() }
            return try? handle.read(upToCount: 16)
        }
        return newLocalFile(for: id, type: head.map(Self.audioType) ?? "m4a")
    }

    /// The kind of audio, from its first bytes: the sender's word for it may be wrong.
    static func audioType(of data: Data) -> String {
        let head = [UInt8](data.prefix(12))
        func starts(_ text: String, at: Int = 0) -> Bool { head.dropFirst(at).starts(with: Array(text.utf8)) }
        if starts("RIFF") { return "wav" }
        if starts("ID3") { return "mp3" }
        if starts("caff") { return "caf" }
        if starts("FORM") { return "aif" }
        if starts("fLaC") { return "flac" }
        // Raw AAC and MP3 both start with a run of set bits; the two layer bits tell them apart.
        if head.count > 1, head[0] == 0xFF, head[1] & 0xE0 == 0xE0 { return head[1] & 0x06 == 0 ? "aac" : "mp3" }
        return "m4a"
    }

    private func newLocalFile(for id: String, type: String = "m4a") -> URL {
        let folder = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PrivateNotes", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder.appendingPathComponent(id + "." + type)
    }

    // MARK: Persistence (per account, on this phone)

    private var storageKey: String { "minipod.private." + myPubkey.prefix(16) }

    /// True while load() fills the lists, so a didSet can't save half-loaded (empty) lists.
    private var isRestoring = false

    private func load() {
        isRestoring = true
        defer { isRestoring = false }
        let stored = UserDefaults.standard.dictionary(forKey: storageKey) ?? [:]
        accepted = Set(stored["accepted"] as? [String] ?? [])
        saved = Set(stored["saved"] as? [String] ?? [])
        heard = Set(stored["heard"] as? [String] ?? [])
        onlyPeopleIFollow = stored["onlyFollow"] as? Bool ?? false
        acceptedGroups = Set(stored["acceptedGroups"] as? [String] ?? [])
        leftGroups = Set(stored["leftGroups"] as? [String] ?? [])
        mutedGroups = Set(stored["mutedGroups"] as? [String] ?? [])
        mutedPeers = Set(stored["mutedPeers"] as? [String] ?? [])
        decidedPicks = stored["decidedPicks"] as? [String: String] ?? [:]
        marmotGroups = stored["marmotGroups"] as? [String: String] ?? [:]
        deletedClips = Set(stored["deletedClips"] as? [String] ?? [])
        doneJoins = Set(stored["doneJoins"] as? [String] ?? [])
        newPeopleSeenAt = stored["newPeopleSeenAt"] as? Int ?? 0
        asked = (stored["asked"] as? Data).flatMap { try? JSONDecoder().decode([String: Asked].self, from: $0) } ?? [:]
        linkNotes = (stored["linkNotes"] as? Data).flatMap { try? JSONDecoder().decode([LinkNote].self, from: $0) } ?? []
        messages = (messages.filter { !$0.fromInvite } + linkNotes.map(linkMessage)).sorted { $0.createdAt > $1.createdAt }
        if let data = stored["localGroups"] as? Data,
           let groups = try? JSONDecoder().decode([String: LocalGroup].self, from: data) {
            localGroups = groups
        } else {
            localGroups = [:]
        }
    }

    func persist() {
        guard !myPubkey.isEmpty, !isRestoring else { return }
        let values: [String: Any] = [
            "accepted": Array(accepted),
            "saved": Array(saved),
            "heard": Array(heard.suffix(2000)),
            "onlyFollow": onlyPeopleIFollow,
            "acceptedGroups": Array(acceptedGroups),
            "leftGroups": Array(leftGroups),
            "mutedGroups": Array(mutedGroups),
            "mutedPeers": Array(mutedPeers),
            "decidedPicks": decidedPicks,
            "marmotGroups": marmotGroups,
            "deletedClips": Array(deletedClips),
            "doneJoins": Array(doneJoins.suffix(500)),
            "newPeopleSeenAt": newPeopleSeenAt,
            "asked": (try? JSONEncoder().encode(asked)) ?? Data(),
            "linkNotes": (try? JSONEncoder().encode(linkNotes.suffix(200))) ?? Data(),
            "localGroups": (try? JSONEncoder().encode(localGroups)) ?? Data()
        ]
        UserDefaults.standard.set(values, forKey: storageKey)
    }
}

extension NIP17.Message {
    /// "Voice note · 0:24", or the text itself.
    var summary: String {
        if let text { return text }
        guard let seconds = file?.durationSeconds else { return isVoiceNote ? "Voice note" : "File" }
        return "Voice note · \(seconds / 60):" + String(format: "%02d", seconds % 60)
    }

    var age: String {
        let diff = Date().timeIntervalSince1970 - TimeInterval(createdAt)
        if diff < 60 { return "now" }
        if diff < 3600 { return "\(Int(diff / 60))m" }
        if diff < 86400 { return "\(Int(diff / 3600))h" }
        return "\(Int(diff / 86400))d"
    }
}
