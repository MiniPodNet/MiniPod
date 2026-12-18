import Foundation

final class ReactionsService {
    struct EngagementStats {
        var likes: Int = 0
        var reposts: Int = 0
        /// Zapped in total, in sats.
        var zapSats: Int = 0
        var comments: Int = 0
        var viewerLiked: Bool = false
        var saves: Int = 0
        var viewerReposted: Bool = false
        var viewerZapped: Bool = false
    }

    private let relayPool: RelayPool

    init(relayPool: RelayPool) {
        self.relayPool = relayPool
    }

    /// Counts for each clip, from what the connected relays hold. Nostr has no central counter:
    /// another app on other relays can show slightly different numbers.
    func fetchEngagementStats(eventIds: [String], viewerPubkey: String? = nil) async -> [String: EngagementStats] {
        let ids = Array(Set(eventIds))
        // In small groups, so one popular clip's likes can't use up the whole limit and leave the
        // clips around it at zero.
        var stats: [String: EngagementStats] = [:]
        await withTaskGroup(of: [String: EngagementStats].self) { group in
            for start in stride(from: 0, to: ids.count, by: 12) {
                let part = Array(ids[start..<min(start + 12, ids.count)])
                group.addTask { await self.fetchGroup(part, viewerPubkey: viewerPubkey) }
            }
            for await part in group { stats.merge(part) { _, new in new } }
        }
        return stats
    }

    private func fetchGroup(_ ids: [String], viewerPubkey: String?) async -> [String: EngagementStats] {
        let targetIds = Set(ids)
        // Relays commonly cap a filter at 500 events.
        @Sendable func events(_ kinds: [Int], limit: Int = 500) async -> [NostrEvent] {
            // Counts are opportunistic: 80% of relays answering is plenty, and it keeps one slow
            // relay from pinning every query to its full timeout.
            deduplicated(await relayPool.query(filters: [NostrFilter(kinds: kinds, limit: limit, e: ids)],
                                               timeout: 6.0, eoseQuorum: 0.8))
        }
        async let reactions = events([NostrKind.reaction])
        async let reposts = events([NostrKind.repost, NostrKind.genericRepost])
        async let zaps = events([NostrKind.zapReceipt])
        async let comments = events([NostrKind.voiceComment])
        async let saves = events([NostrKind.bookmarkList, NostrKind.bookmarkSet])

        var stats = Dictionary(uniqueKeysWithValues: ids.map { ($0, EngagementStats()) })

        // One like, repost or save per person, however many they sent.
        var counted = Set<String>()
        for event in await reactions where Self.isLike(event.content) {
            // The reacted-to event is the last e tag (NIP-25).
            guard let id = event.tags.last(where: { $0.first == "e" })?[safe: 1], targetIds.contains(id),
                  counted.insert("like" + event.pubkey + id).inserted else { continue }
            stats[id]?.likes += 1
            if event.pubkey == viewerPubkey { stats[id]?.viewerLiked = true }
        }
        for event in await reposts {
            for id in referencedEventIds(in: event, targetIds: targetIds)
            where counted.insert("repost" + event.pubkey + id).inserted {
                stats[id]?.reposts += 1
                if event.pubkey == viewerPubkey { stats[id]?.viewerReposted = true }
            }
        }
        for event in await saves {
            for id in referencedEventIds(in: event, targetIds: targetIds)
            where counted.insert("save" + event.pubkey + id).inserted {
                stats[id]?.saves += 1
            }
        }
        for event in await comments {
            for id in referencedEventIds(in: event, targetIds: targetIds) { stats[id]?.comments += 1 }
        }
        for event in await zaps {
            guard let zap = Self.zap(from: event), targetIds.contains(zap.eventId) else { continue }
            stats[zap.eventId].map { stats[zap.eventId]?.zapSats = min(Bolt11.maxSats, $0.zapSats + zap.sats) }
            if zap.sender == viewerPubkey { stats[zap.eventId]?.viewerZapped = true }
        }
        return stats
    }

    /// The clip, amount and sender in a zap receipt (NIP-57). The amount comes from the paid
    /// invoice; a receipt whose request names a different amount or clip isn't counted.
    static func zap(from receipt: NostrEvent) -> (eventId: String, sats: Int, sender: String)? {
        func tag(_ name: String, in tags: [[String]]) -> String? { tags.first { $0.first == name }?[safe: 1] }
        guard let invoice = tag("bolt11", in: receipt.tags), let msats = Bolt11.amountMsats(invoice), msats >= 1000,
              let json = tag("description", in: receipt.tags)?.data(using: .utf8),
              let request = try? JSONDecoder().decode(NostrEvent.self, from: json),
              request.kind == 9734, let id = tag("e", in: request.tags) else { return nil }
        if let asked = tag("amount", in: request.tags).flatMap(Int.init), asked != msats { return nil }
        if let receiptId = tag("e", in: receipt.tags), receiptId != id { return nil }
        return (id, msats / 1000, request.pubkey)
    }

    private func deduplicated(_ events: [NostrEvent]) -> [NostrEvent] {
        var seen = Set<String>()
        return events.filter { seen.insert($0.id).inserted }
    }

    private func referencedEventIds(in event: NostrEvent, targetIds: Set<String>) -> [String] {
        var referenced = Set<String>()
        for tag in event.tags where tag.count >= 2 {
            guard tag[0].lowercased() == "e" else { continue }
            let referencedId = tag[1]
            if targetIds.contains(referencedId) {
                referenced.insert(referencedId)
            }
        }
        return Array(referenced)
    }

    /// Any reaction but "-" (a dislike) is a like, as in other Nostr apps: "+", a heart, an emoji.
    private static func isLike(_ content: String) -> Bool {
        content.trimmingCharacters(in: .whitespacesAndNewlines) != "-"
    }
}
