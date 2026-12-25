import SwiftUI

extension View {
    /// Hides a big view's type, so the views around it stay shallow (see ListenView's `page`).
    /// Not for rows inside a lazy list: it would stop them loading one by one.
    func erased() -> AnyView { AnyView(self) }
}

struct RootView: View {
    // Passed in, not watched: the player changes every second while a clip plays and relays
    // connect and drop all the time, and nothing here shows either. Watching them redrew the
    // whole app each time.
    let audioPlayer: AudioPlayer
    @EnvironmentObject private var keyManager: KeyManager
    let relayPool: RelayPool
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var feedVM: FeedViewModel

    var body: some View {
        GeometryReader { proxy in
            ZStack(alignment: .top) {
                settings.colors.appBgGradient
                    .ignoresSafeArea()

                RadialGradient(
                    colors: [
                        Color(
                            red: settings.colors.rgb.0,
                            green: settings.colors.rgb.1,
                            blue: settings.colors.rgb.2
                        ).opacity(settings.colorMode == .dark ? 0.14 : 0.09),
                        .clear
                    ],
                    center: .top,
                    startRadius: 24,
                    endRadius: 520
                )
                .ignoresSafeArea()

                feed
                    .frame(width: proxy.size.width, height: proxy.size.height, alignment: .top)

                // Toast overlay — always on top
                VStack {
                    ToastView()
                    Spacer()
                }
                .allowsHitTesting(false)
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
        }
        .preferredColorScheme(colorScheme)
        .onAppear(perform: syncOldScreensToTheme)
        .onChange(of: mpStyleRaw) { _ in syncOldScreensToTheme() }
    }

    /// The theme sets the light or dark look.
    private var colorScheme: ColorScheme? {
        (MPStyle(rawValue: mpStyleRaw) ?? .dark).colorScheme
    }

    /// Screens not yet rebuilt follow Settings' light or dark mode; keep it in step with the theme.
    private func syncOldScreensToTheme() {
        let mode: ColorMode = (MPStyle(rawValue: mpStyleRaw) ?? .dark).colorScheme == .light ? .light : .dark
        if settings.colorMode != mode { settings.colorMode = mode } else { settings.objectWillChange.send() }
    }

    /// The theme the theme button picks (Dark, Light, Ember, Forest).
    @AppStorage(MPStyleSetting.key) private var mpStyleRaw = MPStyle.dark.rawValue

    @ViewBuilder
    private var feed: some View {
        ListenView(feedVM: feedVM, audioPlayer: audioPlayer, relayPool: relayPool)
            .erased()
            .mpStyle(MPStyle(rawValue: mpStyleRaw) ?? .dark)
    }
}
