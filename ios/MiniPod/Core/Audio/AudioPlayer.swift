import AVFoundation
import Combine
import Foundation
import os

// MARK: - AudioPlayer

final class AudioPlayer: ObservableObject {
    private let log = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "net.minipod.ios",
        category: "AudioPlayer"
    )

    enum PlaybackState: Equatable {
        case idle
        case loading
        case playing
        case paused
        case failed(String)
    }

    // MARK: Published

    @Published private(set) var state: PlaybackState = .idle
    @Published private(set) var progress: Double = 0       // 0.0 – 1.0
    @Published private(set) var currentTime: TimeInterval = 0
    @Published private(set) var duration: TimeInterval = 0
    @Published private(set) var currentURL: URL?
    @Published private(set) var isMuted: Bool = false
    @Published private(set) var playbackRate: Double = 1.0
    @Published private(set) var volume: Float = 1.0

    /// True while the loaded audio belongs to the feed, rather than a search result or draft
    /// preview that shares this player. The feed only reacts to its own clips ending or failing.
    private(set) var isFeedPlayback = false

    // MARK: Callbacks (used by LockScreenPlayer)

    var onNextCommand: (() -> Void)?
    var onPreviousCommand: (() -> Void)?
    var onPlaybackEnd: (() -> Void)?

    // MARK: Private

    private var player: AVPlayer?
    private var playerItem: AVPlayerItem?
    private var timeObserver: Any?
    private var statusObservation: NSKeyValueObservation?
    private var rateObservation: NSKeyValueObservation?
    private var endObserver: NSObjectProtocol?
    private var failedToEndObserver: NSObjectProtocol?
    private var interruptionObserver: NSObjectProtocol?
    private var routeChangeObserver: NSObjectProtocol?
    private var wasPlayingBeforeInterruption = false
    private var loadTimeoutWorkItem: DispatchWorkItem?

    // Ordered mirror URLs for the current post. On a load failure we fail over to the next
    // one before reporting failure (which would skip the post in the feed).
    private var candidateURLs: [URL] = []
    private var candidateIndex = 0
    /// True while the feed is still looking up mirror URLs for the current clip. A failure in
    /// that window waits for them instead of skipping a clip a mirror could still play.
    private var awaitingFallbacks = false
    private var pendingFailure: String?

    // The next clip, loaded on a silent second player so it can start at once (see `preload`).
    private var preloadPlayer: AVPlayer?
    private var preloadedItem: AVPlayerItem?
    private var preloadedURL: URL?
    private var preloadObservation: NSKeyValueObservation?
    /// Called when a preloaded clip turns out to be a video with no sound.
    var onPreloadSilent: ((URL) -> Void)?

    // MARK: - Init

    init() {
        Self.everyPlayer.append(WeakPlayer(self))
        setupInterruptionHandling()
        setupRouteChangeHandling()
    }

    deinit {
        removeObservers()
        if let obs = interruptionObserver {
            NotificationCenter.default.removeObserver(obs)
        }
        if let obs = routeChangeObserver {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    // MARK: - Load & Play

    func prepareForLoad() {
        ensurePlaybackAudioSession()
        removeObservers()
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        currentURL = nil
        state = .loading
        progress = 0
        currentTime = 0
        duration = 0
    }

    /// Load a post that may be reachable via several mirror URLs. The first is tried
    /// immediately; on failure the player fails over to the next before reporting failure.
    func load(urls: [URL], autoplay: Bool = true, isFeedPlayback: Bool = false, fallbacksComing: Bool = false) {
        self.isFeedPlayback = isFeedPlayback
        candidateURLs = urls
        candidateIndex = 0
        awaitingFallbacks = fallbacksComing
        pendingFailure = nil
        guard let first = urls.first else {
            markFailed("No audio URL")
            return
        }
        loadSingle(url: first, autoplay: autoplay)
    }

    func load(url: URL, autoplay: Bool = true) {
        load(urls: [url], autoplay: autoplay)
    }

    /// Mirror URLs for the clip already playing, found after it started. If the clip failed
    /// while they were being looked up, failover continues with them now.
    func addFallbacks(_ urls: [URL], for primary: URL) {
        guard candidateURLs.first == primary else { return }
        for url in urls where !candidateURLs.contains(url) { candidateURLs.append(url) }
        awaitingFallbacks = false
        if let message = pendingFailure {
            pendingFailure = nil
            failoverOrFail(message)
        }
    }

    // MARK: - Preload

    /// Loads the next clip on a muted second player so its first seconds are buffered. When the
    /// feed then loads that URL, the ready item is moved over and playback starts almost at once.
    func preload(url: URL) {
        guard url != currentURL, url != preloadedURL else { return }
        cancelPreload()
        let item = AVPlayerItem(url: url)
        item.preferredForwardBufferDuration = 10
        let player = preloadPlayer ?? AVPlayer()
        player.isMuted = true
        player.automaticallyWaitsToMinimizeStalling = true
        player.replaceCurrentItem(with: item)
        preloadPlayer = player
        preloadedItem = item
        preloadedURL = url
        preloadObservation = item.observe(\.status, options: [.new]) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard let self, item === self.preloadedItem, item.status == .readyToPlay else { return }
                if Self.isSilentVideo(item) {
                    self.cancelPreload()
                    self.onPreloadSilent?(url)
                }
            }
        }
    }

    func cancelPreload() {
        preloadObservation?.invalidate()
        preloadObservation = nil
        preloadPlayer?.replaceCurrentItem(with: nil)
        preloadedItem = nil
        preloadedURL = nil
    }

    /// If this URL is the preloaded one, the preload player (item already buffered) becomes the
    /// main player and the old one becomes the spare. An item can't move between players, so
    /// the players swap instead. Returns the ready item, or nil.
    private func takePreloaded(for url: URL) -> AVPlayerItem? {
        guard url == preloadedURL, let item = preloadedItem, item.status != .failed,
              let ready = preloadPlayer else {
            if preloadedURL == url { cancelPreload() }
            return nil
        }
        preloadObservation?.invalidate()
        preloadObservation = nil
        let old = player
        old?.pause()
        old?.replaceCurrentItem(with: nil)
        player = ready
        preloadPlayer = old
        preloadedItem = nil
        preloadedURL = nil
        return item
    }

    /// Whether the clip now loading starts once it's ready. Pausing while it loads turns this off.
    private var playsWhenReady = false

    private func loadSingle(url: URL, autoplay: Bool = true) {
        playsWhenReady = autoplay
        if autoplay { Self.pauseOthers(except: self) }
        ensurePlaybackAudioSession()
        removeObservers()
        currentURL = url
        state = .loading
        progress = 0
        currentTime = 0
        duration = 0

        let preloaded = takePreloaded(for: url)
        let item = preloaded ?? AVPlayerItem(url: url)
        playerItem = item

        if preloaded == nil {
            if let player {
                player.replaceCurrentItem(with: item)
            } else {
                player = AVPlayer(playerItem: item)
            }
        }
        player?.actionAtItemEnd = .pause
        player?.automaticallyWaitsToMinimizeStalling = true
        // A video's sound keeps playing with the screen locked.
        player?.audiovisualBackgroundPlaybackPolicy = .continuesIfPossible
        player?.isMuted = isMuted
        player?.volume = volume
        scheduleLoadTimeout(for: url)

        // Status observer
        // `.initial` too: a preloaded item may already be ready, and then `.new` never fires.
        statusObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
            DispatchQueue.main.async {
                // A callback already queued for an earlier clip must not affect this one.
                guard let self, item === self.playerItem else { return }
                switch item.status {
                case .readyToPlay:
                    self.loadTimeoutWorkItem?.cancel()
                    if Self.isSilentVideo(item) {
                        // Every mirror holds the same file, so there's nothing else to try.
                        self.markFailed(Self.silentVideoMessage)
                        return
                    }
                    let dur = item.duration.seconds
                    if dur.isFinite && dur > 0 { self.duration = dur }
                    if self.playsWhenReady { self.play() }
                case .failed:
                    self.failoverOrFail(item.error?.localizedDescription ?? "Playback error")
                default: break
                }
            }
        }

        // Rate observer (playing vs paused)
        rateObservation = player?.observe(\.rate, options: [.new]) { [weak self] player, _ in
            DispatchQueue.main.async {
                if player.rate > 0 {
                    if let self { Self.pauseOthers(except: self) }
                    self?.state = .playing
                } else if self?.state == .playing {
                    self?.state = .paused
                }
            }
        }

        // Time observer every 1s — 0.25s was 4× per second on main thread unnecessarily.
        // The scrubber throttles its own updates; 1s is plenty for progress/lock-screen.
        let interval = CMTime(seconds: 1.0, preferredTimescale: CMTimeScale(NSEC_PER_SEC))
        timeObserver = player?.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            guard let self = self else { return }
            let current = time.seconds
            let dur = self.duration
            if current.isFinite { self.currentTime = current }
            if dur > 0 && current.isFinite { self.progress = min(1.0, current / dur) }
        }

        // End of playback
        endObserver = NotificationCenter.default.addObserver(
            forName: AVPlayerItem.didPlayToEndTimeNotification,
            object: item,
            queue: .main
        ) { [weak self] _ in
            self?.state = .paused
            self?.progress = 1.0
            self?.onPlaybackEnd?()
        }

        // A connection lost mid-clip fails here rather than through `status`. Without this,
        // the clip never reports ending and auto-advance stops.
        failedToEndObserver = NotificationCenter.default.addObserver(
            forName: AVPlayerItem.failedToPlayToEndTimeNotification,
            object: item,
            queue: .main
        ) { [weak self] _ in
            self?.failoverOrFail("Playback interrupted")
        }
    }

    // MARK: - Controls

    func play() {
        playsWhenReady = true
        ensurePlaybackAudioSession()
        guard player?.currentItem != nil else {
            markFailed("No audio loaded")
            return
        }
        // Replaying a finished clip: AVPlayer sits at the end of the item and play() alone
        // does nothing — rewind first so play-after-finish actually restarts.
        if duration > 0, currentTime >= duration - 0.05 {
            player?.seek(to: .zero, toleranceBefore: .zero, toleranceAfter: .zero)
            currentTime = 0
            progress = 0
        }
        Self.pauseOthers(except: self)
        player?.play()
        player?.rate = Float(playbackRate)
        // While loading, stay in .loading: the load timeout must keep running even if a
        // headphone or lock screen control asks to play.
        if state != .loading { state = .playing }
    }

    func pause() {
        playsWhenReady = false
        player?.pause()
        state = .paused
    }

    func togglePlayPause() {
        switch state {
        case .playing: pause()
        case .paused, .idle: play()
        case .failed:
            // Retry every mirror on user tap, not just the last one that failed.
            if !candidateURLs.isEmpty {
                load(urls: candidateURLs, autoplay: true, isFeedPlayback: isFeedPlayback)
            }
        case .loading: break
        }
    }

    /// Restart the current clip from the beginning (swipe-back with no previous card).
    func restartCurrent() {
        player?.seek(to: .zero, toleranceBefore: .zero, toleranceAfter: .zero)
        currentTime = 0
        progress = 0
        play()
    }

    func seek(to fraction: Double) {
        guard duration > 0 else { return }
        let seconds = fraction * duration
        let time = CMTime(seconds: seconds, preferredTimescale: CMTimeScale(NSEC_PER_SEC))
        player?.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero)
    }

    func setMuted(_ muted: Bool) {
        player?.isMuted = muted
        isMuted = muted
    }

    func setVolume(_ nextVolume: Float) {
        let clamped = max(0, min(1, nextVolume))
        volume = clamped
        player?.volume = clamped
        if clamped == 0 {
            setMuted(true)
        } else {
            setMuted(false)
        }
    }

    func cyclePlaybackRate() {
        let rates: [Double] = [1.0, 1.25, 1.5, 2.0]
        let currentIndex = rates.firstIndex { abs($0 - playbackRate) < 0.01 } ?? 0
        let next = rates[(currentIndex + 1) % rates.count]
        playbackRate = next
        if state == .playing {
            player?.rate = Float(next)
        }
    }

    func stop() {
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        removeObservers()
        playerItem = nil
        currentURL = nil
        isFeedPlayback = false
        state = .idle
        progress = 0
        currentTime = 0
    }

    /// Try the next mirror URL for the current post; only report failure (which skips the
    /// post in the feed) once every candidate has been exhausted.
    private func failoverOrFail(_ message: String) {
        let next = candidateIndex + 1
        guard next < candidateURLs.count else {
            if awaitingFallbacks {
                // Mirrors are still being looked up; try them when they arrive.
                pendingFailure = message
                return
            }
            markFailed(message)
            return
        }
        candidateIndex = next
        loadSingle(url: candidateURLs[next], autoplay: playsWhenReady)
    }

    static let silentVideoMessage = "This video has no sound"

    /// A file with a picture track and no sound track.
    private static func isSilentVideo(_ item: AVPlayerItem) -> Bool {
        let types = item.tracks.compactMap { $0.assetTrack?.mediaType }
        return types.contains(.video) && !types.contains(.audio)
    }

    func markFailed(_ message: String) {
        loadTimeoutWorkItem?.cancel()
        log.error("Playback failed: \(message, privacy: .public)")
        state = .failed(message)
    }

    // MARK: - One sound at a time

    // Every player in the app (the feed's and the small ones on profiles, replies and chats).
    // Starting one pauses the rest, so two clips never play over each other.
    private final class WeakPlayer {
        weak var value: AudioPlayer?
        init(_ value: AudioPlayer) { self.value = value }
    }
    private static var everyPlayer: [WeakPlayer] = []

    /// Pauses every player except `keep` (nil pauses them all).
    static func pauseOthers(except keep: AudioPlayer?) {
        everyPlayer.removeAll { $0.value == nil }
        for other in everyPlayer.compactMap(\.value) where other !== keep {
            if other.state == .playing || other.state == .loading { other.pause() }
        }
    }

    /// True while a player other than `me` is playing or loading a clip.
    static func othersActive(_ me: AudioPlayer) -> Bool {
        everyPlayer.contains { p in
            guard let other = p.value, other !== me else { return false }
            return other.state == .playing || other.state == .loading
        }
    }

    // MARK: - Private

    private func removeObservers() {
        loadTimeoutWorkItem?.cancel()
        loadTimeoutWorkItem = nil
        if let observer = timeObserver {
            player?.removeTimeObserver(observer)
            timeObserver = nil
        }
        statusObservation?.invalidate()
        rateObservation?.invalidate()
        if let obs = endObserver {
            NotificationCenter.default.removeObserver(obs)
            endObserver = nil
        }
        if let obs = failedToEndObserver {
            NotificationCenter.default.removeObserver(obs)
            failedToEndObserver = nil
        }
    }

    private func ensurePlaybackAudioSession() {
        // Error -50 (paramErr) can occur transiently during app state transitions;
        // AVFoundation still plays successfully in most cases so we only debug-log it.
        do {
            try AudioSession.shared.activateForPlayback()
        } catch {
            log.debug("AudioSession activation skipped: \(error.localizedDescription, privacy: .public)")
        }
    }

    // 20s, not 8s: a streaming player only needs to reach `.readyToPlay` (which cancels
    // this timer), but slow first-byte over cellular can take a while. Too short a timeout
    // marks good audio as failed and skips it.
    private func scheduleLoadTimeout(for url: URL, seconds: TimeInterval = 20) {
        loadTimeoutWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            guard self.state == .loading else { return }
            guard self.currentURL == url else { return }
            self.failoverOrFail("Playback timed out")
        }
        loadTimeoutWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    private func setupInterruptionHandling() {
        interruptionObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] notification in
            guard let self,
                  let info = notification.userInfo,
                  let typeValue = info[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: typeValue) else { return }

            switch type {
            case .began:
                // System pauses AVPlayer automatically; record whether we were playing
                self.wasPlayingBeforeInterruption = (self.state == .playing)

            case .ended:
                guard self.wasPlayingBeforeInterruption else { break }
                self.wasPlayingBeforeInterruption = false
                if let optionsValue = info[AVAudioSessionInterruptionOptionKey] as? UInt {
                    let options = AVAudioSession.InterruptionOptions(rawValue: optionsValue)
                    if options.contains(.shouldResume) {
                        try? AVAudioSession.sharedInstance().setActive(true)
                        self.play()
                    }
                }

            @unknown default:
                break
            }
        }
    }

    // Pause when output route changes (e.g. headphones removed), mirroring system Music app.
    private func setupRouteChangeHandling() {
        routeChangeObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] notification in
            guard let self,
                  let info = notification.userInfo,
                  let reasonValue = info[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: reasonValue) else { return }
            if reason == .oldDeviceUnavailable, self.state == .playing {
                self.pause()
            }
        }
    }
}
