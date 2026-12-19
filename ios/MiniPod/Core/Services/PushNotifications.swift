import Foundation
import UserNotifications
#if canImport(UIKit)
import UIKit
#endif

// MARK: - Notifications for private and group notes
// Off until the person turns them on. When on, the phone's push token is left on MiniPod's bridge
// with the person's npub (proved with a NIP-98 event). A watcher then sends an empty alert, "New
// private note", when a gift-wrapped note for that npub reaches a relay. The server never sees who
// sent it or what it says. Turning notifications off or signing out removes the token (offline: once the server is reached).

@MainActor
final class PushNotifications: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    static let shared = PushNotifications()

    static let enabledKey = "minipod.push.enabled"
    static let askedKey = "minipod.push.asked"
    /// Tokens whose removal didn't reach the server yet; tried again until it does.
    static let pendingOffKey = "minipod.push.pendingOff"
    /// Posted when an alert is tapped: open Private.
    static let openPrivate = Notification.Name("minipod.push.openPrivate")
    /// Posted when an alert arrives while MiniPod is open: check for new notes now.
    static let newNote = Notification.Name("minipod.push.newNote")

    @Published private(set) var enabled = UserDefaults.standard.bool(forKey: enabledKey)
    /// The one-time question was answered (either way).
    @Published private(set) var asked = UserDefaults.standard.bool(forKey: askedKey)

    /// An alert was tapped and the chats aren't open yet. Tapping one often starts the app, long
    /// before there is a screen to open them.
    var openPrivateWaiting = false

    /// This phone's token: the one Apple gave this launch, else the one last sent to the server
    /// (so a removal works before Apple answers, or offline).
    private var token: String? {
        get { UserDefaults.standard.string(forKey: Self.lastTokenKey) }
        set { UserDefaults.standard.set(newValue, forKey: Self.lastTokenKey) }
    }
    private var signer: EventSigner?
    /// The account this phone may be signed up for, kept across restarts. Set before the sign-up is
    /// sent (it may land even if the answer is lost), so a later switch always removes it.
    private var registeredFor: String? {
        get { UserDefaults.standard.string(forKey: Self.registeredForKey) }
        set { UserDefaults.standard.set(newValue, forKey: Self.registeredForKey) }
    }
    private static let lastTokenKey = "minipod.push.lastToken"
    private static let registeredForKey = "minipod.push.registeredFor"

    private override init() {
        super.init()
        UNUserNotificationCenter.current().delegate = self
    }

    static var pushURLBase: URL? {
        guard var c = URLComponents(string: TalkSession.bridgeURL) else { return nil }
        c.scheme = c.scheme == "ws" ? "http" : "https"
        c.query = nil
        c.path = ""
        return c.url
    }

    /// Called whenever the signed-in person changes (nil when signed out).
    func configure(signer newSigner: EventSigner?) {
        let old = signer
        signer = newSigner
        if let old, old.publicKey != newSigner?.publicKey, let token, registeredFor == old.publicKey {
            registeredFor = nil
            // Only the old account's sign-up: if this one signs up meanwhile, the server keeps it.
            remove(token, signer: old, account: old.publicKey)
            // Nobody signed in now: Apple retires this phone's token too, so no alert can reach it
            // even if the server never got the removal. A new one comes with the next sign-up.
            if newSigner == nil {
                #if canImport(UIKit)
                UIApplication.shared.unregisterForRemoteNotifications()
                #endif
            }
        } else if old == nil, let newSigner, let stale = registeredFor, stale != newSigner.publicKey, let token {
            // Just started: signed up last time for an account that isn't the one in use now.
            registeredFor = nil
            remove(token, signer: newSigner, account: stale)
        }
        if let newSigner { retryRemovals(signer: newSigner) }
        guard enabled, newSigner != nil else { return }
        Task { await refreshPermissionAndRegister() }
    }

    /// The person said yes: ask iOS, then register.
    @discardableResult
    func turnOn() async -> Bool {
        markAsked()
        let granted = (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])) ?? false
        setEnabled(granted)
        if granted { registerWithApple() }
        return granted
    }

    func turnOff() {
        markAsked()
        setEnabled(false)
        if let token, let signer {
            registeredFor = nil
            remove(token, signer: signer)
        } else if let token {
            // Signed out already: removed once someone signs in again.
            Self.addPendingOff(token)
        }
    }

    /// Sign-ups and removals go to the server one at a time, in the order they were made, so a
    /// slow one can never land after the one that replaced it.
    private var serverQueue: Task<Void, Never>?
    private func inOrder(_ work: @escaping @MainActor () async -> Void) {
        let before = serverQueue
        serverQueue = Task { @MainActor in
            await before?.value
            await work()
        }
    }

    /// Removal that survives a lost connection: kept until the server confirms it. With `account`,
    /// only that account's sign-up is removed (after a switch); without, whatever this phone has.
    private func remove(_ token: String, signer: EventSigner, account: String? = nil) {
        Self.addPendingOff(token, account: account)
        var body = ["token": token]
        if let account { body["pubkey"] = account }
        inOrder {
            if await Self.post("/push/unregister", body, signer: signer) { Self.dropPendingOff(token, account: account) }
        }
    }

    private func retryRemovals(signer: EventSigner) {
        let waiting = UserDefaults.standard.stringArray(forKey: Self.pendingOffKey) ?? []
        for entry in waiting {
            let parts = entry.split(separator: "\t", maxSplits: 1).map(String.init)
            let t = parts[0], account = parts.count > 1 ? parts[1] : nil
            // This phone's own sign-up for the account in use stays (it's registered again just after).
            if enabled, t == token, account == nil || account == signer.publicKey { Self.dropPendingOff(t, account: account) }
            else { remove(t, signer: signer, account: account) }
        }
    }

    // Removals that didn't reach the server yet. Each is a token, and after an account switch also the
    // account ("token<TAB>account"): then only that account's sign-up goes, never the one in use now.
    private static func entry(_ token: String, _ account: String?) -> String { account.map { token + "\t" + $0 } ?? token }

    private static func addPendingOff(_ token: String, account: String? = nil) {
        let e = entry(token, account)
        var list = UserDefaults.standard.stringArray(forKey: pendingOffKey) ?? []
        if !list.contains(e) { list.append(e) }
        UserDefaults.standard.set(Array(list.suffix(10)), forKey: pendingOffKey)
    }

    private static func dropPendingOff(_ token: String, account: String? = nil) {
        let e = entry(token, account)
        let list = (UserDefaults.standard.stringArray(forKey: pendingOffKey) ?? []).filter { $0 != e }
        UserDefaults.standard.set(list, forKey: pendingOffKey)
    }

    func markAsked() {
        asked = true
        UserDefaults.standard.set(true, forKey: Self.askedKey)
    }

    private func setEnabled(_ on: Bool) {
        enabled = on
        UserDefaults.standard.set(on, forKey: Self.enabledKey)
    }

    private func refreshPermissionAndRegister() async {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        if settings.authorizationStatus == .denied { return }
        registerWithApple()
    }

    private func registerWithApple() {
        #if canImport(UIKit)
        UIApplication.shared.registerForRemoteNotifications()
        #endif
    }

    /// From the AppDelegate.
    func didRegister(deviceToken: Data) {
        let hex = deviceToken.map { String(format: "%02x", $0) }.joined()
        // Apple gave this phone a new token: the old one's sign-up goes.
        if let old = token, old != hex { Self.addPendingOff(old) }
        token = hex
        guard enabled, let signer else { return }
        let me = signer.publicKey
        inOrder { [self] in
            // Turned off, or another account took over, while waiting its turn: not signed up.
            guard enabled, self.signer?.publicKey == me else { return }
            #if DEBUG
            let env = "sandbox"
            #else
            let env = "production"
            #endif
            Self.dropPendingOff(hex)   // on again: this token isn't waiting to be removed any more
            registeredFor = me
            await Self.post("/push/register", ["platform": "ios", "token": hex, "env": env], signer: signer)
        }
    }

    // Every note a person sends also goes to their own inbox, and the server can't tell that copy
    // from someone else's note (telling it would say who sent what). So the phone remembers that
    // it just sent one, and doesn't announce it while MiniPod is open.
    nonisolated static func noteSent() {
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: "minipod.push.lastSent")
    }
    nonisolated private static var justSent: Bool {
        abs(Date().timeIntervalSince1970 - UserDefaults.standard.double(forKey: "minipod.push.lastSent")) < 15
    }

    @discardableResult
    nonisolated private static func post(_ path: String, _ body: [String: Any], signer: EventSigner, timeout: TimeInterval = 15) async -> Bool {
        guard let base = await MainActor.run(body: { pushURLBase }),
              let url = URL(string: path, relativeTo: base)?.absoluteURL,
              let data = try? JSONSerialization.data(withJSONObject: body) else { return false }
        do {
            let auth = try await TalkAuth.proof(url: url.absoluteString, method: "POST", body: data, signer: signer)
            var request = URLRequest(url: url, timeoutInterval: timeout)
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.setValue("Nostr \(auth)", forHTTPHeaderField: "Authorization")
            request.httpBody = data
            let (_, response) = try await URLSession.shared.data(for: request)
            return (response as? HTTPURLResponse)?.statusCode == 200
        } catch {
            return false
        }
    }

    // MARK: UNUserNotificationCenterDelegate

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                            withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        Task { @MainActor in NotificationCenter.default.post(name: Self.newNote, object: nil) }
        // Chats check for new notes either way; only the banner is skipped.
        completionHandler(Self.justSent ? [] : [.banner, .sound, .list])
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                            withCompletionHandler completionHandler: @escaping () -> Void) {
        Task { @MainActor in
            Self.shared.openPrivateWaiting = true
            NotificationCenter.default.post(name: Self.openPrivate, object: nil)
            NotificationCenter.default.post(name: Self.newNote, object: nil)
        }
        completionHandler()
    }
}
