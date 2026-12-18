import SwiftUI

// MARK: - Voice replies
// The replies button opens a short thread inside
// the card (up to three replies, "View all", "Reply with your voice"). The full list and the
// reply recorder ("Your voice reply") open as sheets. Replies are kind 31338 events, loaded and
// posted the same way as the current voice comments.

/// Loads the voice replies to one clip, showing the last copy kept on this device first.
@MainActor
final class MPRepliesLoader: ObservableObject {
    @Published private var all: [VoiceComment] = []
    /// Replies from blocked people are kept out, also right after blocking someone.
    var replies: [VoiceComment] { all.filter { !BlockList.current.contains($0.pubkey) } }
    @Published private(set) var isLoading = false
    /// Likes (NIP-25 reactions) per reply, and which ones this account has liked.
    @Published private(set) var likeCounts: [String: Int] = [:]
    @Published private(set) var likedByMe: Set<String> = []

    let post: AudioPost
    private let relayPool: RelayPool

    init(post: AudioPost, relayPool: RelayPool) {
        self.post = post
        self.relayPool = relayPool
    }

    func load() async {
        let cached = Self.readCache(postId: post.id).filter { !MPDeletedClips.contains($0.id) }
        if all.isEmpty { all = cached }
        isLoading = all.isEmpty

        let filter = NostrFilter(kinds: [NostrKind.voiceComment], limit: 200, e: [post.id])
        let events = await relayPool.query(filters: [filter], timeout: 6.0, eoseQuorum: 0.8)
        var seen = Set<String>()
        let unique = events.filter { seen.insert($0.id).inserted && !MPDeletedClips.contains($0.id) }
        guard !unique.isEmpty else { isLoading = false; return }

        let profiles = await ProfileService(relayPool: relayPool).fetchProfiles(pubkeys: Array(Set(unique.map(\.pubkey))))
        let byPubkey = Dictionary(profiles.map { ($0.id, $0) }, uniquingKeysWith: { _, last in last })
        let feedService = FeedService(relayPool: relayPool)
        let loaded: [VoiceComment] = unique.compactMap { event in
            guard let audio = feedService.makeAudioPost(from: event) else { return nil }
            let profile = byPubkey[event.pubkey]
            return VoiceComment(id: event.id, postId: post.id, pubkey: event.pubkey,
                                username: profile?.displayUsername ?? NostrName.shortNpub(event.pubkey),
                                avatarUrl: profile?.avatarUrl, avatarPattern: String(event.pubkey.prefix(6)),
                                audioUrl: audio.audioUrl, duration: audio.duration, timestamp: event.created_at,
                                waveformData: audio.waveformData)
        }.sorted { $0.timestamp > $1.timestamp }
        all = loaded
        Self.writeCache(loaded, postId: post.id)
        isLoading = false
        await loadLikes()
    }

    private func loadLikes() async {
        let ids = replies.map(\.id)
        guard !ids.isEmpty else { return }
        let filter = NostrFilter(kinds: [NostrKind.reaction], limit: 500, e: ids)
        let reactions = await relayPool.query(filters: [filter], timeout: 4.0, eoseQuorum: 0.8)
        let me = myPubkey
        var counts: [String: Int] = [:]
        var mine: Set<String> = []
        var seen = Set<String>()
        for event in reactions where event.content != "-" && seen.insert(event.pubkey + (event.tags.last { $0.first == "e" }?[safe: 1] ?? "")).inserted {
            // The reaction's target is its last e tag (NIP-25).
            guard let target = event.tags.last(where: { $0.first == "e" })?[safe: 1], ids.contains(target) else { continue }
            counts[target, default: 0] += 1
            if event.pubkey == me { mine.insert(target) }
        }
        likeCounts = counts
        likedByMe = mine
    }

    var myPubkey = ""

    /// Likes a reply. Like the feed, a like can't be taken back from relays, so a second tap only
    /// clears it on this screen.
    func toggleLike(_ reply: VoiceComment, keyManager: KeyManager) {
        if likedByMe.contains(reply.id) {
            likedByMe.remove(reply.id)
            likeCounts[reply.id] = max(0, (likeCounts[reply.id] ?? 1) - 1)
            return
        }
        likedByMe.insert(reply.id)
        likeCounts[reply.id, default: 0] += 1
        guard let signer = try? keyManager.makeSigner() else { return }
        let pool = relayPool
        Task {
            if let event = try? await NIP25.makeReaction(to: reply.id, authorPubkey: reply.pubkey, signer: signer) {
                pool.publish(event: event)
            }
        }
    }

