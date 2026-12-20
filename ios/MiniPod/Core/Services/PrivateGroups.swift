import Foundation

// MARK: - Groups (NIP-17 rooms of up to NIP17.maxParticipants people)
// A group is the notes that share MiniPod's group id, or, for notes from other apps, the same
// set of people. NIP-17 starts a new room whenever people change; the group id keeps it one chat,
// and "Lena added Kofi" lines show where the people changed. Nothing is sent until the first note:
// a new name or new people ride along with the next note.

extension PrivateChatStore {
    struct Group: Identifiable, Equatable {
        struct Line: Equatable {
            let text: String
            let createdAt: Int
            /// The note the line sits above (the first note after the change).
            let beforeMessageId: String
        }

        let id: String
        let name: String
        let members: Set<String>        // the user included
        let messages: [NIP17.Message]   // newest first
        let lines: [Line]
        /// Who started it: the sender of the first note, or the user for a group made here.
        let creator: String

        var others: [String] { members.sorted() }
        var latest: NIP17.Message? { messages.first }
        var lastActivity: Int { latest?.createdAt ?? 0 }
    }

    private func groupKey(_ message: NIP17.Message) -> String {
        message.groupId ?? "room:" + message.roomKey
    }

    /// Every group the user is in, newest first. Left groups are dropped.
    func allGroups(blocked: Set<String>) -> [Group] {
        let groupMessages = messages.filter { ($0.participants.count > 2 || $0.groupId != nil) && $0.participants.contains(myPubkey) }
        var byKey = Dictionary(grouping: groupMessages, by: groupKey)
        for key in localGroups.keys where byKey[key] == nil { byKey[key] = [] }

        return byKey.compactMap { key, notes -> Group? in
            guard !leftGroups.contains(key) else { return nil }
            let oldestFirst = notes.sorted { $0.createdAt < $1.createdAt }
            let local = localGroups[key]
            let latest = oldestFirst.last
            if let creator = oldestFirst.first?.sender, blocked.contains(creator) { return nil }

            // The newest of: a change made here, or the latest note.
            let members: Set<String>
            if let local, local.updatedAt >= (latest?.createdAt ?? 0) {
                members = Set(local.members + [myPubkey])
            } else {
                members = latest?.participants ?? [myPubkey]
            }
            let lastSubject = oldestFirst.last { $0.subject?.isEmpty == false }
            let name: String
            if let local, local.updatedAt >= (lastSubject?.createdAt ?? 0) {
                name = local.name
            } else if let subject = lastSubject?.subject {
                name = subject
            } else {
                name = members.subtracting([myPubkey]).map { self.firstName(for: $0) }
                    .sorted().prefix(3).joined(separator: ", ")
            }

            var lines: [Group.Line] = []
            for (previous, note) in zip(oldestFirst, oldestFirst.dropFirst()) {
                let added = note.participants.subtracting(previous.participants)
                let removed = previous.participants.subtracting(note.participants)
                let who = note.sender == myPubkey ? "You" : self.firstName(for: note.sender)
                if note.sharedNotes != nil {
                    // A notice: it shows only as this line, above the next note.
                    let to = added.isEmpty ? "" : (added.contains(myPubkey) ? " you" : " " + names(added))
                    let text = (added.isEmpty ? "\(who) shared earlier notes" : "\(who) added\(to) and shared earlier notes")
                    let next = oldestFirst.first { $0.createdAt >= note.createdAt && $0.sharedNotes == nil && $0.id != note.id }
                    lines.append(Group.Line(text: text, createdAt: note.createdAt, beforeMessageId: next?.id ?? "end"))
                } else if previous.sharedNotes != nil {
                    // The notice already said who was added.
                } else if !added.isEmpty {
                    lines.append(Group.Line(text: "\(who) added \(names(added))", createdAt: note.createdAt, beforeMessageId: note.id))
                }
                if !removed.isEmpty {
                    lines.append(Group.Line(text: "\(names(removed)) left", createdAt: note.createdAt, beforeMessageId: note.id))
                }
            }

            return Group(id: key, name: name, members: members,
                         messages: oldestFirst.reversed().filter { $0.sharedNotes == nil }, lines: lines,
                         creator: oldestFirst.first?.sender ?? myPubkey)
        }
        .sorted { max($0.lastActivity, localGroups[$0.id]?.updatedAt ?? 0) > max($1.lastActivity, localGroups[$1.id]?.updatedAt ?? 0) }
    }

    private func names(_ people: Set<String>) -> String {
        let list = people.map { firstName(for: $0) }.sorted()
        return list.count <= 2 ? list.joined(separator: " and ") : "\(list[0]), \(list[1]) and \(list.count - 2) more"
    }

    /// Someone you don't follow added you, and you haven't joined, written or made it yourself.
    func isGroupInvite(_ group: Group, follows: Set<String>) -> Bool {
        // You asked to join it from their link.
        if asked.values.contains(where: { group.members.contains($0.from) && group.lastActivity >= $0.at }) { return false }
        return !acceptedGroups.contains(group.id) && localGroups[group.id] == nil
            && !group.messages.contains { $0.sender == myPubkey } && !follows.contains(group.creator)
    }

