import SwiftUI

// MARK: - Expanded clip
// Expanded card: the clip fills the screen. Collapse and the audience at
// the top, a big waveform to scrub, then the title, description and hashtags with the actions
// in a rail on the right, and at the bottom who posted it, a large play button and a voice
// reply button. The bottom bar is hidden while it's open.

struct MPExpandedView: View {
    @Environment(\.mpPalette) private var palette
    let post: AudioPost
    let isCurrent: Bool
    @ObservedObject var audioPlayer: AudioPlayer
    let actions: [MPAction]
    let onCollapse: () -> Void
    let onPlay: () -> Void
    let onSeek: (Double) -> Void
    let onProfile: () -> Void
    let onReply: () -> Void
    let onNext: (() -> Void)?
    let onTag: (String) -> Void

    private var isPlaying: Bool { isCurrent && audioPlayer.state == .playing }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                MPCircleButton(systemImage: "chevron.down", accessibilityLabel: "Collapse", size: 46, action: onCollapse)
                Spacer()
                MPAudienceLabel(audience: post.audience)
            }
            .frame(minHeight: 56)

            MPWaveform(seed: ListenCard.seed(post.id), progress: isCurrent ? audioPlayer.progress : 0,
                       barWidth: 2.4, spacing: 3, allowsDragToSeek: true, onSeek: onSeek)
                .frame(height: 190)
                .padding(.vertical, 8)

            HStack(alignment: .bottom, spacing: 8) {
                ScrollView(showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 10) {
                        Text(post.title.isEmpty ? "Voice note" : post.title)
                            .font(.system(size: 26, weight: .semibold))
                            .foregroundColor(palette.text)
                            .fixedSize(horizontal: false, vertical: true)
                            .accessibilityAddTraits(.isHeader)
                        if !description.isEmpty {
                            Text(description)
                                .font(.system(size: 16))
                                .lineSpacing(3)
                                .foregroundColor(palette.secondaryText)
                        }
                        if !post.tags.isEmpty {
                            MPFlowLayout(spacing: 6) {
                                ForEach(post.tags.prefix(8), id: \.self) { tag in
                                    Button { onTag(tag) } label: {
                                        Text("#" + tag)
                                            .font(.system(size: 14, weight: .semibold))
                                            .foregroundColor(palette.text)
                                            .padding(.horizontal, 12)
                                            .frame(minHeight: 36)
                                            .background(Capsule().fill(palette.glassFill))
                                            .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }

                // Actions in a rail on the right, as in the design.
                VStack(spacing: 2) {
                    ForEach(actions) { action in
                        Button(action: action.action) {
                            VStack(spacing: 2) {
                                Image(systemName: action.isActive ? (action.activeSystemImage ?? action.systemImage) : action.systemImage)
                                    .font(.system(size: 21))
                                if let count = action.count, count > 0 {
                                    Text(count.formatted(.number.notation(.compactName))).font(.system(size: 13)).monospacedDigit()
                                }
                            }
                            .foregroundColor(action.isActive ? palette.accent : palette.icon)
                            .frame(width: 56, height: 56)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(action.accessibilityLabel)
                        .accessibilityAddTraits(action.isActive ? .isSelected : [])
                    }
                }
            }
            .frame(maxHeight: .infinity, alignment: .top)

            HStack(spacing: 12) {
                Button(action: onProfile) {
                    MPAvatar(name: post.username, imageURL: post.avatarUrl.flatMap(URL.init(string:)))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("\(post.username)'s profile")
                VStack(alignment: .leading, spacing: 2) {
                    Text(post.username).font(.system(size: 17, weight: .semibold)).foregroundColor(palette.text).lineLimit(1)
                    Text(timeText).font(MPFont.meta).monospacedDigit().foregroundColor(palette.secondaryText)
                }
                Spacer(minLength: 8)
                Button(action: onPlay) {
                    Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: 26))
                        .foregroundColor(palette.onAccent)
                        .frame(width: 62, height: 62)
                        .background(Circle().fill(palette.accent))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(isPlaying ? "Pause" : "Play")
                if let onNext {
                    Button { Haptics.trigger(.light); onNext() } label: {
                        Image(systemName: "forward.end.fill")
                            .font(.system(size: 20))
                            .foregroundColor(palette.text)
                            .frame(width: 50, height: 50)
                            .mpGlass(in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Next clip")
                }
                Button(action: onReply) {
                    Image(systemName: "mic")
                        .font(.system(size: 24, weight: .medium))
                        .foregroundColor(palette.text)
                        .frame(width: 62, height: 62)
                        .mpGlass(in: Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Reply with your voice")
            }
            .padding(.top, 14)
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 22)
        .background(palette.background.ignoresSafeArea())
    }

    /// The description without the hashtags already shown as chips below it.
    private var description: String {
        guard !post.tags.isEmpty else { return post.description }
        return post.description
            .replacingOccurrences(of: #"(^|\s)#[\p{L}\p{N}_]+"#, with: "", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var timeText: String {
        let length = post.duration > 0 ? post.duration : (isCurrent ? Int(audioPlayer.duration) : 0)
        let age = post.relativeTimestamp
        guard length > 0 else { return age }
        let clock = { (s: Int) in "\(s / 60):" + String(format: "%02d", s % 60) }
        if isCurrent, audioPlayer.duration > 0 { return clock(Int(audioPlayer.currentTime)) + " / " + clock(length) }
        return clock(length) + " · " + age
    }
}
