import Foundation
import Security

// MARK: - iCloud Keychain backup
// An optional copy of the account key in iCloud Keychain, which Apple encrypts end to end: it
// reaches the person's own devices and neither Apple nor MiniPod can read it. A new iPhone, or
// MiniPod after being deleted and reinstalled, offers it back on the sign-in screen. Off unless the
// person turns it on.

enum KeyBackup {
    struct Account: Identifiable, Equatable {
        let npub: String
        let name: String
        var id: String { npub }
    }

    private static let service = "net.minipod.keybackup"

    private static func query(_ npub: String? = nil) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrSynchronizable as String: kCFBooleanTrue as Any
        ]
        if let npub { query[kSecAttrAccount as String] = npub }
        return query
    }

    /// Saves the key under its public key, so one account can never overwrite another's.
    static func save(nsec: String, npub: String, name: String) throws {
        let values: [String: Any] = [
            kSecValueData as String: Data(nsec.utf8),
            kSecAttrLabel as String: "MiniPod account",
            kSecAttrComment as String: name,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlock
        ]
        var status = SecItemUpdate(query(npub) as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(query(npub).merging(values) { _, new in new } as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw KeyError.keychainError("Couldn't save to iCloud Keychain (\(status)).") }
    }

    /// The accounts saved here, without their keys.
    static func accounts() -> [Account] {
        var request = query()
        request[kSecReturnAttributes as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: AnyObject?
        guard SecItemCopyMatching(request as CFDictionary, &result) == errSecSuccess,
              let items = result as? [[String: Any]] else { return [] }
        return items.compactMap { item in
            guard let npub = item[kSecAttrAccount as String] as? String else { return nil }
            return Account(npub: npub, name: item[kSecAttrComment as String] as? String ?? "")
        }.sorted { $0.npub < $1.npub }
    }

    static func contains(_ npub: String) -> Bool { accounts().contains { $0.npub == npub } }

    static func nsec(for npub: String) -> String? {
        var request = query(npub)
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: AnyObject?
        guard SecItemCopyMatching(request as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func remove(_ npub: String) throws {
        let status = SecItemDelete(query(npub) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw KeyError.keychainError("Couldn't remove it from iCloud Keychain (\(status)).")
        }
    }

    // MARK: Whether the account is backed up in some way

    private static let copiedKey = "mp2.keyCopied"

    /// The person copied the key or made an encrypted backup on this device.
    static func markCopied(_ npub: String) {
        var all = Set(UserDefaults.standard.stringArray(forKey: copiedKey) ?? [])
        all.insert(npub)
        UserDefaults.standard.set(Array(all), forKey: copiedKey)
    }

    static func isBackedUp(_ npub: String) -> Bool {
        (UserDefaults.standard.stringArray(forKey: copiedKey) ?? []).contains(npub) || contains(npub)
    }
}
