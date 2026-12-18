import SwiftUI
import Combine
import os

final class SettingsViewModel: ObservableObject {
    private static let log = Logger(subsystem: Bundle.main.bundleIdentifier ?? "net.minipod", category: "Settings")

    private enum StorageKeys {
        static let currentTheme = "minipod.theme"
        static let legacyTheme = "sharp.theme"
        static let currentColorMode = "minipod.colorMode"
        static let legacyColorMode = "sharp.colorMode"
        static let currentRelays = "minipod.relays"
        static let legacyRelays = "sharp.relays"
        static let currentLightningAddress = "minipod.lightningAddress"
        static let legacyLightningAddress = "sharp.lightningAddress"
        static let currentUseDefaultRelays = "minipod.useDefaultRelays"
        static let legacyUseDefaultRelays = "sharp.useDefaultRelays"
        static let nwcURI = "minipod.nwcURI"
    }

    // Any saved relay set that matches one of these snapshots gets migrated to DefaultRelays.urls
    private static let legacyRelaySnapshots: [[String]] = [
        ["wss://relay.primal.net", "wss://relay.nostr.band", "wss://relay.damus.io", "wss://nos.lol"],
        ["wss://nos.lol", "wss://nostr.mom", "wss://relay.nostr.nu", "wss://relay.0xchat.com"],
        ["wss://relay.primal.net", "wss://relay.damus.io", "wss://relay.nostr.band", "wss://relay.snort.social", "wss://relay.nostr.wine"],
        ["wss://relay.primal.net", "wss://relay.damus.io", "wss://nos.lol", "wss://relay.nostr.band", "wss://relay.snort.social"],
        ["wss://noornode.nostr1.com", "wss://relay.primal.net", "wss://relay.damus.io", "wss://nos.lol", "wss://relay.nostr.band", "wss://relay.snort.social"],
        ["wss://relay.nostr.net", "wss://relay.primal.net", "wss://relay.damus.io", "wss://nos.lol", "wss://relay.nostr.band", "wss://relay.snort.social"]
    ]
    private static let deprecatedRelays: Set<String> = DefaultRelays.dead.union(["wss://relay.nostr.wine"])

    @Published var currentTheme: AppTheme {
        didSet { UserDefaults.standard.set(currentTheme.rawValue, forKey: StorageKeys.currentTheme) }
    }
    @Published var colorMode: ColorMode {
        didSet { UserDefaults.standard.set(colorMode.rawValue, forKey: StorageKeys.currentColorMode) }
    }
    @Published var relays: [String] {
        didSet { UserDefaults.standard.set(relays, forKey: StorageKeys.currentRelays) }
    }
    @Published var lightningAddress: String {
        didSet { UserDefaults.standard.set(lightningAddress, forKey: StorageKeys.currentLightningAddress) }
    }
    @Published var useDefaultRelays: Bool {
        didSet { UserDefaults.standard.set(useDefaultRelays, forKey: StorageKeys.currentUseDefaultRelays) }
    }
    @Published var nwcURI: String = "" {
        didSet {
            // nwcClient is @Published — mutations must happen on the main thread.
            dispatchPrecondition(condition: .onQueue(.main))
            if nwcURI.isEmpty {
                do {
                    try KeychainService.delete(key: StorageKeys.nwcURI)
                } catch {
                    Self.log.error("Keychain delete nwcURI failed: \(error.localizedDescription, privacy: .public)")
                }
                nwcClient?.disconnect()
                nwcClient = nil
            } else {
                do {
                    try KeychainService.save(key: StorageKeys.nwcURI, value: nwcURI)
                } catch {
                    Self.log.error("Keychain save nwcURI failed: \(error.localizedDescription, privacy: .public)")
                }
                connectWallet()
            }
        }
    }

    /// Live NWC client — non-nil when a valid URI is set and the relay is reachable.
    @Published private(set) var nwcClient: NWCClient?

    var isWalletConnected: Bool { !nwcURI.trimmingCharacters(in: .whitespaces).isEmpty }