    func groups(follows: Set<String>, blocked: Set<String>) -> [Group] {
        allGroups(blocked: blocked).filter { !isGroupInvite($0, follows: follows) }
    }

    func groupInvites(follows: Set<String>, blocked: Set<String>) -> [Group] {
        guard !onlyPeopleIFollow else { return [] }
        return allGroups(blocked: blocked).filter { isGroupInvite($0, follows: follows) }
    }

    func group(_ id: String, blocked: Set<String>) -> Group? {
        allGroups(blocked: blocked).first { $0.id == id }
    }

    func groupUnheard(follows: Set<String>, blocked: Set<String>) -> Int {
        groups(follows: follows, blocked: blocked)
            .filter { !mutedGroups.contains($0.id) }
            .reduce(0) { $0 + $1.messages.filter(isUnheard).count }
    }

    // MARK: Changes (sent with the next note)

    @discardableResult
    func createGroup(name: String, members: [String]) -> String {
        let id = UUID().uuidString.lowercased()
        localGroups[id] = LocalGroup(name: name, members: Array(Set(members).subtracting([myPubkey])),
                                     updatedAt: Int(Date().timeIntervalSince1970))
        persist()
        return id
    }

    func addMembers(_ people: [String], to group: Group) {
        if let hex = marmotGroup(of: group.id) {
            // Marmot adds them at once (with an invite); the list updates when they're in.
            let added = people.filter { !group.members.contains($0) }
            guard group.members.union(people).count <= NIP17.maxParticipants else { return }
            Task { await marmot.invite(groupIdHex: hex, people: added); await syncMarmot() }
            return
        }
        var local = localGroups[group.id] ?? LocalGroup(name: group.name, members: [], updatedAt: 0)
        let all = group.members.union(people).subtracting([myPubkey])
        guard all.count + 1 <= NIP17.maxParticipants else { return }
        local.members = Array(all)
        local.updatedAt = Int(Date().timeIntervalSince1970)
        localGroups[group.id] = local
        persist()
    }

    func rename(_ group: Group, to name: String) {
        var local = localGroups[group.id] ?? LocalGroup(name: name, members: Array(group.members.subtracting([myPubkey])), updatedAt: 0)
        local.name = name
        local.members = Array(group.members.subtracting([myPubkey]))
        local.updatedAt = Int(Date().timeIntervalSince1970)
        localGroups[group.id] = local
        persist()
    }

    /// NIP-17 has no way to leave a room, so leaving hides the group here and ignores its notes.
    func leave(_ group: Group) {
        if let hex = marmotGroup(of: group.id) { Task { await marmot.leave(groupIdHex: hex) } }
        leftGroups.insert(group.id)
        localGroups[group.id] = nil
        persist()
    }

    func joinGroup(_ group: Group) {
        acceptedGroups.insert(group.id)
        persist()
        if marmotGroup(of: group.id) != nil { Task { await syncMarmot() } }
    }

    func toggleMute(_ group: Group) {
        if mutedGroups.contains(group.id) { mutedGroups.remove(group.id) } else { mutedGroups.insert(group.id) }
        persist()
    }

    enum GroupError: LocalizedError {
        case nobodyYet
        var errorDescription: String? {
            "Nobody is in this group yet. Add people or send them an invite link first."
        }
    }

    /// Sends a voice note to the group. Notes from other apps have no MiniPod id; the first
    /// MiniPod note keeps using their room key so it stays the same chat.
    func sendGroupNote(fileURL: URL, duration: Int, group: Group, replyTo: String? = nil,
                       signer: PrivateSigner, blossomServers: [String]) async throws {
        let recipients = group.members.subtracting([myPubkey]).sorted()
        guard !recipients.isEmpty else { throw GroupError.nobodyYet }
        // A Marmot group, or a new MiniPod group whose people all have Marmot: sent as Marmot.
        let existing = marmotGroup(of: group.id)
        let asNewMarmot = existing == nil && group.messages.isEmpty && !group.id.hasPrefix("room:") && marmotReady
        if let existing {
            try await sendByMarmot(fileURL: fileURL, mimeType: "audio/mp4", duration: duration) { existing }
            acceptedGroups.insert(group.id)
            persist()
            return
        }
        if asNewMarmot, await marmot.everyoneHasJoinKey(recipients) {
            let name = group.name
            try await sendByMarmot(fileURL: fileURL, mimeType: "audio/mp4", duration: duration) {
                let hex = try await self.marmot.createGroup(name: name, people: recipients)
                self.marmotGroups[hex] = group.id
                self.persist()
                return hex
            }
            acceptedGroups.insert(group.id)
            persist()
            return
        }
        let groupId = group.id.hasPrefix("room:") ? nil : group.id
        try await sendVoiceNote(fileURL: fileURL, mimeType: "audio/mp4", duration: duration, to: recipients,
                                subject: group.name, groupId: groupId, replyTo: replyTo,
                                signer: signer, blossomServers: blossomServers)
        acceptedGroups.insert(group.id)
        persist()
    }
}