    /// Deletes one of your own replies: a NIP-09 deletion to the relays, and gone from this
    /// device at once. Returns whether a relay confirmed it.
    func delete(_ reply: VoiceComment, keyManager: KeyManager) async -> Bool? {
        guard reply.pubkey == myPubkey, let signer = try? keyManager.makeSigner(),
              let event = try? await NIP09.makeDeletion(of: [(reply.id, NostrKind.voiceComment)], signer: signer)
        else { return nil }
        let confirmed = await relayPool.publishConfirmed(event: event)
        MPDeletedClips.add(reply.id)
        all.removeAll { $0.id == reply.id }
        Self.writeCache(all, postId: post.id)
        return confirmed
    }

    /// Adds a reply the listener just sent, before relays return it.
    func insert(_ reply: VoiceComment) {
        guard !all.contains(where: { $0.id == reply.id }) else { return }
        all.insert(reply, at: 0)
    }

    // Same cache key as the current voice comments, so both screens share it.
    private struct Cached: Codable {
        let id, pubkey, username, avatarPattern, audioUrl: String
        let duration, timestamp: Int
        let waveformData: [Double]
    }

    private static func key(_ postId: String) -> String { "minipod.voicecomments.\(postId)" }

    private static func readCache(postId: String) -> [VoiceComment] {
        guard let data = UserDefaults.standard.data(forKey: key(postId)),
              let entries = try? JSONDecoder().decode([Cached].self, from: data) else { return [] }
        return entries.map {
            VoiceComment(id: $0.id, postId: postId, pubkey: $0.pubkey, username: $0.username, avatarUrl: nil,
                         avatarPattern: $0.avatarPattern, audioUrl: $0.audioUrl, duration: $0.duration,
                         timestamp: $0.timestamp, waveformData: $0.waveformData)
        }
    }

    private static func writeCache(_ replies: [VoiceComment], postId: String) {
        let entries = replies.map {
            Cached(id: $0.id, pubkey: $0.pubkey, username: $0.username, avatarPattern: $0.avatarPattern,
                   audioUrl: $0.audioUrl, duration: $0.duration, timestamp: $0.timestamp, waveformData: $0.waveformData)
        }
        if let data = try? JSONEncoder().encode(entries) { UserDefaults.standard.set(data, forKey: key(postId)) }
    }
}

// MARK: - One reply row

struct MPReplyRow: View {
    @Environment(\.mpPalette) private var palette
    let reply: VoiceComment
    let isPlaying: Bool
    let progress: Double
    var compact = true
    var likes = 0
    var liked = false
    var onLike: (() -> Void)?
    /// Set only for your own replies, in the full list.
    var onDelete: (() -> Void)? = nil
    let onPlay: () -> Void

