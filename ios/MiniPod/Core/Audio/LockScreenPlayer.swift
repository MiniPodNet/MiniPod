import MediaPlayer
import UIKit

// MARK: - LockScreenPlayer
// Binds AudioPlayer to MPNowPlayingInfoCenter and MPRemoteCommandCenter

final class LockScreenPlayer {
    private weak var audioPlayer: AudioPlayer?
    private let nowPlaying = MPNowPlayingInfoCenter.default()
    private let commandCenter = MPRemoteCommandCenter.shared()

    func bind(to player: AudioPlayer) {
        self.audioPlayer = player
        setupRemoteCommands()
    }

    // MARK: - Update Now Playing Info

    func update(
        title: String,
        artist: String,
        duration: TimeInterval,
        elapsed: TimeInterval,
        artwork: UIImage? = nil
    ) {
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: artist,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: elapsed,
            MPMediaItemPropertyPlaybackDuration: duration,
            MPNowPlayingInfoPropertyPlaybackRate: 1.0
        ]
        if let artwork = artwork {
            info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(
                boundsSize: artwork.size
            ) { _ in artwork }
        }
        nowPlaying.nowPlayingInfo = info
    }

    func updateElapsed(_ elapsed: TimeInterval) {
        var info = nowPlaying.nowPlayingInfo ?? [:]
        info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = elapsed
        nowPlaying.nowPlayingInfo = info
    }

    func setPlaybackState(_ state: AudioPlayer.PlaybackState) {
        switch state {
        case .playing:
            nowPlaying.nowPlayingInfo?[MPNowPlayingInfoPropertyPlaybackRate] = 1.0
        case .paused, .idle:
            nowPlaying.nowPlayingInfo?[MPNowPlayingInfoPropertyPlaybackRate] = 0.0
        default:
            break
        }
    }

    // MARK: - Remote Commands

    private func setupRemoteCommands() {
        commandCenter.playCommand.addTarget { [weak self] _ in
            self?.audioPlayer?.play()
            return .success
        }
        commandCenter.pauseCommand.addTarget { [weak self] _ in
            self?.audioPlayer?.pause()
            return .success
        }
        commandCenter.togglePlayPauseCommand.addTarget { [weak self] _ in
            self?.audioPlayer?.togglePlayPause()
            return .success
        }
        commandCenter.nextTrackCommand.addTarget { [weak self] _ in
            self?.audioPlayer?.onNextCommand?()
            return .success
        }
        commandCenter.previousTrackCommand.addTarget { [weak self] _ in
            self?.audioPlayer?.onPreviousCommand?()
            return .success
        }
    }
}
