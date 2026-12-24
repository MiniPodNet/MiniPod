import Foundation
import UserNotifications
#if canImport(UIKit)
import UIKit
#endif

// MARK: - Notifications for private and group notes
// Off until the person turns them on. When on, the phone's push token is left on MiniPod's bridge
// with the person's npub (proved with a NIP-98 event). A watcher then sends an empty alert, "New
// private note", when a gift-wrapped note for that npub reaches a relay. The server never sees who
// sent it or what it says. Every account on the phone is signed up, so a note for one not in use now
// still alerts. Turning notifications off or signing out removes the token (offline: once the server is reached).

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
    /// The account the tapped alert was for.
    var openAccount: String?

    /// This phone's token: the one Apple gave this launch, else the one last sent to the server
    /// (so a removal works before Apple answers, or offline).
    private var token: String? {
        get { UserDefaults.standard.string(forKey: Self.lastTokenKey) }
        set { UserDefaults.standard.set(newValue, forKey: Self.lastTokenKey) }
    }
    private var signer: EventSigner?
    /// The other accounts whose key is on this phone.
    private var others: [EventSigner] = []
    /// The accounts this phone may be signed up for, kept across restarts. Added before the sign-up is
    /// sent (it may land even if the answer is lost), so signing out always removes it.
    private var registered: Set<String> {
        get {
            if let list = UserDefaults.standard.stringArray(forKey: Self.registeredKey) { return Set(list) }
            // Before, one account at a time.
            return Set([UserDefaults.standard.string(forKey: "minipod.push.registeredFor")].compactMap { $0 })
        }
        set { UserDefaults.standard.set(Array(newValue), forKey: Self.registeredKey) }
    }
    private static let lastTokenKey = "minipod.push.lastToken"
    private static let registeredKey = "minipod.push.registered"
    nonisolated private static let activeKey = "minipod.push.active"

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

    /// Called whenever the account in use changes (nil when signed out). `accounts`: every account on
    /// this phone; `others`: those that can sign without being the one in use.
    func configure(signer newSigner: EventSigner?, others: [EventSigner], accounts: [String]) {
        let old = signer
        signer = newSigner
        self.others = others
        UserDefaults.standard.set(newSigner?.publicKey, forKey: Self.activeKey)
        // Nobody yet at a start with the phone locked: nothing is removed then.
        if let by = newSigner ?? old {
            let here = Set(accounts + [newSigner?.publicKey].compactMap { $0 })
            let gone = registered.subtracting(here)
            registered = registered.intersection(here)
            for account in gone {
                Self.forgetTag(account)
                if let token { remove(token, signer: by, account: account) }
            }
            // No account left: Apple retires this phone's token too, so no alert can reach it even if
            // the server never got the removal. A new one comes with the next sign-up.
            if here.isEmpty {
                #if canImport(UIKit)
                UIApplication.shared.unregisterForRemoteNotifications()
                #endif
            }
        }
        if let newSigner { retryRemovals(signer: newSigner) }
        guard enabled, newSigner != nil else { return }
        Task { await refreshPermissionAndRegister() }
    }

    private func isHere(_ account: String) -> Bool {
        signer?.publicKey == account || others.contains { $0.publicKey == account } || registered.contains(account)
    }

    // A random word for each account, known only to this phone and MiniPod's server. It comes back with
    // an alert, so a tap opens the account the note was for.
    nonisolated private static let tagsKey = "minipod.push.tags"
    nonisolated private static var tags: [String: String] {
        get { UserDefaults.standard.dictionary(forKey: tagsKey) as? [String: String] ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: tagsKey) }
    }
    private static func tag(for account: String) -> String {
        if let known = tags[account] { return known }
        let new = String(format: "%016llx", UInt64.random(in: .min ... .max))
        tags[account] = new
        return new
    }
    private static func forgetTag(_ account: String) { tags[account] = nil }
    nonisolated private static func account(of notification: UNNotification) -> String? {
        guard let tag = notification.request.content.userInfo["a"] as? String else { return nil }
        return tags.first { $0.value == tag }?.key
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
        registered = []
        if let token, let signer {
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
            // This phone's own sign-ups stay (they're made again just after).
            if enabled, t == token, account == nil || isHere(account!) { Self.dropPendingOff(t, account: account) }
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
        #if DEBUG
        let env = "sandbox"
        #else
        let env = "production"
        #endif
        guard enabled, let signer else { return }
        Self.dropPendingOff(hex)   // on again: this token isn't waiting to be removed any more
        // The one in use goes last: it may have to wait for its signer app.
        for each in others + [signer] {
            let account = each.publicKey
            inOrder { [self] in
                // Turned off, or signed out, while waiting its turn: not signed up.
                guard enabled, self.signer?.publicKey == account || others.contains(where: { $0.publicKey == account }) else { return }
                Self.dropPendingOff(hex, account: account)
                registered.insert(account)
                await Self.post("/push/register", ["platform": "ios", "token": hex, "env": env, "multi": true, "tag": Self.tag(for: account)], signer: each)
            }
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
        // (One for another account on this phone isn't the copy of what was just sent.)
        let account = Self.account(of: notification), active = UserDefaults.standard.string(forKey: Self.activeKey)
        completionHandler(Self.justSent && (account == nil || account == active) ? [] : [.banner, .sound, .list])
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                            withCompletionHandler completionHandler: @escaping () -> Void) {
        let account = Self.account(of: response.notification)
        Task { @MainActor in
            Self.shared.openAccount = account
            Self.shared.openPrivateWaiting = true
            NotificationCenter.default.post(name: Self.openPrivate, object: nil)
            NotificationCenter.default.post(name: Self.newNote, object: nil)
        }
        completionHandler()
    }
}