    var body: some View {
        HStack(spacing: 9) {
            MPAvatar(name: reply.username, imageURL: reply.avatarUrl.flatMap(URL.init(string:)), size: compact ? 26 : 36)
            VStack(alignment: .leading, spacing: 2) {
                (Text(reply.username).fontWeight(.medium) + Text(" · " + reply.relativeTimestamp).foregroundColor(palette.secondaryText))
                    .font(.system(size: 13.5))
                    .foregroundColor(palette.text)
                    .lineLimit(1)
                HStack(spacing: 7) {
                    Button(action: onPlay) {
                        Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                            .font(.system(size: 13))
                            .foregroundColor(palette.text)
                            .frame(width: 34, height: 34)
                            .contentShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .padding(.leading, -8)
                    .accessibilityLabel("\(isPlaying ? "Pause" : "Play") \(reply.username)'s reply")
                    MPWaveform(seed: ListenCard.seed(reply.id), progress: isPlaying ? progress : 0, barWidth: 1.5, spacing: 2.5)
                        .frame(height: 20)
                        .accessibilityHidden(true)
                    if reply.duration > 0 {
                        Text("\(reply.duration / 60):" + String(format: "%02d", reply.duration % 60))
                            .font(.system(size: 12.5)).monospacedDigit().foregroundColor(palette.secondaryText)
                    }
                }
            }
            if let onLike {
                Button(action: onLike) {
                    HStack(spacing: 4) {
                        Image(systemName: liked ? "heart.fill" : "heart").font(.system(size: 16))
                            .foregroundColor(liked ? palette.accent : palette.icon)
                        if likes > 0 {
                            Text("\(likes)").font(.system(size: 13)).monospacedDigit().foregroundColor(palette.secondaryText)
                        }
                    }
                    .frame(minWidth: 44, minHeight: 40)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Like reply, \(likes)")
                .accessibilityAddTraits(liked ? .isSelected : [])
            }
            if let onDelete {
                Button(action: onDelete) {
                    Image(systemName: "trash").font(.system(size: 15)).foregroundColor(palette.secondaryText)
                        .frame(width: 40, height: 40).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Delete your reply")
            }
        }
        .frame(minHeight: 46)
    }
}

// MARK: - Thread inside a card

/// Up to three replies under a card, with "View all" and "Reply with your voice".
struct MPReplyThread: View {
    @Environment(\.mpPalette) private var palette
    @ObservedObject var loader: MPRepliesLoader
    @ObservedObject var player: AudioPlayer
    @Binding var playingId: String?
    var onLike: ((VoiceComment) -> Void)?
    let onViewAll: () -> Void
    let onReply: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            if loader.isLoading && loader.replies.isEmpty {
                ProgressView().tint(palette.secondaryText).frame(minHeight: 40)
            } else if loader.replies.isEmpty {
                Text("No replies yet. Be the first.")
                    .font(.system(size: 13.5)).foregroundColor(palette.secondaryText).frame(minHeight: 34)
            }
            ForEach(loader.replies.prefix(3)) { reply in
                MPReplyRow(reply: reply, isPlaying: playingId == reply.id && player.state == .playing,
                           progress: player.progress, likes: loader.likeCounts[reply.id] ?? 0,
                           liked: loader.likedByMe.contains(reply.id),
                           onLike: onLike.map { like in { like(reply) } }) { toggle(reply) }
            }
            if loader.replies.count > 3 {
                Button("View all \(loader.replies.count) replies", action: onViewAll)
                    .font(.system(size: 13.5))
                    .foregroundColor(palette.secondaryText)
                    .frame(minHeight: 34)
            }
            Button(action: onReply) {
                Label("Reply with your voice", systemImage: "mic")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundColor(palette.text)
                    .padding(.horizontal, 13)
                    .frame(minHeight: 38)
                    .mpGlassCapsule()
            }
            .buttonStyle(.plain)
            .padding(.top, 2)
        }
        .padding(.leading, 14)
        .overlay(alignment: .leading) { Rectangle().fill(palette.rim).frame(width: 1.5) }
        .padding(.leading, 18)
        .padding(.top, 2)
        .padding(.bottom, 8)
        .task { await loader.load() }
    }

    private func toggle(_ reply: VoiceComment) {
        if playingId == reply.id { player.togglePlayPause(); return }
        guard let url = URLSafety.publicHTTPS(reply.audioUrl) else { return }
        playingId = reply.id
        player.load(url: url, autoplay: true)
    }
}

// MARK: - All replies

struct MPRepliesSheet: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @StateObject private var loader: MPRepliesLoader
    @StateObject private var player = AudioPlayer()
    @State private var playingId: String?
    @State private var deleteReply: VoiceComment?
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var toastStore: ToastStore
    let onLike: ((MPRepliesLoader, VoiceComment) -> Void)?
    let onReply: () -> Void

