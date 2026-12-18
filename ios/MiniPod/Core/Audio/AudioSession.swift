import AVFoundation
#if canImport(UIKit)
import AVFAudio
#endif

final class AudioSession {
    static let shared = AudioSession()
    private init() {}

    /// Hands-free has the microphone open while clips play, so playing a clip must not close it.
    var listensWhilePlaying = false
    /// Recording needs the microphone for itself: hands-free lets go of it, and gets it back after.
    var onMicTaken: (() -> Void)?
    var onMicFree: (() -> Void)?
    private var micTaken = false

    /// At launch: says what kind of audio this app plays, without taking over the phone's audio.
    /// Activating here would stop the listener's music just because MiniPod was opened; the
    /// player activates the session itself when something starts.
    func configure() throws {
        #if canImport(UIKit) && !targetEnvironment(simulator)
        try AVAudioSession.sharedInstance().setCategory(.playback, mode: .default)
        #endif
    }

    /// Another app (music, a podcast, a map) is playing right now.
    var isOtherAudioPlaying: Bool {
        #if canImport(UIKit) && !targetEnvironment(simulator)
        return AVAudioSession.sharedInstance().isOtherAudioPlaying
        #else
        return false
        #endif
    }

    func activateForPlayback() throws {
        #if canImport(UIKit) && !targetEnvironment(simulator)
        let session = AVAudioSession.sharedInstance()
        if listensWhilePlaying { try session.setActive(true); return }
        // .playback routes to Bluetooth and AirPlay on its own. Apple only allows those
        // options with .playAndRecord, so passing them here can fail with error -50.
        try session.setCategory(.playback, mode: .default)
        try session.setActive(true)
        #endif
        if micTaken {
            micTaken = false
            onMicFree?()
        }
    }

    /// Clips keep playing while the phone's microphone listens for "Hey MiniPod". Headphones stay in
    /// music quality, because the phone's own microphone is used and not theirs.
    func activateForHandsFree() throws {
        #if canImport(UIKit)
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker, .allowBluetoothA2DP])
        try session.setActive(true)
        #endif
    }

    /// The clip comes out of the phone itself, where its own microphone hears it.
    var playsThroughSpeaker: Bool {
        #if canImport(UIKit)
        return AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .builtInSpeaker }
        #else
        return true
        #endif
    }

    func activateForRecording() throws {
        micTaken = true
        onMicTaken?()
        #if canImport(UIKit)
        let session = AVAudioSession.sharedInstance()
        // Deactivate before changing category to avoid -50 (paramErr) when
        // switching from .playback to .playAndRecord while the session is active.
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        // Xcode 26 renamed .allowBluetooth to .allowBluetoothHFP; older toolchains
        // (e.g. CI's Xcode 16.4 / Swift 6.1) only know the old name.
        #if compiler(>=6.2)
        let bluetoothOption: AVAudioSession.CategoryOptions = .allowBluetoothHFP
        #else
        let bluetoothOption: AVAudioSession.CategoryOptions = .allowBluetooth
        #endif
        try session.setCategory(
            .playAndRecord,
            mode: .default,
            options: [.defaultToSpeaker, bluetoothOption]
        )
        try session.setActive(true)
        #endif
    }
}
