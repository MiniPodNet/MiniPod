import Foundation

// Persists draft recordings locally so they survive app restarts.
// Audio files are copied from the temp directory into Documents so they aren't purged; they stay
// on this phone only (left out of iCloud and computer backups).
// Each draft belongs to the account that recorded it: another account on this phone never sees,
// plays or posts it.
final class DraftStore: ObservableObject {
    /// The drafts of the account in use.
    @Published private(set) var drafts: [DraftPost] = []
    /// Everyone's, as saved.
    private var all: [DraftPost] = []
    private var owner = ""

    private let metaURL: URL

    init() {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        metaURL = docs.appendingPathComponent("sharp_drafts.json")
        load()
        finishLeftoverDeletions()
    }

    // Deletions the phone refused (a locked or busy file) are remembered and tried again at each start
    // until they're done. Outside the prefixes "Delete everything" clears, so they survive it.
    private static let pendingForgetKey = "minipod.drafts.pendingForget"
    private static let pendingEraseKey = "minipod.drafts.pendingErase"

    /// Only what was due to go: drafts recorded since then are left alone.
    private func finishLeftoverDeletions() {
        let defaults = UserDefaults.standard
        if let ids = defaults.stringArray(forKey: Self.pendingEraseKey) {
            let left = Set(ids)
            let done = remove(all.filter { left.contains($0.id) }) && removeStrays()
            if done { defaults.removeObject(forKey: Self.pendingEraseKey) }
            else { defaults.set(all.map(\.id).filter(left.contains), forKey: Self.pendingEraseKey) }
        }
        for account in defaults.stringArray(forKey: Self.pendingForgetKey) ?? [] { forget(account: account) }
    }