    /// (Re-)connect the NWC WebSocket. Safe to call multiple times.
    func connectWallet() {
        nwcClient?.disconnect()
        nwcClient = nil
        guard !nwcURI.isEmpty, let client = try? NWCClient(uri: nwcURI) else { return }
        nwcClient = client
        client.connect()
    }

    /// Disconnect and clear the NWC URI and client.
    func disconnectWallet() {
        nwcURI = ""   // didSet handles cleanup
    }

    func clearPrivateAccountData() {
        disconnectWallet()
        lightningAddress = ""
        UserDefaults.standard.removeObject(forKey: StorageKeys.currentLightningAddress)
        UserDefaults.standard.removeObject(forKey: StorageKeys.legacyLightningAddress)
    }

    var activeRelays: [String] {
        useDefaultRelays ? DefaultRelays.urls : (relays.isEmpty ? DefaultRelays.urls : relays)
    }

    /// Older screens (edit profile, legal pages) take the theme's colours, so the app looks like one design.
    var colors: ThemeColors { Self.designKitColors() }

    /// The current theme expressed as the older theme colours.
    static func designKitColors() -> ThemeColors {
        let style = MPStyle(rawValue: UserDefaults.standard.string(forKey: MPStyleSetting.key) ?? "") ?? .dark
        let p = style.palette
        return ThemeColors(
            accent: p.accent, accentBorder: p.playingRim, accentSurface: p.glassSelected,
            textPrimary: p.text, textSecondary: p.secondaryText, borderBase: p.rim,
            cardBg: p.glassFill, appBg: p.background, dockBg: p.glassFill,
            micButtonBg: p.accent, micButtonText: p.onAccent, progressFill: p.accent,
            rgb: (0, 0, 0)
        )
    }

    init() {
        let savedTheme = Self.migratedString(currentKey: StorageKeys.currentTheme, legacyKey: StorageKeys.legacyTheme)
        currentTheme = AppTheme(rawValue: savedTheme ?? "") ?? .green

        let savedMode = Self.migratedString(currentKey: StorageKeys.currentColorMode, legacyKey: StorageKeys.legacyColorMode)
        colorMode = ColorMode(rawValue: savedMode ?? "") ?? .dark

        lightningAddress = Self.migratedString(
            currentKey: StorageKeys.currentLightningAddress,
            legacyKey: StorageKeys.legacyLightningAddress
        ) ?? ""
        let storedNWC = (try? KeychainService.load(key: StorageKeys.nwcURI)) ?? ""
        nwcURI = storedNWC
        if let migratedUseDefaultRelays = Self.migratedBool(
            currentKey: StorageKeys.currentUseDefaultRelays,
            legacyKey: StorageKeys.legacyUseDefaultRelays
        ) {
            useDefaultRelays = migratedUseDefaultRelays
        } else {
            useDefaultRelays = true
        }

        let savedRelays = Self.migratedStringArray(
            currentKey: StorageKeys.currentRelays,
            legacyKey: StorageKeys.legacyRelays
        )
        if let savedRelays {
            let normalizedSavedRelays = Self.normalizeRelayList(savedRelays)
            let sanitizedSavedRelays = normalizedSavedRelays.filter { !Self.deprecatedRelays.contains($0) }
            let isLegacy = Self.legacyRelaySnapshots.contains { Set(savedRelays) == Set($0) }

            if isLegacy || sanitizedSavedRelays.isEmpty {
                relays = DefaultRelays.urls
                UserDefaults.standard.set(relays, forKey: StorageKeys.currentRelays)
            } else {
                relays = sanitizedSavedRelays
                if sanitizedSavedRelays != savedRelays {
                    UserDefaults.standard.set(relays, forKey: StorageKeys.currentRelays)
                }
            }
        } else {
            relays = DefaultRelays.urls
        }

        // Restore NWC connection if a URI was saved (didSet doesn't fire during init)
        if !storedNWC.isEmpty { connectWallet() }

        // Each account on the phone keeps its own wallet and Lightning address.
        accountObserver = NotificationCenter.default.addObserver(forName: KeyManager.accountChanged, object: nil, queue: .main) { [weak self] note in
            guard let self,
                  let old = note.userInfo?["old"] as? String, let new = note.userInfo?["new"] as? String else { return }
            let removed = note.userInfo?["removed"] as? Bool ?? false
            if removed { Self.forgetWallet(of: old) } else if !old.isEmpty { self.stashWallet(for: old) }
            // On launch (no old account) the wallet in use already belongs to this one.
            guard !old.isEmpty, !new.isEmpty else { return }
            self.restoreWallet(for: new)
        }
    }

