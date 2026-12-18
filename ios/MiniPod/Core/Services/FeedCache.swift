import Foundation

// MARK: - FeedCache
//
// Persists the most recent page of posts for each feed filter to disk.
// On cold start this lets the feed appear instantly (like Nostur / Damus .ndbFirst)
// without waiting for relay connections. After relays connect, a silent background
// refresh updates the cache for the next launch.

final class FeedCache {
    static let shared = FeedCache()

    private let cacheDir: URL
    private static let maxAge: TimeInterval = 2 * 3600  // 2 hours

    private init() {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!
        cacheDir = caches.appendingPathComponent("MiniPodFeed", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
    }

    func save(posts: [AudioPost], for filter: FeedFilter) {
        let url = cacheFile(for: filter)
        let slice = Array(posts.prefix(50))
        Task.detached(priority: .utility) {
            guard let data = try? JSONEncoder().encode(slice) else { return }
            try? data.write(to: url, options: .atomic)
        }
    }

    func load(for filter: FeedFilter) async -> [AudioPost] {
        let url = cacheFile(for: filter)
        return await Task.detached(priority: .userInitiated) {
            guard let data = try? Data(contentsOf: url) else { return [] }
            if let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
               let modified = attrs[.modificationDate] as? Date,
               Date().timeIntervalSince(modified) > Self.maxAge {
                return []
            }
            return (try? JSONDecoder().decode([AudioPost].self, from: data)) ?? []
        }.value
    }

    func clearAll() {
        archiveQueue.sync {
            archive = [:]
            archiveWriteScheduled = false
        }
        Self.resetAudioScanCursors()
        try? FileManager.default.removeItem(at: cacheDir)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
    }

    // MARK: - Global audio archive
    //
    // Every Global audio post the app has seen, kept on disk (like Damus's nostrdb or
    // Amethyst's LocalCache). Most audio on Nostr is posted as ordinary notes, and a relay
    // scan only reaches a short stretch of recent notes, so a clip found once (by a scan or
    // live) may not be found again. Keeping it means Global never loses it.

    private static let archiveLimit = 600
    private static let archiveMaxAge = 14 * 24 * 3600
    private let archiveQueue = DispatchQueue(label: "net.minipod.feedcache.archive")
    private var archive: [String: AudioPost]?
    private var archiveWriteScheduled = false

    private var archiveFile: URL { cacheDir.appendingPathComponent("global-archive.json") }

    /// Adds top-level audio posts to the archive. Replies are left out, as in Global.
    func archiveGlobal(_ posts: [AudioPost]) {
        let topLevel = posts.filter { $0.replyToId == nil }
        guard !topLevel.isEmpty else { return }
        archiveQueue.async { [self] in
            var current = loadedArchive()
            for post in topLevel { current[post.id] = post }
            archive = pruned(current)
            scheduleArchiveWrite()
        }
    }

    /// Loads the archive from disk now. Call before scanning, so a missing archive resets the
    /// scan cursors before the scan sets them, not after.
    func prepareArchive() {
        archiveQueue.sync { _ = loadedArchive() }
    }

    /// The newest archived posts older than `until` (or the newest overall when nil).
    func archivedGlobal(until: Int?, limit: Int) -> [AudioPost] {
        archiveQueue.sync {
            let all = loadedArchive().values.filter { post in
                guard let until else { return true }
                return post.timestamp <= until
            }
            return Array(all.sorted { $0.timestamp > $1.timestamp }.prefix(limit))
        }
    }

    /// People whose ordinary notes carried audio lately, most recent first.
    func audioNoteAuthors(limit: Int) -> [String] {
        archiveQueue.sync {
            var seen = Set<String>()
            let recent = loadedArchive().values.sorted { $0.timestamp > $1.timestamp }
            return Array(recent.filter { $0.nostrEvent?.kind == NostrKind.textNote }
                .map(\.pubkey).filter { seen.insert($0).inserted }.prefix(limit))
        }
    }

    private func loadedArchive() -> [String: AudioPost] {
        if let archive { return archive }
        var loaded: [String: AudioPost] = [:]
        if let data = try? Data(contentsOf: archiveFile),
           let posts = try? JSONDecoder().decode([AudioPost].self, from: data) {
            for post in posts { loaded[post.id] = post }
        } else {
            // No archive on disk (first run, or iOS purged the cache folder): the scan
            // cursors would claim audio was found that is no longer kept, so start over.
            Self.resetAudioScanCursors()
        }
        loaded = pruned(loaded)
        archive = loaded
        return loaded
    }

    /// Forgets how far the audio note scan got on each relay (see FeedService).
    static func resetAudioScanCursors() {
        let defaults = UserDefaults.standard
        for key in defaults.dictionaryRepresentation().keys where key.hasPrefix("minipod.audioScan.") {
            defaults.removeObject(forKey: key)
        }
    }

    private func pruned(_ posts: [String: AudioPost]) -> [String: AudioPost] {
        let floor = Int(Date().timeIntervalSince1970) - Self.archiveMaxAge
        let kept = posts.values
            .filter { $0.timestamp >= floor }
            .sorted { $0.timestamp > $1.timestamp }
            .prefix(Self.archiveLimit)
        return Dictionary(uniqueKeysWithValues: kept.map { ($0.id, $0) })
    }

    /// Writes at most every few seconds, since live posts can arrive one at a time.
    private func scheduleArchiveWrite() {
        guard !archiveWriteScheduled else { return }
        archiveWriteScheduled = true
        archiveQueue.asyncAfter(deadline: .now() + 3) { [self] in
            guard archiveWriteScheduled else { return }
            archiveWriteScheduled = false
            let posts = Array((archive ?? [:]).values)
            let url = archiveFile
            Task.detached(priority: .utility) {
                guard let data = try? JSONEncoder().encode(posts) else { return }
                try? data.write(to: url, options: .atomic)
            }
        }
    }

    private func cacheFile(for filter: FeedFilter) -> URL {
        cacheDir.appendingPathComponent("\(filter.rawValue).json")
    }
}
