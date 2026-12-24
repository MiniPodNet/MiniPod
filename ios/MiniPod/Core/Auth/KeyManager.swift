import Foundation
import Combine
import UIKit
import secp256k1

// MARK: - LoginMethod

enum LoginMethod: String {
    case nsec = "nsec"
    case generated = "generated"
    case bunker = "bunker"
}

// MARK: - KeyManager

final class KeyManager: ObservableObject {
    private enum StorageKeys {
        static let currentNsec = "minipod.nsec"
        static let legacyNsec = "sharp.nsec"
        static let loginMethod = "minipod.loginMethod"
        static let bunkerURI = "minipod.bunkerURI"
        static let bunkerClientKey = "minipod.bunkerClientKey"
        static let bunkerUserPubkey = "minipod.bunkerUserPubkey"
        /// Every account signed in on this phone (keys included), so people can switch.
        static let accounts = "minipod.accounts"
    }

    /// One account kept on this phone. Its key stays in the Keychain, like the active one's.
    private struct SavedAccount: Codable {
        let pubkey: String
        var method: String
        var nsec: String?
        var bunkerURI: String?
        var bunkerClientKey: String?
    }

    /// Posted after the signed-in account changes, with "old" and "new" public keys ("" for none)
    /// and "removed" when the old one was signed out of this phone.
    static let accountChanged = Notification.Name("MiniPodAccountChanged")