    private var accountObserver: NSObjectProtocol?
    private static func walletKey(_ pubkey: String) -> String { StorageKeys.nwcURI + "." + pubkey }
    private static func addressKey(_ pubkey: String) -> String { StorageKeys.currentLightningAddress + "." + pubkey }

    private func stashWallet(for pubkey: String) {
        if nwcURI.isEmpty { try? KeychainService.delete(key: Self.walletKey(pubkey)) }
        else { try? KeychainService.save(key: Self.walletKey(pubkey), value: nwcURI) }
        UserDefaults.standard.set(lightningAddress, forKey: Self.addressKey(pubkey))
    }

    private func restoreWallet(for pubkey: String) {
        let uri = (try? KeychainService.load(key: Self.walletKey(pubkey))) ?? ""
        if uri != nwcURI { nwcURI = uri }
        lightningAddress = UserDefaults.standard.string(forKey: Self.addressKey(pubkey)) ?? ""
    }

    private static func forgetWallet(of pubkey: String) {
        guard !pubkey.isEmpty else { return }
        try? KeychainService.delete(key: walletKey(pubkey))
        UserDefaults.standard.removeObject(forKey: addressKey(pubkey))
    }

    func addRelay(_ urlString: String) {
        let trimmed = urlString.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.isValidRelayURL(trimmed),
              !Self.deprecatedRelays.contains(trimmed),
              !relays.contains(trimmed) else { return }
        relays.append(trimmed)
    }

    func removeRelay(_ url: String) {
        guard relays.count > 1 else { return }
        relays.removeAll { $0 == url }
        if relays.isEmpty {
            relays = DefaultRelays.urls
        }
    }

    private static func normalizeRelayList(_ urls: [String]) -> [String] {
        var seen = Set<String>()
        var normalized: [String] = []

        for raw in urls {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard isValidRelayURL(trimmed) else { continue }
            guard seen.insert(trimmed).inserted else { continue }
            normalized.append(trimmed)
        }

        return normalized
    }

    private static func isValidRelayURL(_ urlString: String) -> Bool {
        RelayURLValidator.isAllowed(urlString)
    }

    private static func migratedString(currentKey: String, legacyKey: String) -> String? {
        if let currentValue = UserDefaults.standard.string(forKey: currentKey) {
            return currentValue
        }
        guard let legacyValue = UserDefaults.standard.string(forKey: legacyKey) else { return nil }
        UserDefaults.standard.set(legacyValue, forKey: currentKey)
        return legacyValue
    }

    private static func migratedStringArray(currentKey: String, legacyKey: String) -> [String]? {
        if let currentValue = UserDefaults.standard.stringArray(forKey: currentKey) {
            return currentValue
        }
        guard let legacyValue = UserDefaults.standard.stringArray(forKey: legacyKey) else { return nil }
        UserDefaults.standard.set(legacyValue, forKey: currentKey)
        return legacyValue
    }

    private static func migratedBool(currentKey: String, legacyKey: String) -> Bool? {
        if UserDefaults.standard.object(forKey: currentKey) != nil {
            return UserDefaults.standard.bool(forKey: currentKey)
        }
        guard UserDefaults.standard.object(forKey: legacyKey) != nil else { return nil }
        let legacyValue = UserDefaults.standard.bool(forKey: legacyKey)
        UserDefaults.standard.set(legacyValue, forKey: currentKey)
        return legacyValue
    }
}