    init(post: AudioPost, relayPool: RelayPool, myPubkey: String,
         onLike: ((MPRepliesLoader, VoiceComment) -> Void)? = nil, onReply: @escaping () -> Void) {
        let loader = MPRepliesLoader(post: post, relayPool: relayPool)
        loader.myPubkey = myPubkey
        _loader = StateObject(wrappedValue: loader)
        self.onLike = onLike
        self.onReply = onReply
    }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 10) {
                    Text("On: " + (loader.post.title.isEmpty ? "Voice note" : loader.post.title))
                        .font(.system(size: 15)).foregroundColor(palette.secondaryText).lineLimit(2)
                    Button { dismiss(); onReply() } label: {
                        Label("Reply with your voice", systemImage: "mic")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(palette.onAccent)
                            .frame(maxWidth: .infinity, minHeight: 50)
                            .background(Capsule().fill(palette.accent))
                    }
                    .buttonStyle(.plain)
                    if loader.isLoading && loader.replies.isEmpty {
                        ProgressView().tint(palette.text).frame(maxWidth: .infinity).padding(.top, 30)
                    } else if loader.replies.isEmpty {
                        Text("No replies yet. Be the first.")
                            .font(.system(size: 15)).foregroundColor(palette.secondaryText)
                            .frame(maxWidth: .infinity).padding(.top, 30)
                    }
                    ForEach(loader.replies) { reply in
                        MPReplyRow(reply: reply, isPlaying: playingId == reply.id && player.state == .playing,
                                   progress: player.progress, compact: false,
                                   likes: loader.likeCounts[reply.id] ?? 0, liked: loader.likedByMe.contains(reply.id),
                                   onLike: onLike.map { like in { like(loader, reply) } },
                                   onDelete: reply.pubkey == loader.myPubkey && !reply.pubkey.isEmpty ? { deleteReply = reply } : nil) { toggle(reply) }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 4)
                            .background(MPCardBackground(isPlaying: playingId == reply.id))
                    }
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(loader.replies.isEmpty ? "Voice replies"
                             : loader.replies.count == 1 ? "1 voice reply" : "\(loader.replies.count) voice replies")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }.font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                }
            }
        }
        .task { await loader.load() }
        .onDisappear { player.pause() }
        .alert("Delete your reply?", isPresented: Binding(get: { deleteReply != nil }, set: { if !$0 { deleteReply = nil } }),
               presenting: deleteReply) { reply in
            Button("Delete", role: .destructive) {
                if playingId == reply.id { player.pause(); playingId = nil }
                Task {
                    switch await loader.delete(reply, keyManager: keyManager) {
                    case .some(true): toastStore.show("Reply deleted", type: .success)
                    case .some(false): toastStore.show("Deleted here. Some relays may keep a copy", type: .info)
                    case .none: toastStore.show("Couldn't delete this reply. Try again", type: .error)
                    }
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text("MiniPod asks every relay to remove it. Most do, but some may keep a copy.")
        }
    }

    private func toggle(_ reply: VoiceComment) {
        if playingId == reply.id { player.togglePlayPause(); return }
        guard let url = URLSafety.publicHTTPS(reply.audioUrl) else { return }
        playingId = reply.id
        player.load(url: url, autoplay: true)
    }
}

// MARK: - Record a reply

