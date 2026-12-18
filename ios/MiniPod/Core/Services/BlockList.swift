import Foundation

/// Persists a list of blocked user pubkeys in UserDefaults.
final class BlockList: ObservableObject {
    @Published private(set) var blockedPubkeys: Set<String> = [] { didSet { Self.current = blockedPubkeys } }
    /// The same list, for code that has no view to read it from.
    private(set) static var current: Set<String> = []

    private let storageKey = "net.minipod.blockedUsers"

    init() { load() }

    func block(_ pubkey: String) {
        blockedPubkeys.insert(pubkey)
        save()
    }

    func unblock(_ pubkey: String) {
        blockedPubkeys.remove(pubkey)
        save()
    }

    func isBlocked(_ pubkey: String) -> Bool {
        blockedPubkeys.contains(pubkey)
    }

    func clearAll() {
        blockedPubkeys = []
        save()
    }

    private func load() {
        let arr = UserDefaults.standard.stringArray(forKey: storageKey) ?? []
        blockedPubkeys = Set(arr)
    }

    private func save() {
        UserDefaults.standard.set(Array(blockedPubkeys), forKey: storageKey)
    }
}