    @Published private(set) var isLoggedIn: Bool = false
    @Published private(set) var publicKeyHex: String = ""
    @Published private(set) var publicKeyNpub: String = ""
    @Published private(set) var loginMethod: LoginMethod = .nsec
    @Published private(set) var bunkerClient: NIP46Client?
    /// The accounts on this phone, in the order they were added (the active one included).
    @Published private(set) var accountPubkeys: [String] = []
    private(set) var privateKeyBytes: [UInt8] = []
    private var saved: [SavedAccount] = []
    /// True when the last sign-out couldn't delete everything from the Keychain. That account then
    /// never opens again by itself: the next launch deletes what's left before anything is restored.
    private(set) var keysLeftBehind = false
    /// Accounts signed out of this phone whose keys may still be in the Keychain (see `keysLeftBehind`).
    private static let signedOutKey = "minipod.signedOutAccounts"
    private var signedOut: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: Self.signedOutKey) ?? []) }
        set { if newValue.isEmpty { UserDefaults.standard.removeObject(forKey: Self.signedOutKey) } else { UserDefaults.standard.set(Array(newValue), forKey: Self.signedOutKey) } }
    }

    init() {
        loadSaved()
        loadStoredKey()
    }

    // MARK: - Accounts on this phone

    private func loadSaved() {
        if let json = try? KeychainService.load(key: StorageKeys.accounts),
           let list = try? JSONDecoder().decode([SavedAccount].self, from: Data(json.utf8)) {
            saved = list
        }
        // An account signed out while the Keychain wouldn't save the shorter list stays signed out.
        let gone = signedOut
        if !gone.isEmpty, saved.contains(where: { gone.contains($0.pubkey) }) {
            saved.removeAll { gone.contains($0.pubkey) }
            persistSaved()
        }
        accountPubkeys = saved.map(\.pubkey)
    }

    /// False when the Keychain wouldn't take the list.
    @discardableResult
    private func persistSaved() -> Bool {
        accountPubkeys = saved.map(\.pubkey)
        guard let data = try? JSONEncoder().encode(saved), let json = String(data: data, encoding: .utf8) else { return false }
        if saved.isEmpty { return (try? KeychainService.delete(key: StorageKeys.accounts)) != nil }
        return (try? KeychainService.save(key: StorageKeys.accounts, value: json)) != nil
    }

    /// Deletes the active login's keys from the Keychain. False if any of them is still there.
    private func removeStoredKeys() -> Bool {
        var gone = true
        for key in [StorageKeys.currentNsec, StorageKeys.legacyNsec, StorageKeys.bunkerURI,
                    StorageKeys.bunkerClientKey, StorageKeys.bunkerUserPubkey] {
            do { try KeychainService.delete(key: key) } catch { gone = false }
        }
        return gone
    }

    /// Adds (or updates) the active account in the list, from what's stored for it.
    private func rememberCurrent() {
        guard isLoggedIn, !publicKeyHex.isEmpty else { return }
        var entry = SavedAccount(pubkey: publicKeyHex, method: loginMethod.rawValue)
        if loginMethod == .bunker {
            entry.bunkerURI = try? KeychainService.load(key: StorageKeys.bunkerURI)
            entry.bunkerClientKey = try? KeychainService.load(key: StorageKeys.bunkerClientKey)
            guard entry.bunkerURI != nil else { return }
        } else {
            entry.nsec = nsecString
            guard entry.nsec != nil else { return }
        }
        if let i = saved.firstIndex(where: { $0.pubkey == publicKeyHex }) { saved[i] = entry } else { saved.append(entry) }
        persistSaved()
    }

    /// Lets go of the active account in memory (not on the phone) before another one comes in,
    /// so everything that loads per account starts again.
    private func leaveCurrent() {
        bunkerClient?.disconnect()
        bunkerClient = nil
        isLoggedIn = false
        publicKeyHex = ""
        publicKeyNpub = ""
        privateKeyBytes = []
    }

    private func announce(old: String, removed: Bool = false) {
        guard old != publicKeyHex else { return }
        NotificationCenter.default.post(name: Self.accountChanged, object: self,
                                        userInfo: ["old": old, "new": publicKeyHex, "removed": removed])
    }

    /// Switches to another account on this phone. Returns false if it couldn't be opened.
    @discardableResult
    func switchTo(_ pubkey: String) -> Bool {
        guard pubkey != publicKeyHex, let entry = saved.first(where: { $0.pubkey == pubkey }) else { return pubkey == publicKeyHex }
        let old = publicKeyHex
        if entry.method == LoginMethod.bunker.rawValue {
            guard let uri = entry.bunkerURI, let clientKey = entry.bunkerClientKey else { return false }
            try? KeychainService.delete(key: StorageKeys.currentNsec)
            guard (try? KeychainService.save(key: StorageKeys.bunkerURI, value: uri)) != nil,
                  (try? KeychainService.save(key: StorageKeys.bunkerClientKey, value: clientKey)) != nil,
                  (try? KeychainService.save(key: StorageKeys.bunkerUserPubkey, value: pubkey)) != nil else { return false }
            UserDefaults.standard.set(LoginMethod.bunker.rawValue, forKey: StorageKeys.loginMethod)
            leaveCurrent()
            restoreBunkerSession()
            announce(old: old)
        } else {
            guard let nsec = entry.nsec, validateNsec(nsec),
                  (try? KeychainService.save(key: StorageKeys.currentNsec, value: nsec)) != nil else { return false }
            for key in [StorageKeys.bunkerURI, StorageKeys.bunkerClientKey, StorageKeys.bunkerUserPubkey] { try? KeychainService.delete(key: key) }
            UserDefaults.standard.set(entry.method, forKey: StorageKeys.loginMethod)
            // Steps aside from the current account and announces the change itself.
            try? activateNsec(nsec, method: LoginMethod(rawValue: entry.method) ?? .nsec)
        }
        return isLoggedIn && publicKeyHex == pubkey
    }

    /// Signs every account out of this phone (Delete account from this device).
    func removeAllAccounts() {
        let all = saved.map(\.pubkey)
        saved = []
        let listGone = persistSaved()
        logout()
        // The list of accounts (with their keys) stayed: none of them may open again by itself.
        if !listGone { keysLeftBehind = true; signedOut.formUnion(all) }
        for pk in all where pk != publicKeyHex {
            NotificationCenter.default.post(name: Self.accountChanged, object: self, userInfo: ["old": pk, "new": "", "removed": true])
        }
    }

    // MARK: - Login with nsec

    func loginWithNsec(_ nsec: String) throws {
        try loginWithNsec(nsec, method: .nsec)
    }

    func loginWithGeneratedNsec(_ nsec: String) throws {
        try loginWithNsec(nsec, method: .generated)
    }

    private func loginWithNsec(_ nsec: String, method: LoginMethod) throws {
        // Checked before saving, so a mistyped key can't overwrite a working one. Then saved
        // before signing in, so nobody believes they're signed in with a key that won't persist.
        guard validateNsec(nsec) else { throw KeyError.invalidNsec }
        try KeychainService.save(key: StorageKeys.currentNsec, value: nsec.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
        try activateNsec(nsec, method: method)
        UserDefaults.standard.set(method.rawValue, forKey: StorageKeys.loginMethod)
    }

    private func activateNsec(_ nsec: String, method: LoginMethod, restoring: Bool = false) throws {
        let trimmed = nsec.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard trimmed.hasPrefix("nsec1") else {
            throw KeyError.invalidNsec
        }

        let decoded = try NIP19.decode(trimmed)
        guard decoded.hrp == "nsec" else {
            throw KeyError.invalidNsec
        }
        let privBytes = try NIP19.hexToBytes(decoded.hex)
        guard privBytes.count == 32 else {
            throw KeyError.invalidNsec
        }

        let privateKey = try secp256k1.Signing.PrivateKey(dataRepresentation: privBytes)
        let pubkeyHex = NIP19.bytesToHex(privateKey.publicKey.xonly.bytes)
        if signedOut.contains(pubkeyHex) {
            // Left behind by a sign-out that couldn't finish: deleted now, never opened by itself.
            if restoring {
                if removeStoredKeys() { signedOut.remove(pubkeyHex) }
                throw KeyError.invalidNsec
            }
            signedOut.remove(pubkeyHex)   // the person signed in with it again
        }

        // Adding another account: the one in use steps aside first.
        let old = publicKeyHex
        if isLoggedIn, old != pubkeyHex { leaveCurrent() }
        publicKeyHex = pubkeyHex
        publicKeyNpub = try NIP19.encodePubkey(hexPubkey: pubkeyHex)
        privateKeyBytes = privBytes
        loginMethod = method
        isLoggedIn = true
        rememberCurrent()
        announce(old: old)
    }

    // MARK: - Login with bunker (NIP-46)

    func loginWithBunker(uri: String, onAuthURL: ((String) -> Void)? = nil) async throws {
        let parsed = try BunkerSession.parseURI(uri)
        guard !parsed.relays.isEmpty else { throw KeyError.invalidBunkerURI }

        let client = try NIP46Client(
            remotePubkeyHex: parsed.remotePubkey,
            relayURLs: parsed.relays,
            connectSecret: parsed.secret
        )

        client.onAuthURL = onAuthURL
        do {
            try await client.connect()
        } catch {
            client.disconnect()
            throw error
        }
        try await useSigner(client)
    }

    /// Relays a signer app answers a nostrconnect:// invitation on.
    static let signerRelays = ["wss://relay.primal.net", "wss://nos.lol", "wss://relay.ditto.pub"]

    /// Starts signing in with a signer app: the invitation to open or scan, and the client to wait on.
    func inviteSigner() throws -> (client: NIP46Client, uri: String, secret: String) {
        var relays = Self.signerRelays
        #if DEBUG
        // Development only: `-mpSignerRelay ws://localhost:…` tests signing in without public relays.
        let arguments = ProcessInfo.processInfo.arguments
        if let i = arguments.firstIndex(of: "-mpSignerRelay"), let relay = arguments[safe: i + 1] { relays = [relay] }
        #endif
        let client = try NIP46Client(remotePubkeyHex: "", relayURLs: relays, connectSecret: nil)
        let secret = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        return (client, client.invitationURI(secret: secret), secret)
    }

    func loginWithSigner(_ client: NIP46Client, secret: String) async throws {
        do {
            try await client.waitForSigner(secret: secret)
        } catch {
            client.disconnect()
            throw error
        }
        try await useSigner(client)
    }

    /// Signs in with a connected signer and keeps the session for later launches.
    private func useSigner(_ client: NIP46Client) async throws {
        let userPubkeyHex = client.publicKey
        guard !userPubkeyHex.isEmpty else { throw KeyError.invalidBunkerURI }
        let userNpub = try NIP19.encodePubkey(hexPubkey: userPubkeyHex)
        signedOut.remove(userPubkeyHex)   // signed in with it again, on purpose
        client.onAuthURL = NIP46Client.openApprovalPage

        let old = await MainActor.run { () -> String in
            let old = publicKeyHex
            if isLoggedIn, old != userPubkeyHex { leaveCurrent() }
            publicKeyHex = userPubkeyHex
            publicKeyNpub = userNpub
            privateKeyBytes = []
            loginMethod = .bunker
            bunkerClient = client
            isLoggedIn = true
            return old
        }

        // The signer approved this client key, so it's kept for later launches. A new key
        // would need a fresh connection, and the signer may reject the one-time secret.
        try KeychainService.save(key: StorageKeys.bunkerURI, value: client.sessionURI)
        try KeychainService.save(key: StorageKeys.bunkerClientKey, value: client.clientPrivkeyHex)
        try KeychainService.save(key: StorageKeys.bunkerUserPubkey, value: userPubkeyHex)
        try? KeychainService.delete(key: StorageKeys.currentNsec)
        UserDefaults.standard.set(LoginMethod.bunker.rawValue, forKey: StorageKeys.loginMethod)
        await MainActor.run {
            rememberCurrent()
            announce(old: old)
        }
    }

    // MARK: - Generate new keypair

    func generateNewKeypair() throws -> (nsec: String, npub: String) {
        let privateKey = try secp256k1.Signing.PrivateKey()
        let privateHex = NIP19.bytesToHex(Array(privateKey.dataRepresentation))
        let publicHex = NIP19.bytesToHex(privateKey.publicKey.xonly.bytes)

        let nsec = try NIP19.encodePrivkey(hexPrivkey: privateHex)
        let npub = try NIP19.encodePubkey(hexPubkey: publicHex)
        return (nsec, npub)
    }

    // MARK: - Logout

    /// Signs the active account out of this phone. When another account is on the phone, it
    /// switches to it and returns true.
    @discardableResult
    func logout() -> Bool {
        let old = publicKeyHex
        saved.removeAll { $0.pubkey == old }
        let listSaved = persistSaved()
        bunkerClient?.endSession()
        bunkerClient = nil
        isLoggedIn = false
        publicKeyHex = ""
        publicKeyNpub = ""
        privateKeyBytes = []
        loginMethod = .nsec
        let keysGone = removeStoredKeys()
        UserDefaults.standard.removeObject(forKey: StorageKeys.loginMethod)
        // Told to Settings, and remembered: that account must never open again by itself.
        keysLeftBehind = !(keysGone && listSaved)
        if keysLeftBehind, !old.isEmpty { signedOut.insert(old) }
        if let next = saved.first, switchTo(next.pubkey) {
            NotificationCenter.default.post(name: Self.accountChanged, object: self, userInfo: ["old": old, "new": publicKeyHex, "removed": true])
            return true
        }
        announce(old: old, removed: true)
        return false
    }

    // MARK: - Validation

    func validateNsec(_ nsec: String) -> Bool {
        do {
            let decoded = try NIP19.decode(nsec.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
            guard decoded.hrp == "nsec" else { return false }
            let bytes = try NIP19.hexToBytes(decoded.hex)
            guard bytes.count == 32 else { return false }
            _ = try secp256k1.Signing.PrivateKey(dataRepresentation: bytes)
            return true
        } catch {
            return false
        }
    }

    // MARK: - Derived keys

    var nsecString: String? {
        guard isLoggedIn, privateKeyBytes.count == 32 else { return nil }
        let hex = NIP19.bytesToHex(privateKeyBytes)
        return try? NIP19.encodePrivkey(hexPrivkey: hex)
    }

    // MARK: - Signer

    func makeSigner() throws -> EventSigner {
        if loginMethod == .bunker, let client = bunkerClient {
            return client
        }
        guard isLoggedIn, privateKeyBytes.count == 32, publicKeyHex.count == 64 else {
            throw KeyError.notLoggedIn
        }
        return LocalEventSigner(privateKeyBytes: privateKeyBytes, publicKeyHex: publicKeyHex)
    }

    /// Signers for the other accounts whose key is on this phone. One in a signer app isn't here: it
    /// can only sign while it's the account in use.
    func otherSigners() -> [EventSigner] {
        saved.compactMap { account in
            guard account.pubkey != publicKeyHex, let nsec = account.nsec, validateNsec(nsec),
                  let decoded = try? NIP19.decode(nsec), let bytes = try? NIP19.hexToBytes(decoded.hex) else { return nil }
            return LocalEventSigner(privateKeyBytes: bytes, publicKeyHex: account.pubkey)
        }
    }

    /// The user's key for private notes: signs and encrypts. Both the key on the phone and a
    /// signer app can do this.
    func makePrivateSigner() throws -> PrivateSigner {
        guard let signer = try makeSigner() as? PrivateSigner else { throw KeyError.notLoggedIn }
        return signer
    }

    // MARK: - Private

    private func loadStoredKey() {
        let savedMethod = UserDefaults.standard.string(forKey: StorageKeys.loginMethod)
            .flatMap { LoginMethod(rawValue: $0) } ?? .nsec

        // Restore bunker session in background
        if savedMethod == .bunker {
            restoreBunkerSession()
            return
        }

        let nsec: String?
        if let current = try? KeychainService.load(key: StorageKeys.currentNsec) {
            nsec = current
        } else if let legacy = try? KeychainService.load(key: StorageKeys.legacyNsec) {
            nsec = legacy
        } else {
            nsec = nil
        }

        guard let nsec else {
            // Started while the phone is locked: the key is there but unreadable until unlock.
            if KeychainService.isLockedOut(key: StorageKeys.currentNsec) { retryWhenUnlocked() }
            return
        }
        // Never delete a stored key because restoring it failed: it may be the user's only copy.
        guard (try? activateNsec(nsec, method: savedMethod, restoring: true)) != nil else { return }
        // Re-save so keys stored by older versions get the after-first-unlock protection too.
        try? KeychainService.save(key: StorageKeys.currentNsec, value: nsec)
        if (try? KeychainService.load(key: StorageKeys.legacyNsec)) != nil {
            // Move the key to its current name before removing the old one.
            guard (try? KeychainService.save(key: StorageKeys.currentNsec, value: nsec)) != nil else { return }
            try? KeychainService.delete(key: StorageKeys.legacyNsec)
        }
    }

    private var unlockObserver: NSObjectProtocol?

    /// Restores the account once the phone is unlocked, instead of staying signed out.
    private func retryWhenUnlocked() {
        guard unlockObserver == nil else { return }
        unlockObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main
        ) { [weak self] _ in
            guard let self else { return }
            if let observer = self.unlockObserver { NotificationCenter.default.removeObserver(observer) }
            self.unlockObserver = nil
            if !self.isLoggedIn { self.loadStoredKey() }
        }
    }

    private func restoreBunkerSession() {
        guard let uri = try? KeychainService.load(key: StorageKeys.bunkerURI) else {
            if KeychainService.isLockedOut(key: StorageKeys.bunkerURI) { retryWhenUnlocked() }
            return
        }

        guard let clientKey = try? KeychainService.load(key: StorageKeys.bunkerClientKey),
              let userPubkey = try? KeychainService.load(key: StorageKeys.bunkerUserPubkey),
              let clientKeyBytes = try? NIP19.hexToBytes(clientKey),
              let parsed = try? BunkerSession.parseURI(uri),
              let client = try? NIP46Client(
                remotePubkeyHex: parsed.remotePubkey,
                relayURLs: parsed.relays,
                connectSecret: parsed.secret,
                clientPrivkey: clientKeyBytes
              ),
              let userNpub = try? NIP19.encodePubkey(hexPubkey: userPubkey) else {
            // Sessions from older versions didn't keep a client key, so they connect again.
            Task { @MainActor in try? await self.loginWithBunker(uri: uri) }
            return
        }
        if signedOut.contains(userPubkey) {
            // Signed out, but the Keychain kept the session: deleted now, never reopened.
            if removeStoredKeys() { signedOut.remove(userPubkey) }
            return
        }

        client.onAuthURL = NIP46Client.openApprovalPage
        client.resume(userPubkey: userPubkey)
        publicKeyHex = userPubkey
        publicKeyNpub = userNpub
        privateKeyBytes = []
        loginMethod = .bunker
        bunkerClient = client
        isLoggedIn = true
        rememberCurrent()
    }
}

// MARK: - KeyError

enum KeyError: LocalizedError {
    case invalidNsec
    case invalidBunkerURI
    case signingFailed
    case notLoggedIn
    case keychainError(String)

    var errorDescription: String? {
        switch self {
        case .invalidNsec: return "That isn't a complete private key. It should start with nsec1."
        case .invalidBunkerURI: return "That isn't a complete signer link. It should start with bunker://"
        case .signingFailed: return "Failed to sign event"
        case .notLoggedIn: return "Sign in required"
        case .keychainError(let msg): return "Keychain error: \(msg)"
        }
    }
}
