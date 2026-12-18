import Foundation

// MARK: - MiniPicks waiting for approval
// Whoever makes the MiniPicks clips sends each one privately to the MiniPicks account (see
// minipicks-inbox/send.mjs). Only that account sees them, above its chats. Publish posts the clip
// to everyone, signed on this phone; Delete drops it. Until then nothing about it is public.

extension PrivateChatStore {
    /// A clip to approve: only for the MiniPicks account, from a sender it accepted or follows.
    /// Anyone else's waits in Requests like any other note.
    func isPick(_ message: NIP17.Message) -> Bool {
        message.pick != nil && message.isVoiceNote && myPubkey == MiniPicksConfig.ownerPubkey
            && (message.sender == myPubkey || friendsAndFollows.contains(message.sender) || accepted.contains(message.sender))
    }

    /// Clips still to decide on, oldest first. One per clip, even if it was sent twice.
    func waitingPicks(blocked: Set<String>) -> [NIP17.Message] {
        var seen = Set<String>()
        return messages.filter { isPick($0) && !blocked.contains($0.sender) && decidedPicks[$0.pick?.id ?? ""] == nil }
            .sorted { $0.createdAt > $1.createdAt }
            .filter { seen.insert($0.pick?.id ?? $0.id).inserted }
            .reversed()
    }

    func deletePick(_ message: NIP17.Message) { decide(message, "deleted") }

    /// Clips published from another phone, or before this app was reinstalled, stop waiting.
    func dropPublishedPicks(relayPool: RelayPool) async {
        let waiting = waitingPicks(blocked: [])
        guard !waiting.isEmpty else { return }
        let me = myPubkey
        let links = await publicLinks(relayPool: relayPool)
        guard me == myPubkey else { return }
        for message in waiting where links.contains(where: { $0.contains(message.pick?.id ?? "-") }) { decide(message, "published") }
    }

    /// Posts the clip to everyone as a normal MiniPicks clip. Returns once a relay has it.
    func publishPick(_ message: NIP17.Message, signer: EventSigner, relayPool: RelayPool) async throws {
        guard let pick = message.pick, isPick(message), signer.publicKey == myPubkey else { throw PickError.wrongAccount }
        let data = try Data(contentsOf: try await audioFile(for: message))
        guard NIP17.sha256Hex(data) == pick.id else { throw NIP17.FileError.hashMismatch }
        // Audio links carry the file's hash: the same clip is never posted twice.
        if await publicLinks(relayPool: relayPool).contains(where: { $0.contains(pick.id) }) {
            decide(message, "published")
            return
        }

        var link: String?
        var lastError: Error = BlossomError.noServerConfigured
        for server in await BlossomServers.list(for: signer.publicKey, relayPool: relayPool) {
            do { link = try await BlossomUploader(serverURL: server, signer: signer).upload(data: data, mimeType: Self.mimeType(of: data)); break }
            catch { lastError = error }
        }
        guard let link else { throw lastError }

        var tags = [["url", link], ["duration", String(max(1, message.file?.durationSeconds ?? 1))]]
        if let title = message.title, !title.isEmpty { tags.append(["title", title]) }
        if let summary = pick.summary, !summary.isEmpty { tags.append(["summary", summary]) }
        tags += pick.hashtags.map { ["t", $0] }
        if let language = pick.language { tags += [["L", "ISO-639-1"], ["l", language, "ISO-639-1"]] }
        let event = try await signer.sign(event: UnsignedEvent(
            pubkey: signer.publicKey, created_at: Int(Date().timeIntervalSince1970), kind: NostrKind.audioPost, tags: tags, content: link))
        guard signer.publicKey == myPubkey else { throw PickError.wrongAccount }
        guard await relayPool.publishConfirmed(event: event) else { throw RecordingError.notPublished }
        decide(message, "published")
    }

    private func decide(_ message: NIP17.Message, _ decision: String) {
        guard let id = message.pick?.id else { return }
        decidedPicks[id] = decision
        persist()
        for copy in messages where copy.pick?.id == id { try? FileManager.default.removeItem(at: localFile(for: copy.id)) }
    }

    private func publicLinks(relayPool: RelayPool) async -> [String] {
        let events = await relayPool.query(filters: [NostrFilter(authors: [myPubkey], kinds: [NostrKind.audioPost], limit: 200)], timeout: 6)
        return events.filter { $0.pubkey == myPubkey }.map { event in event.content + " " + (event.tags.first { $0.first == "url" }?[safe: 1] ?? "") }
    }

    private static func mimeType(of data: Data) -> String {
        switch audioType(of: data) {
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "aac": return "audio/aac"
        case "flac": return "audio/flac"
        default: return "audio/mp4"
        }
    }

    enum PickError: LocalizedError {
        case wrongAccount
        var errorDescription: String? { "Switch to the MiniPicks account to publish this." }
    }
}
