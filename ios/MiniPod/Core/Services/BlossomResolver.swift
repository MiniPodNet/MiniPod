import CryptoKit
import Foundation
import os

// MARK: - VerifiedBlobCache

actor VerifiedBlobCache {
    static let shared = VerifiedBlobCache()

    private struct Entry: Codable {
        var fileName: String
        var size: Int64
        var lastAccess: TimeInterval
        var pinned: Bool
    }

    private var entries: [String: Entry] = [:]
    private let cacheDir: URL
    private let metadataFile: URL
    private let maxBytes: Int64
    private let targetBytes: Int64

    private init(maxBytes: Int64 = 500 * 1024 * 1024) {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!
        let dir = caches.appendingPathComponent("MiniPod/VerifiedBlobs", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        cacheDir = dir
        metadataFile = dir.appendingPathComponent("metadata.json")
        self.maxBytes = maxBytes
        self.targetBytes = Int64(Double(maxBytes) * 0.9)
    }

    func loadFromDisk() {
        guard let data = try? Data(contentsOf: metadataFile),
              let decoded = try? JSONDecoder().decode([String: Entry].self, from: data)
        else { return }

        entries = decoded.filter { _, entry in
            FileManager.default.fileExists(atPath: cacheDir.appendingPathComponent(entry.fileName).path)
        }
    }

    func cachedFileURL(for hash: String, pinned: Bool = false) -> URL? {
        let key = hash.lowercased()
        guard var entry = entries[key] else { return nil }
        let url = cacheDir.appendingPathComponent(entry.fileName)
        guard FileManager.default.fileExists(atPath: url.path) else {
            entries.removeValue(forKey: key)
            persistAsync()
            return nil
        }

        entry.lastAccess = Date().timeIntervalSince1970
        if pinned { entry.pinned = true }
        entries[key] = entry
        persistAsync()
        return url
    }

    func store(data: Data, hash: String, fileExtension: String?, pinned: Bool = false) throws -> URL {
        let key = hash.lowercased()
        let cleanExt = (fileExtension ?? "")
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
            .lowercased()
        let fileName = cleanExt.isEmpty ? key : "\(key).\(cleanExt)"
        let url = cacheDir.appendingPathComponent(fileName)

        if let old = entries[key], old.fileName != fileName {
            try? FileManager.default.removeItem(at: cacheDir.appendingPathComponent(old.fileName))
        }

        try data.write(to: url, options: .atomic)
        entries[key] = Entry(
            fileName: fileName,
            size: Int64(data.count),
            lastAccess: Date().timeIntervalSince1970,
            pinned: pinned
        )
        evictIfNeeded(protecting: [key])
        persistAsync()
        return url
    }

    func setPinnedHashes(_ hashes: Set<String>) {
        let normalized = Set(hashes.map { $0.lowercased() })
        for key in entries.keys {
            entries[key]?.pinned = normalized.contains(key)
        }
        persistAsync()
    }

    func clearAll() {
        entries.removeAll()
        try? FileManager.default.removeItem(at: cacheDir)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
    }

    private func evictIfNeeded(protecting protected: Set<String> = []) {
        var total = entries.values.reduce(Int64(0)) { $0 + $1.size }
        guard total > maxBytes else { return }

        let candidates = entries
            .filter { key, entry in !entry.pinned && !protected.contains(key) }
            .sorted { $0.value.lastAccess < $1.value.lastAccess }

        for (key, entry) in candidates {
            guard total > targetBytes else { break }
            try? FileManager.default.removeItem(at: cacheDir.appendingPathComponent(entry.fileName))
            entries.removeValue(forKey: key)
            total -= entry.size
        }
    }

    private func persistAsync() {
        let snapshot = entries
        let url = metadataFile
        Task.detached(priority: .utility) {
            guard let data = try? JSONEncoder().encode(snapshot) else { return }
            try? data.write(to: url, options: .atomic)
        }
    }
}

// MARK: - BlossomResolver

enum BlossomResolutionError: LocalizedError {
    case invalidURL
    case noUsableMirror
    case hashMismatch

    var errorDescription: String? {
        switch self {
        case .invalidURL:
            return "Invalid audio URL"
        case .noUsableMirror:
            return "No verified audio mirror found"
        case .hashMismatch:
            return "Audio hash verification failed"
        }
    }
}

actor BlossomResolver {
    private struct MirrorCandidate: Hashable {
        let url: URL
    }

    private struct ReadyMirror {
        let url: URL
        let contentType: String?
    }

    private struct CachedServers {
        let servers: [String]
        let loadedAt: TimeInterval
    }

    private let relayPool: RelayPool
    private let session: URLSession
    private var serverCache: [String: CachedServers] = [:]
    private let serverTTL: TimeInterval = 10 * 60
    private static let maxCachedBlobBytes = 100 * 1024 * 1024

    private static let urlPattern: NSRegularExpression = {
        do {
            return try NSRegularExpression(pattern: "https?://[^\\s\"'<>]+", options: [])
        } catch {
            preconditionFailure("Invalid URL regex pattern: \(error)")
        }
    }()

    init(relayPool: RelayPool) {
        self.relayPool = relayPool
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 5
        config.timeoutIntervalForResource = 30
        config.waitsForConnectivity = false
        session = URLSession(configuration: config)
    }

    func playbackURL(for post: AudioPost, pinned: Bool = false, cacheInBackground: Bool = true) async throws -> URL {
        let hash = sha256Hash(in: post)

        // 1. Fast path: we already have a verified local copy → play it (instant + offline).
        if let hash, let cached = await VerifiedBlobCache.shared.cachedFileURL(for: hash, pinned: pinned) {
            return cached
        }

        // 2. Stream-first: hand AVPlayer a remote URL immediately so it can begin
        //    progressive playback (HTTP range requests) without waiting for a full
        //    download. Blocking on a complete download+hash here was the cause of the
        //    buffering/skipping regression — especially for large video-container files.
        guard let streamURL = await bestStreamURL(for: post) else {
            throw BlossomResolutionError.invalidURL
        }

        // 3. Verify + cache in the background so the *next* play is local and integrity-checked.
        //    Skipped for prefetch (cacheInBackground: false) to avoid competing for bandwidth
        //    with the track that's currently streaming.
        //    Not for videos: streaming already downloads the whole file, so this would use the
        //    listener's data twice.
        if let hash, cacheInBackground, !post.isVideo {
            scheduleBackgroundCache(for: post, hash: hash, pinned: pinned)
        }

        return streamURL
    }

    /// Best URL to stream right now, without any blocking download: the post's own audio link
    /// (the feed already chose it; other links in the note may be pictures), else a link to
    /// the same file by its hash.
    private func bestStreamURL(for post: AudioPost) async -> URL? {
        if let primary = normalizedPlaybackURL(from: post.audioUrl) { return primary }
        let hints = urlHints(for: post)
        if let hash = sha256Hash(in: post)?.lowercased(),
           let direct = hints.first(where: { $0.absoluteString.lowercased().contains(hash) }) {
            return direct
        }
        return nil
    }

    /// Ordered streamable URLs to try for a post — primary first, then Blossom mirrors
    /// (the author's own servers, then well-known fallback servers). No network, no download.
    /// The player fails over down this list so a dead/slow primary URL doesn't cause the
    /// whole post to be skipped when the same blob is reachable on another mirror.
    func streamCandidates(for post: AudioPost) async -> [URL] {
        guard let hash = sha256Hash(in: post) else {
            if let best = await bestStreamURL(for: post) { return [best] }
            return []
        }
        let mirrors = await mirrorCandidates(for: post, hash: hash).map { $0.url }
        return Array(unique(mirrors).prefix(6))
    }

    /// Starts downloading a clip the listener is likely to play next, so it starts instantly
    /// from disk instead of streaming. Only clips with a content hash can be cached.
    func prefetch(_ post: AudioPost) {
        guard !post.isVideo, let hash = sha256Hash(in: post) else { return }
        scheduleBackgroundCache(for: post, hash: hash, pinned: true)
    }

    /// Download + hash-verify + cache the blob off the playback path. Best-effort; never throws.
    private func scheduleBackgroundCache(for post: AudioPost, hash: String, pinned: Bool) {
        Task.detached(priority: .utility) { [weak self] in
            guard let self else { return }
            if await VerifiedBlobCache.shared.cachedFileURL(for: hash, pinned: pinned) != nil { return }
            let candidates = await self.mirrorCandidates(for: post, hash: hash)
            guard !candidates.isEmpty else { return }
            _ = try? await self.resolveFromMirrors(candidates, hash: hash, pinned: pinned)
        }
    }

    func pin(posts: [AudioPost]) async {
        let hashes = Set(posts.compactMap { sha256Hash(in: $0) })
        await VerifiedBlobCache.shared.setPinnedHashes(hashes)
    }

    /// The SHA-256 of the post's audio file. It must describe `post.audioUrl` itself: a note
    /// can carry several files (a picture and a clip), and taking the first hash in the note
    /// made the player stream the picture, fail and skip the clip.
    func sha256Hash(in post: AudioPost) -> String? {
        // 1. The hash in the audio link itself (Blossom addresses are the hash).
        if let fromURL = hashInPath(post.audioUrl) { return fromURL }
        guard let event = post.nostrEvent else { return nil }
        // 2. The hash in the imeta entry for this exact link.
        if let fromImeta = imetaHash(for: post.audioUrl, in: event) { return fromImeta }
        // 3. A note-wide hash, only when the note has a single file it can describe.
        let imetaCount = event.tags.filter { $0.first?.lowercased() == "imeta" }.count
        if imetaCount <= 1 || event.kind == NostrKind.audioPost {
            return sha256Hash(in: event)
        }
        return nil
    }

    /// A 64-hex file name in the link's path, e.g. https://host/<sha256>.mp3.
    private func hashInPath(_ raw: String) -> String? {
        guard let url = URL(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)) else { return nil }
        return normalizedSHA256(url.deletingPathExtension().lastPathComponent)
    }

    private func imetaHash(for audioURL: String, in event: NostrEvent) -> String? {
        let target = audioURL.trimmingCharacters(in: .whitespacesAndNewlines)
        for tag in event.tags where tag.first?.lowercased() == "imeta" {
            let entries = tag.dropFirst()
            guard entries.contains(where: {
                $0.hasPrefix("url ") && $0.dropFirst(4).trimmingCharacters(in: .whitespaces) == target
            }) else { continue }
            for entry in entries {
                let parts = entry.split(separator: " ", maxSplits: 1).map(String.init)
                guard parts.count == 2 else { continue }
                if ["x", "ox", "sha256"].contains(parts[0].lowercased()), let hash = normalizedSHA256(parts[1]) {
                    return hash
                }
            }
        }
        return nil
    }

    // MARK: - Mirror Racing

    private func resolveFromMirrors(_ candidates: [MirrorCandidate], hash: String, pinned: Bool) async throws -> URL {
        try await withThrowingTaskGroup(of: ReadyMirror?.self) { group in
            for candidate in candidates {
                group.addTask { [session] in
                    await Self.readyMirror(candidate.url, session: session)
                }
            }

            while let ready = try await group.next() {
                guard let ready else { continue }
                do {
                    let localURL = try await downloadVerifyAndCache(
                        mirror: ready,
                        hash: hash,
                        pinned: pinned
                    )
                    group.cancelAll()
                    return localURL
                } catch {
                    continue
                }
            }

            throw BlossomResolutionError.noUsableMirror
        }
    }

    private static func readyMirror(_ url: URL, session: URLSession) async -> ReadyMirror? {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 5)
        request.httpMethod = "HEAD"
        request.setValue("audio/*,*/*", forHTTPHeaderField: "Accept")

        do {
            let (_, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse,
                  http.statusCode == 200 else { return nil }
            let ranges = http.value(forHTTPHeaderField: "Accept-Ranges")?.lowercased() ?? ""
            guard ranges.contains("bytes") else { return nil }
            return ReadyMirror(
                url: url,
                contentType: http.value(forHTTPHeaderField: "Content-Type")
            )
        } catch {
            return nil
        }
    }

    private func downloadVerifyAndCache(mirror: ReadyMirror, hash: String, pinned: Bool) async throws -> URL {
        var request = URLRequest(url: mirror.url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30)
        request.setValue("audio/*,*/*", forHTTPHeaderField: "Accept")

        let (temporaryURL, response) = try await session.download(for: request)
        guard let http = response as? HTTPURLResponse,
              (200...299).contains(http.statusCode) else {
            throw BlossomResolutionError.noUsableMirror
        }

        // Servers are untrusted, so a huge file can't be allowed to exhaust memory.
        let size = (try? temporaryURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
        guard size <= Self.maxCachedBlobBytes else { throw BlossomResolutionError.noUsableMirror }

        let data = try Data(contentsOf: temporaryURL)
        let actual = Self.sha256Hex(data)
        guard actual == hash.lowercased() else {
            throw BlossomResolutionError.hashMismatch
        }

        return try await VerifiedBlobCache.shared.store(
            data: data,
            hash: hash,
            fileExtension: preferredFileExtension(for: mirror.url, contentType: mirror.contentType),
            pinned: pinned
        )
    }

    // MARK: - Candidate Construction

    private func mirrorCandidates(for post: AudioPost, hash: String) async -> [MirrorCandidate] {
        var urls: [URL] = []
        var servers: [String] = []

        let hints = urlHints(for: post)
        for url in hints where url.absoluteString.lowercased().contains(hash.lowercased()) {
            urls.append(url)
        }

        servers.append(contentsOf: hints.compactMap { serverBase(from: $0) })
        servers.append(contentsOf: await authorServers(pubkey: post.pubkey))
        servers.append(contentsOf: BlossomServers.fallbacks)

        for server in unique(servers) {
            guard let url = URL(string: "\(server)/\(hash)") else { continue }
            urls.append(url)
        }

        return unique(urls).map { MirrorCandidate(url: $0) }
    }

    private func authorServers(pubkey: String) async -> [String] {
        let now = Date().timeIntervalSince1970
        if let cached = serverCache[pubkey], now - cached.loadedAt < serverTTL {
            return cached.servers
        }

        var filter = NostrFilter(kinds: [NostrKind.blossomServerList], limit: 10)
        filter.authors = [pubkey]
        let events = await relayPool.queryCoordinated(filters: [filter])

        var servers = [String]()
        for event in events.sorted(by: { $0.created_at > $1.created_at }) {
            for tag in event.tags where tag.first?.lowercased() == "server" {
                guard let raw = tag[safe: 1],
                      let normalized = BlossomServers.normalized(raw) else { continue }
                servers.append(normalized)
            }
        }

        let result = unique(servers)
        serverCache[pubkey] = CachedServers(servers: result, loadedAt: now)
        return result
    }

    private func urlHints(for post: AudioPost) -> [URL] {
        var values = [post.audioUrl]
        if let event = post.nostrEvent {
            values.append(contentsOf: eventURLHintStrings(event))
            values.append(contentsOf: extractURLs(from: event.content))
        }
        return unique(values.compactMap { normalizedPlaybackURL(from: $0) })
    }

    private func eventURLHintStrings(_ event: NostrEvent) -> [String] {
        var values: [String] = []
        for tag in event.tags {
            guard tag.count >= 2 else { continue }
            let key = tag[0].lowercased()
            if key == "url" || key == "audio" || key == "r" || key == "u" {
                values.append(tag[1])
            } else if key == "imeta" {
                for raw in tag.dropFirst() {
                    if raw.lowercased().hasPrefix("url ") {
                        values.append(String(raw.dropFirst(4)))
                    } else if let url = firstURL(in: raw) {
                        values.append(url)
                    }
                }
            }
        }
        return values
    }

    private func serverBase(from url: URL) -> String? {
        guard URLSafety.isPublicHTTPS(url), let scheme = url.scheme?.lowercased(), let host = url.host else { return nil }
        var components = URLComponents()
        components.scheme = scheme
        components.host = host
        components.port = url.port
        return components.url?.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    // MARK: - Hash Extraction

    private func sha256Hash(in event: NostrEvent) -> String? {
        for tag in event.tags {
            guard tag.count >= 2 else { continue }
            let key = tag[0].lowercased()
            if key == "x" || key == "ox" || key == "sha256" {
                if let hash = normalizedSHA256(tag[1]) { return hash }
            } else if key == "imeta" {
                for raw in tag.dropFirst() {
                    let parts = raw.split(separator: " ", maxSplits: 1).map(String.init)
                    guard parts.count == 2 else { continue }
                    let imetaKey = parts[0].lowercased()
                    if imetaKey == "x" || imetaKey == "ox" || imetaKey == "sha256",
                       let hash = normalizedSHA256(parts[1]) {
                        return hash
                    }
                }
            }
        }

        for url in eventURLHintStrings(event) {
            if let hash = sha256Hash(in: url) { return hash }
        }
        return sha256Hash(in: event.content)
    }

    private func sha256Hash(in text: String) -> String? {
        if let direct = normalizedSHA256(text) { return direct }

        let pattern = #"[A-Fa-f0-9]{64}"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        guard let match = regex.firstMatch(in: text, range: range),
              let matchRange = Range(match.range, in: text) else { return nil }
        return String(text[matchRange]).lowercased()
    }

    private func normalizedSHA256(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count == 64, trimmed.allSatisfy(\.isHexDigit) else { return nil }
        return trimmed.lowercased()
    }

    // MARK: - URL Helpers

    private func normalizedPlaybackURL(from raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        var candidate = cleanedURLCandidate(from: trimmed)
        if candidate.isEmpty { return nil }

        if let extracted = firstURL(in: candidate) {
            candidate = extracted
        }

        if let url = URLSafety.publicHTTPS(candidate) {
            return url
        }

        if !candidate.contains("://"),
           looksLikeHostPath(candidate),
           let url = URLSafety.publicHTTPS("https://\(candidate)") {
            return url
        }

        if let encoded = candidate.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) {
            return URLSafety.publicHTTPS(encoded)
        }

        return nil
    }

    private func cleanedURLCandidate(from raw: String) -> String {
        var value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        value = value.trimmingCharacters(in: CharacterSet(charactersIn: "\"'"))
        if value.hasPrefix("<"), value.hasSuffix(">"), value.count > 2 {
            value.removeFirst()
            value.removeLast()
        }
        let trailingJunk = CharacterSet(charactersIn: ".,;:!?)])}\"'")
        while let last = value.unicodeScalars.last, trailingJunk.contains(last) {
            value.removeLast()
        }
        return value
    }

    private func looksLikeHostPath(_ value: String) -> Bool {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.contains(" "), trimmed.contains(".") else { return false }
        let hostPart = String(trimmed.split(separator: "/", maxSplits: 1).first ?? "")
        guard hostPart.range(of: "^[A-Za-z0-9.-]+$", options: .regularExpression) != nil else { return false }
        return true
    }

    private func extractURLs(from text: String) -> [String] {
        guard !text.isEmpty else { return [] }
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        return Self.urlPattern.matches(in: text, options: [], range: range).compactMap {
            Range($0.range, in: text).map { String(text[$0]) }
        }
    }

    private func firstURL(in text: String) -> String? {
        guard !text.isEmpty else { return nil }
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        guard let match = Self.urlPattern.firstMatch(in: text, options: [], range: range),
              let matchRange = Range(match.range, in: text) else { return nil }
        return String(text[matchRange])
    }

    private func preferredFileExtension(for url: URL, contentType: String?) -> String? {
        let ext = url.pathExtension.lowercased()
        if !ext.isEmpty, ext.count <= 5 { return ext }

        let type = (contentType ?? "").lowercased()
        if type.hasPrefix("audio/mpeg") { return "mp3" }
        if type.hasPrefix("audio/mp4") || type.hasPrefix("audio/x-m4a") { return "m4a" }
        if type.hasPrefix("audio/aac") { return "aac" }
        if type.hasPrefix("audio/wav") || type.hasPrefix("audio/x-wav") { return "wav" }
        if type.contains("mpegurl") { return "m3u8" }
        return nil
    }

    private static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private func unique<T: Hashable>(_ values: [T]) -> [T] {
        var seen = Set<T>()
        var result: [T] = []
        for value in values where seen.insert(value).inserted {
            result.append(value)
        }
        return result
    }
}