/// "Your voice reply": what you're replying to, the mic, then preview and Send, then "Reply sent".
struct MPReplyRecordView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @StateObject private var vm: RecordingViewModel
    @StateObject private var preview = AudioPlayer()
    @State private var pressStart: Date?
    @State private var holding = false
    @State private var pulse = false
    let post: AudioPost
    let onSent: () -> Void

    private static let maxSeconds: TimeInterval = 120

    init(post: AudioPost, relayPool: RelayPool, keyManager: KeyManager, onSent: @escaping () -> Void) {
        self.post = post
        self.onSent = onSent
        _vm = StateObject(wrappedValue: RecordingViewModel(relayPool: relayPool, keyManager: keyManager, replyTo: post))
    }

    private var isRecording: Bool { vm.phase == .recording }
    private var hasClip: Bool { vm.recordedFileURL != nil && (vm.phase == .preview || vm.phase == .metadata) }

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                if vm.phase == .done {
                    sent
                } else {
                    replyingTo
                    Spacer(minLength: 0)
                    mic
                    Text(MPRecordView.clock(isRecording ? vm.elapsedSeconds : vm.finalDuration))
                        .font(.system(size: 30, weight: .bold)).monospacedDigit().foregroundColor(palette.text)
                    Text(hint).font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                    if let error = vm.errorMessage {
                        Text(error).font(.system(size: 14)).foregroundColor(Color(hex: 0xFF8A80)).multilineTextAlignment(.center)
                    }
                    Spacer(minLength: 0)
                    if hasClip { actions }
                }
            }
            .padding(20)
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(vm.phase == .done ? "" : "Your voice reply")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if vm.phase != .done {
                        Button("Cancel") { vm.discard(); dismiss() }.foregroundColor(palette.text)
                    }
                }
            }
        }
        .onChange(of: vm.elapsedSeconds) { s in if isRecording, s >= Self.maxSeconds { stop() } }
        .onChange(of: vm.phase) { phase in
            pulse = phase == .recording
            if phase == .done { onSent() }
        }
        .onDisappear { preview.pause() }
        .interactiveDismissDisabled(isRecording || vm.phase == .publishing)
    }

    private var replyingTo: some View {
        HStack(spacing: 10) {
            MPAvatar(name: post.username, imageURL: post.avatarUrl.flatMap(URL.init(string:)))
            VStack(alignment: .leading, spacing: 1) {
                Text("Replying to \(post.username)").font(MPFont.meta).foregroundColor(palette.secondaryText)
                Text(post.title.isEmpty ? "Voice note" : post.title)
                    .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text).lineLimit(2)
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .background(MPCardBackground())
    }

    private var mic: some View {
        ZStack {
            Circle()
                .stroke(Color(hex: 0xE5483D).opacity(isRecording ? 0.35 : 0), lineWidth: 3)
                .frame(width: 120, height: 120)
                .scaleEffect(isRecording && pulse ? 1.32 : 1)
                .opacity(isRecording && pulse ? 0 : 1)
                .animation(isRecording ? .easeOut(duration: 1.2).repeatForever(autoreverses: false) : .default, value: pulse)
            Circle()
                .fill(isRecording ? Color(hex: 0xE5483D) : palette.accent)
                .frame(width: 120, height: 120)
                .background(Circle().fill(isRecording ? Color(hex: 0xE5483D).opacity(0.2) : palette.glassSelected).padding(-10))
            Image(systemName: isRecording ? "stop.fill" : "mic")
                .font(.system(size: isRecording ? 38 : 46))
                .foregroundColor(isRecording ? .white : palette.onAccent)
        }
        .padding(10)
        .scaleEffect(holding ? 0.94 : 1)
        .animation(.spring(response: 0.25, dampingFraction: 0.7), value: holding)
        .contentShape(Circle())
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { _ in
                    guard pressStart == nil else { return }
                    pressStart = Date()
                    if isRecording { holding = false } else { start(); holding = true }
                }
                .onEnded { _ in
                    let held = Date().timeIntervalSince(pressStart ?? Date())
                    pressStart = nil
                    if holding { holding = false; if held >= 0.5 { stop() } } else if isRecording { stop() }
                }
        )
        .accessibilityElement()
        .accessibilityLabel(isRecording ? "Stop recording" : "Record your reply")
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { isRecording ? stop() : start() }
    }

    private var actions: some View {
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                Button { togglePreview() } label: {
                    Label(previewPlaying ? "Pause" : "Play preview", systemImage: previewPlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                        .frame(maxWidth: .infinity, minHeight: 50).mpGlassCapsule()
                }
                .buttonStyle(.plain)
                Button { preview.pause(); vm.discard() } label: {
                    Image(systemName: "trash").font(.system(size: 17)).foregroundColor(palette.text)
                        .frame(width: 50, height: 50).mpGlass(in: Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Discard and record again")
            }
            Button {
                preview.pause()
                Task { try? await vm.publishPost() }
            } label: {
                Group {
                    if vm.phase == .publishing {
                        HStack(spacing: 8) { ProgressView().tint(palette.onAccent); Text("Sending…") }
                    } else {
                        Text("Send reply")
                    }
                }
                .font(.system(size: 17, weight: .bold)).foregroundColor(palette.onAccent)
                .frame(maxWidth: .infinity, minHeight: 54).background(Capsule().fill(palette.accent))
            }
            .buttonStyle(.plain)
            .disabled(vm.phase == .publishing)
        }
    }

    private var sent: some View {
        VStack(spacing: 14) {
            Spacer()
            Image(systemName: "checkmark")
                .font(.system(size: 34, weight: .bold)).foregroundColor(palette.onAccent)
                .frame(width: 84, height: 84).background(Circle().fill(palette.accent))
            Text("Reply sent").font(.system(size: 26, weight: .bold)).foregroundColor(palette.text)
            Text("\(post.username) and other listeners can hear it under the clip.")
                .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            Spacer()
            Button("Back to listening") { dismiss() }
                .font(.system(size: 17, weight: .bold)).foregroundColor(palette.onAccent)
                .frame(maxWidth: .infinity, minHeight: 54).background(Capsule().fill(palette.accent))
        }
    }

    private var hint: String {
        if isRecording { return holding ? "Let go to send it to preview" : "Tap to stop · up to 2 minutes" }
        if hasClip { return "Listen back, then send. Hold the mic to record again." }
        return "Hold to talk, or tap to start"
    }

    private var previewPlaying: Bool { preview.currentURL == vm.recordedFileURL && preview.state == .playing }

    private func togglePreview() {
        guard let url = vm.recordedFileURL else { return }
        if preview.currentURL == url { preview.togglePlayPause() } else { preview.load(url: url) }
    }

    private func start() {
        preview.pause()
        if hasClip { vm.discard() }
        Haptics.trigger(.medium)
        Task { await vm.startRecording() }
    }

    private func stop() {
        guard isRecording else { return }
        Haptics.trigger(.medium)
        Task { try? await vm.stopRecording() }
    }
}
