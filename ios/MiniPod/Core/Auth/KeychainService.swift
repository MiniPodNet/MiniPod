import Foundation
import Security
import LocalAuthentication
#if canImport(UIKit)
import UIKit
#endif

// MARK: - BiometricGate

/// Requires the device owner to authenticate (Face ID / Touch ID, falling back to the
/// device passcode) before a sensitive action such as revealing the private key or
/// spending funds. The keychain itself is already gated on device unlock; this adds a
/// per-action check so a briefly-unlocked, borrowed, or shoulder-surfed phone can't
/// exfiltrate the nsec or move money with a single tap.
enum BiometricGate {
    static func authenticate(
        reason: String,
        onSuccess: @escaping () -> Void,
        onFailure: (() -> Void)? = nil
    ) {
        let context = LAContext()
        context.localizedFallbackTitle = "Enter Passcode"

        var error: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) else {
            // No passcode at all: like other private chat apps, the owner isn't locked out of their
            // own key, but is told first. Any other problem (locked out, not available) is a no.
            if (error as? LAError)?.code == .passcodeNotSet {
                DispatchQueue.main.async { askWithoutLock(reason) { $0 ? onSuccess() : onFailure?() } }
            } else {
                DispatchQueue.main.async { onFailure?() }
            }
            return
        }

        context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) { success, _ in
            DispatchQueue.main.async {
                if success { onSuccess() } else { onFailure?() }
            }
        }
    }

    /// "This iPhone has no passcode", with Continue and Cancel.
    @MainActor
    private static func askWithoutLock(_ reason: String, answer: @escaping (Bool) -> Void) {
        #if canImport(UIKit)
        let window = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows).first { $0.isKeyWindow }
        var top = window?.rootViewController
        while let shown = top?.presentedViewController { top = shown }
        guard let top else { answer(false); return }
        let alert = UIAlertController(title: "This iPhone has no passcode",
                                      message: "Anyone holding it can do this: \(reason.lowercased()). Set a passcode in Settings to protect it. Continue anyway?",
                                      preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer(false) })
        alert.addAction(UIAlertAction(title: "Continue", style: .destructive) { _ in answer(true) })
        top.present(alert, animated: true)
        #else
        answer(false)
        #endif
    }

    /// Async form for gating an `await`-based action. Returns true if authenticated.
    static func authenticate(reason: String) async -> Bool {
        await withCheckedContinuation { continuation in
            authenticate(
                reason: reason,
                onSuccess: { continuation.resume(returning: true) },
                onFailure: { continuation.resume(returning: false) }
            )
        }
    }
}

/// Payments over this many sats need Face ID, Touch ID or the passcode first, as in most Nostr
/// wallets: small zaps stay one tap, larger ones can't be sent by whoever is holding the phone.
enum PaymentCheck {
    static let freeUpToSats = 10_000

    static func allows(_ invoice: String) async -> Bool {
        if let msats = Bolt11.amountMsats(invoice), msats / 1_000 <= freeUpToSats { return true }
        let sats = Bolt11.amountMsats(invoice).map { "\($0 / 1_000) sats" } ?? "a payment"
        return await BiometricGate.authenticate(reason: "Send \(sats)")
    }
}

enum KeychainService {

    static func save(key: String, value: String) throws {
        let data = Data(value.utf8)
        let identity: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: key
        ]
        let changes: [String: Any] = [
            kSecValueData as String: data,
            // Readable once the phone has been unlocked since it started, not only while it's
            // unlocked: iOS can start MiniPod in the background (pre-launch, background audio)
            // while locked, and a key it can't read then would look like being signed out.
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]

        var status = SecItemUpdate(identity as CFDictionary, changes as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(identity.merging(changes) { _, new in new } as CFDictionary, nil)
        }
        guard status == errSecSuccess else {
            throw KeyError.keychainError("Save failed: \(status)")
        }
    }

    static func load(key: String) throws -> String {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: key,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess,
              let data = result as? Data,
              let string = String(data: data, encoding: .utf8) else {
            throw KeyError.keychainError("Load failed: \(status)")
        }
        return string
    }

    /// True when the item exists but can't be read yet because the phone is locked.
    static func isLockedOut(key: String) -> Bool {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: key,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        return SecItemCopyMatching(query as CFDictionary, &result) == errSecInteractionNotAllowed
    }

    static func delete(key: String) throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: key
        ]
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw KeyError.keychainError("Delete failed: \(status)")
        }
    }
}