    /// Recordings in the drafts' place that no draft points to (left by an erase that didn't finish).
    /// Every kept draft is in the list: saving one that can't be listed deletes its recording.
    private func removeStrays() -> Bool {
        let files = FileManager.default
        let listed = Set(all.map { URL(fileURLWithPath: $0.fileURL).lastPathComponent })
        let strays = ((try? files.contentsOfDirectory(at: metaURL.deletingLastPathComponent(), includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.lastPathComponent.hasPrefix("draft_") && !listed.contains($0.lastPathComponent) }
        var done = true
        for file in strays where (try? files.removeItem(at: file)) == nil && files.fileExists(atPath: file.path) { done = false }
        return done
    }

    /// Called whenever the account in use changes. Older drafts don't say whose they are. Only once,
    /// the first time this version runs, do they go to the account on this phone if it's the only one:
    /// it could already see and post every draft. After that, or with several accounts, they stay
    /// hidden from everyone (and go with "Delete everything"). Who's still signed in later never
    /// decides whose they are.
    func use(account: String, accountsOnPhone: [String]) {
        owner = account
        if !accountsOnPhone.isEmpty, !UserDefaults.standard.bool(forKey: Self.adoptedKey) {
            UserDefaults.standard.set(true, forKey: Self.adoptedKey)
            if accountsOnPhone.count == 1, all.contains(where: { $0.owner == nil }) {
                all = all.map { var d = $0; if d.owner == nil { d.owner = accountsOnPhone[0] }; return d }
                try? persist()
            }
        }
        show()
    }
    private static let adoptedKey = "minipod.drafts.owned"

    /// A draft the person chose to post: New clip opens with it. Only ever one of their own.
    @Published private(set) var posting: DraftPost?

    func post(_ draft: DraftPost) {
        guard !owner.isEmpty, let mine = all.first(where: { $0.id == draft.id && $0.owner == owner }) else { return }
        posting = mine
    }

    /// New clip took it (or gave up on it).
    func donePosting() { posting = nil }

    /// Deletes the draft once it went out, if it's still this account's.
    func posted(_ draft: DraftPost) { delete(draft) }

    private func show() {
        if let p = posting, p.owner != owner { posting = nil }
        drafts = owner.isEmpty ? [] : all.filter { $0.owner == owner }
    }

    // Copy the recording into Documents and create a DraftPost entry.
    func save(recordingURL: URL, duration: TimeInterval, title: String, description: String, tags: [String]) throws {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let destURL = docs.appendingPathComponent("draft_\(UUID().uuidString).m4a")
        guard !owner.isEmpty else { throw CocoaError(.userCancelled) }
        try FileManager.default.copyItem(at: recordingURL, to: destURL)
        Self.keepOnPhone(destURL)
        // Protect the audio file so it's encrypted until the device is unlocked at least once.
        try? FileManager.default.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: destURL.path
        )

        let draft = DraftPost(
            id: UUID().uuidString,
            fileURL: destURL.path,
            duration: duration,
            title: title,
            description: description,
            tags: tags,
            createdAt: Date(),
            owner: owner
        )
        all.insert(draft, at: 0)
        // Saved only if the list of drafts was really written too: otherwise the recording would be
        // left on the phone with nothing pointing to it.
        do { try persist() } catch {
            all.removeAll { $0.id == draft.id }
            try? FileManager.default.removeItem(at: destURL)
            throw error
        }
        show()
    }

    /// Deletes one of your own drafts; anyone else's is left alone. True once it's really gone.
    @discardableResult
    func delete(_ draft: DraftPost) -> Bool {
        guard let mine = all.first(where: { $0.id == draft.id && $0.owner == owner && !owner.isEmpty }) else { return false }
        return remove([mine])
    }

    /// One account's drafts, when it signs out and deletes its things. True once all are gone; if not,
    /// the rest is deleted at the next start.
    @discardableResult
    func forget(account: String) -> Bool {
        let done = remove(all.filter { $0.owner == account })
        var pending = Set(UserDefaults.standard.stringArray(forKey: Self.pendingForgetKey) ?? [])
        if done { pending.remove(account) } else { pending.insert(account) }
        UserDefaults.standard.set(Array(pending), forKey: Self.pendingForgetKey)
        return done
    }

    /// Every draft on this phone, whoever's, including any recording the list lost track of. True once
    /// all are gone; if not, the list keeps what's left and the rest is deleted at the next start.
    @discardableResult
    func clearAll() -> Bool {
        let files = FileManager.default
        var done = remove(all)
        if !removeStrays() { done = false }
        if all.isEmpty, (try? files.removeItem(at: metaURL)) == nil, files.fileExists(atPath: metaURL.path) { done = false }
        if done {
            UserDefaults.standard.removeObject(forKey: Self.pendingEraseKey)
            UserDefaults.standard.removeObject(forKey: Self.pendingForgetKey)
        } else {
            // What's still listed, by id; strays are found again at the next start.
            UserDefaults.standard.set(all.map(\.id), forKey: Self.pendingEraseKey)
        }
        return done
    }

    /// A draft whose recording couldn't be deleted stays in the list: that's how it's found to delete
    /// again, by hand or at sign-out. True once every one is gone, list included.
    @discardableResult
    private func remove(_ gone: [DraftPost]) -> Bool {
        let files = FileManager.default
        let deleted = gone.filter { draft in
            (try? files.removeItem(atPath: draft.fileURL)) != nil || !files.fileExists(atPath: draft.fileURL)
        }
        let ids = Set(deleted.map(\.id))
        all.removeAll { ids.contains($0.id) }
        let saved = (try? persist()) != nil
        show()
        return saved && deleted.count == gone.count
    }

    /// Device-only: not copied to iCloud or a computer backup.
    private static func keepOnPhone(_ url: URL) {
        var url = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
    }

    private func load() {
        guard let data = try? Data(contentsOf: metaURL),
              let decoded = try? JSONDecoder().decode([DraftPost].self, from: data) else { return }
        // iOS can change the app's container path when the app updates, so a saved absolute
        // path may no longer work. Rebuild each path from the current Documents folder.
        let docs = metaURL.deletingLastPathComponent()
        all = decoded.map { draft in
            var fixed = draft
            fixed.fileURL = docs.appendingPathComponent(URL(fileURLWithPath: draft.fileURL).lastPathComponent).path
            Self.keepOnPhone(URL(fileURLWithPath: fixed.fileURL))
            return fixed
        }
        Self.keepOnPhone(metaURL)
    }

    private func persist() throws {
        let data = try JSONEncoder().encode(all)
        try data.write(to: metaURL, options: .atomic)
        Self.keepOnPhone(metaURL)
        // Protect the metadata file with the same policy as the audio files.
        try? FileManager.default.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: metaURL.path
        )
    }
}
