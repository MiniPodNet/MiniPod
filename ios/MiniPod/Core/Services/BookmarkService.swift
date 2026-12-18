import Foundation

final class BookmarkService {
    private let relayPool: RelayPool

    init(relayPool: RelayPool) {
        self.relayPool = relayPool
    }

    func fetchBookmarkList(pubkey: String) async -> [String] {
        var filter = NostrFilter(kinds: [NostrKind.bookmarkList], limit: 1)
        filter.authors = [pubkey]
        let events = await relayPool.query(filters: [filter], timeout: 5.0)
        guard let event = events.max(by: { $0.created_at < $1.created_at }) else { return [] }
        return event.tags.filter { $0.first == "e" }.compactMap { $0[safe: 1] }
    }
}
