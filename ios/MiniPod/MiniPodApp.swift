import SwiftUI
import Combine
import AVFoundation
import os
#if canImport(UIKit)
import UIKit
#endif

private let appLog = Logger(subsystem: Bundle.main.bundleIdentifier ?? "net.minipod", category: "App")

// MARK: - AppDelegate

#if canImport(UIKit)
// The audio session isn't activated on becoming active: that would stop another app's music
// just for opening MiniPod. AudioPlayer activates it whenever something plays.
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        _ = PushNotifications.shared   // becomes the notification delegate, so tapped alerts open Private
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        Task { @MainActor in PushNotifications.shared.didRegister(deviceToken: deviceToken) }
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        appLog.error("Push registration failed: \(error.localizedDescription, privacy: .public)")
    }
}
#endif

// MARK: - App

@main
struct MiniPodApp: App {
    #if canImport(UIKit)
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    #endif

    @StateObject private var audioPlayer = AudioPlayer()
    @StateObject private var keyManager = KeyManager()
    @StateObject private var relayPool = RelayPool.shared
    @StateObject private var settingsVM = SettingsViewModel()
    @StateObject private var toastStore = ToastStore()
    @StateObject private var draftStore = DraftStore()
    @StateObject private var blockList = BlockList()


    init() {
        // Larger image cache: 32 MB memory, 256 MB disk — improves avatar load perf
        URLCache.shared = URLCache(
            memoryCapacity: 32 * 1024 * 1024,
            diskCapacity: 256 * 1024 * 1024
        )
        // Load the verified audio cache index from disk in the background.
        Task.detached(priority: .utility) {
            await VerifiedBlobCache.shared.loadFromDisk()
        }

        // Configure audio session off the main thread so it doesn't block app launch.
        // A short delay avoids the -50 (kAudio_ParamError) that occurs when
        // setCategory/setActive are called before the audio subsystem is ready.
        Task.detached(priority: .userInitiated) {
            try? await Task.sleep(nanoseconds: 500_000_000) // 0.5 s
            do {
                try AudioSession.shared.configure()
            } catch {
                appLog.error("AudioSession configure failed: \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    private var appContainer: some View {
        AppContainer(
            audioPlayer: audioPlayer,
            keyManager: keyManager,
            relayPool: relayPool,
            settingsVM: settingsVM,
            toastStore: toastStore,
            draftStore: draftStore,
            blockList: blockList
        )
    }

    var body: some Scene {
        WindowGroup {
            appContainer
        }
    }
}

// MARK: - FeedDependencies
// Groups ContactListManager + FeedViewModel so they can be initialized exactly once
// via the closure form of @StateObject — avoiding the SwiftUI pitfall where
// AppContainer.init can be called multiple times but @StateObject(wrappedValue:) is
// eager, creating extra instances that fire unwanted background tasks.

final class FeedDependencies: ObservableObject {
    let contactList: ContactListManager
    let feedVM: FeedViewModel
    let friendList: FriendList

    init(relayPool: RelayPool, keyManager: KeyManager, audioPlayer: AudioPlayer, blockList: BlockList) {
        let contactListManager = ContactListManager(relayPool: relayPool, keyManager: keyManager)
        let feedService = FeedService(relayPool: relayPool)
        let blossomResolver = BlossomResolver(relayPool: relayPool)
        let feedSource = NostrFeedSource(
            feedService: feedService,
            relayPool: relayPool,
            keyManager: keyManager,
            contactList: contactListManager,
            resolver: blossomResolver
        )
        let reactionsService = ReactionsService(relayPool: relayPool)
        contactList = contactListManager
        friendList = FriendList(relayPool: relayPool, keyManager: keyManager)
        feedVM = FeedViewModel(
            feedSource: feedSource,
            reactionsService: reactionsService,
            audioPlayer: audioPlayer,
            relayPool: relayPool,
            keyManager: keyManager,
            contactList: contactListManager,
            blockList: blockList
        )
    }
}

// MARK: - AppContainer
// Holds all root-level state objects and wires dependencies together.

struct AppContainer: View {
    let audioPlayer: AudioPlayer
    let keyManager: KeyManager
    let relayPool: RelayPool
    let settingsVM: SettingsViewModel
    let toastStore: ToastStore
    let draftStore: DraftStore
    let blockList: BlockList

    @Environment(\.scenePhase) private var scenePhase

    // Closure form ensures the FeedDependencies init (and its side-effects) runs only once,
    // even though SwiftUI may call AppContainer.init multiple times during layout.
    @StateObject private var deps: FeedDependencies

    init(
        audioPlayer: AudioPlayer,
        keyManager: KeyManager,
        relayPool: RelayPool,
        settingsVM: SettingsViewModel,
        toastStore: ToastStore,
        draftStore: DraftStore,
        blockList: BlockList
    ) {
        self.audioPlayer = audioPlayer
        self.keyManager = keyManager
        self.relayPool = relayPool
        self.settingsVM = settingsVM
        self.toastStore = toastStore
        self.draftStore = draftStore
        self.blockList = blockList
        _deps = StateObject(wrappedValue: FeedDependencies(
            relayPool: relayPool,
            keyManager: keyManager,
            audioPlayer: audioPlayer,
            blockList: blockList
        ))
    }

    var body: some View {
        RootView(audioPlayer: audioPlayer, relayPool: relayPool)
            .environmentObject(audioPlayer)
            .environmentObject(keyManager)
            .environmentObject(relayPool)
            .environmentObject(settingsVM)
            .environmentObject(toastStore)
            .environmentObject(draftStore)
            .environmentObject(deps.feedVM)
            .environmentObject(deps.contactList)
            .environmentObject(deps.friendList)
            .environmentObject(blockList)
            .task(id: settingsVM.activeRelays) {
                relayPool.connect(relays: settingsVM.activeRelays)
            }
            // Drafts are each account's own.
            .onReceive(keyManager.$publicKeyHex.combineLatest(keyManager.$accountPubkeys)) { account, all in
                draftStore.use(account: account, accountsOnPhone: all)
            }
            .onChange(of: scenePhase) { phase in
                if phase != .inactive { relayPool.setInBackground(phase == .background) }
            }
            .overlay {
                // Obscure sensitive UI in App Switcher screenshots
                if scenePhase != .active {
                    Rectangle()
                        .fill(.ultraThinMaterial)
                        .ignoresSafeArea()
                }
            }
    }
}
