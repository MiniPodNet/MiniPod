import SwiftUI
import AVFoundation

// MARK: - Private (design: concepts/design/private-groups1.html, screens 1–3)

// MARK: - Requests (screen 3)

/// Notes from people you don't follow. Nothing plays or downloads until tapped, and the
/// sender isn't told you heard it.
struct MPRequestsView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var store: PrivateChatStore
    let follows: Set<String>
    @ObservedObject var blockList: BlockList
    let relayPool: RelayPool
    @StateObject private var player = AudioPlayer()
    @State private var loadingId: String?
    @State private var reportTarget: MPReportTarget?
    @State private var errorText: String?

    var body: some View {
        let requests = store.requests(follows: follows, blocked: blockList.blockedPubkeys)
        let invites = store.groupInvites(follows: follows, blocked: blockList.blockedPubkeys)
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Text("These people sent you a private note but you don't follow them. Nothing plays until you tap it.")
                        .font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                        .padding(14)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(RoundedRectangle(cornerRadius: 18).fill(palette.idleButton.opacity(0.12)))
                        .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(palette.rim, lineWidth: 1))

                    section(requests.isEmpty && invites.isEmpty ? "NOTHING WAITING" : "\(requests.count + invites.count) WAITING")
                    if !requests.isEmpty || !invites.isEmpty {
                        VStack(spacing: 0) {
                            ForEach(Array(invites.enumerated()), id: \.element.id) { index, invite in
                                if index > 0 { Rectangle().fill(palette.rim).frame(height: 1) }
                                inviteRow(invite)
                            }
                            if !invites.isEmpty && !requests.isEmpty { Rectangle().fill(palette.rim).frame(height: 1) }
                            ForEach(Array(requests.enumerated()), id: \.element.id) { index, request in
                                if index > 0 { Rectangle().fill(palette.rim).frame(height: 1) }
                                requestRow(request)
                            }
                        }
                        .padding(.horizontal, 12).padding(.vertical, 4)
                        .background(MPCardBackground())
                    }
                    if let errorText {
                        Text(errorText).font(.system(size: 13.5)).foregroundColor(Color(hex: 0xFF8A80)).padding(.top, 8)
                    }

                    section("WHO CAN SEND YOU NOTES")
                    VStack(spacing: 0) {
                        choice("Everyone (strangers go to Requests)", on: !store.onlyPeopleIFollow) { store.onlyPeopleIFollow = false }
                        Rectangle().fill(palette.rim).frame(height: 1)
                        choice("Only people I follow", on: store.onlyPeopleIFollow) { store.onlyPeopleIFollow = true }
                    }
                    .padding(.horizontal, 12).padding(.vertical, 4)
                    .background(MPCardBackground())
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Requests")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { Button("Done") { dismiss() }.foregroundColor(palette.text) }
            }
        }
        .onDisappear { player.pause() }
        .sheet(item: $reportTarget) { target in
            MPReportSheet(target: target, relayPool: relayPool) {}
                .environment(\.mpPalette, palette)
        }
    }

    private func section(_ title: String) -> some View {
        Text(title).font(.system(size: 11, weight: .semibold)).tracking(1.3).foregroundColor(palette.secondaryText)
            .padding(.top, 18).padding(.bottom, 7).padding(.leading, 6)
    }

    private func choice(_ title: String, on: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(title).font(.system(size: 15.5)).foregroundColor(palette.hiText)
                Spacer()
                Image(systemName: on ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 22)).foregroundColor(on ? palette.signal : palette.rim)
            }
            .padding(.vertical, 11)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func requestRow(_ request: PrivateChatStore.Conversation) -> some View {
        let latest = request.latest
        let name = store.name(for: request.peer)
        let isThis = player.currentURL == store.localFile(for: latest.id)
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 11) {
                MPAvatar(name: name, imageURL: store.avatar(for: request.peer), size: 38)
                VStack(alignment: .leading, spacing: 1) {
                    Text(name).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    Text(latest.summary + " · " + latest.age).font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(2)
                }
                Spacer(minLength: 6)
                if latest.isVoiceNote {
                    Button { play(latest) } label: {
                        Group {
                            if loadingId == latest.id { ProgressView().scaleEffect(0.7) }
                            else { Image(systemName: isThis && player.state == .playing ? "pause.fill" : "play.fill").font(.system(size: 12)) }
                        }
                        .foregroundColor(palette.text)
                        .frame(width: 34, height: 34)
                        .background(Circle().fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
                        .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(isThis && player.state == .playing ? "Pause" : "Play \(name)'s note")
                }
            }
            HStack(spacing: 6) {
                smallButton("Accept", primary: true) { store.accept(request.peer) }
                smallButton("Block") { player.pause(); blockList.block(request.peer) }
                Menu {
                    Button("Report \(name)", role: .destructive) { reportTarget = MPReportTarget(pubkey: request.peer, name: name) }
                } label: {
                    Image(systemName: "ellipsis").font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                        .frame(width: 36, height: 32)
                        .background(RoundedRectangle(cornerRadius: 11).fill(palette.idleButton.opacity(0.25)))
                }
                .accessibilityLabel("More")
            }
            .padding(.leading, 49)
        }
        .padding(.vertical, 10)
    }

    /// Someone you don't follow added you to a group: Join or Leave.
    private func inviteRow(_ invite: PrivateChatStore.Group) -> some View {
        let creator = store.name(for: invite.creator)
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 11) {
                MPGroupFaces(store: store, members: invite.members.subtracting([store.myPubkey]).sorted(), size: 30)
                VStack(alignment: .leading, spacing: 1) {
                    Text("Group invite · \(invite.name)").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    Text("\(creator) added you · \(invite.members.count) people · \(invite.latest?.age ?? "")")
                        .font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(2)
                }
                Spacer(minLength: 6)
            }
            HStack(spacing: 6) {
                smallButton("Join", primary: true) { store.joinGroup(invite) }
                smallButton("Leave") { store.leave(invite) }
                Menu {
                    Button("Block \(creator)", role: .destructive) { blockList.block(invite.creator) }
                    Button("Report \(creator)", role: .destructive) { reportTarget = MPReportTarget(pubkey: invite.creator, name: creator) }
                } label: {
                    Image(systemName: "ellipsis").font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                        .frame(width: 36, height: 32)
                        .background(RoundedRectangle(cornerRadius: 11).fill(palette.idleButton.opacity(0.25)))
                }
                .accessibilityLabel("More")
            }
            .padding(.leading, 49)
        }
        .padding(.vertical, 10)
    }

    private func smallButton(_ title: String, primary: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).font(.system(size: 13.5, weight: .semibold))
                .foregroundColor(primary ? palette.onSignal : palette.text)
                .padding(.horizontal, 13).frame(height: 32)
                .background(RoundedRectangle(cornerRadius: 11).fill(primary ? palette.signal : palette.idleButton.opacity(0.25)))
        }
        .buttonStyle(.plain)
    }

    private func play(_ message: NIP17.Message) {
        let local = store.localFile(for: message.id)
        if player.currentURL == local { player.togglePlayPause(); return }
        loadingId = message.id
        errorText = nil
        Task {
            defer { loadingId = nil }
            do {
                let url = try await store.audioFile(for: message)
                player.load(url: url)
            } catch {
                errorText = "This note couldn't be played."
            }
        }
    }
}

// MARK: - New private note: pick a person

struct MPNewPrivateNoteView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var store: PrivateChatStore
    let follows: Set<String>
    let blocked: Set<String>
    let onPick: (String) -> Void
    @State private var query = ""
    @State private var others: [String] = []

    private var people: [String] {
        let all = follows.subtracting(blocked).subtracting([store.myPubkey])
        let named = all.sorted { store.name(for: $0).lowercased() < store.name(for: $1).lowercased() }
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        guard !q.isEmpty else { return named }
        return named.filter { store.name(for: $0).lowercased().contains(q) || (store.profiles[$0]?.username.lowercased().contains(q) ?? false) }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack(spacing: 9) {
                    Image(systemName: "magnifyingglass").foregroundColor(palette.secondaryText)
                    TextField("Name, or paste a Nostr address", text: $query)
                        .foregroundColor(palette.hiText)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                }
                .padding(.horizontal, 13).frame(height: 42)
                .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(palette.rim, lineWidth: 1))
                .padding(16)

                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        if follows.isEmpty && others.isEmpty {
                            Text("Search a name or paste an npub to find someone.")
                                .font(.system(size: 14)).foregroundColor(palette.secondaryText).padding(.horizontal, 16)
                        }
                        let listed = people
                        let otherPeople = others.filter { !listed.contains($0) && !blocked.contains($0) && $0 != store.myPubkey }
                        ForEach(listed + otherPeople, id: \.self) { pubkey in
                                Button { onPick(pubkey); dismiss() } label: {
                                    HStack(spacing: 11) {
                                        MPAvatar(name: store.name(for: pubkey), imageURL: store.avatar(for: pubkey), size: 38)
                                        VStack(alignment: .leading, spacing: 1) {
                                            Text(store.name(for: pubkey)).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText)
                                            if let user = store.profiles[pubkey]?.username, user != store.name(for: pubkey) {
                                                Text("@" + user).font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                                            }
                                        }
                                        Spacer()
                                        Image(systemName: "chevron.right").font(.system(size: 12, weight: .semibold)).foregroundColor(palette.secondaryText)
                                    }
                                    .padding(.vertical, 9).padding(.horizontal, 16)
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                        }
                    }
                }
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("New private note")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { Button("Cancel") { dismiss() }.foregroundColor(palette.text) }
            }
        }
        .task { await store.loadProfiles(Array(follows.prefix(300))) }
        .task(id: query) {
            // People you don't follow: found by name or npub after a short pause in typing.
            others = []
            guard query.trimmingCharacters(in: .whitespaces).count >= 2 else { return }
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            others = await store.searchPeople(query)
        }
    }
}

// MARK: - Hold to talk

/// The one way to send in a private chat or group. Hold, speak, let go to send. Slide left to cancel,
/// slide up to lock (keep recording without holding). A quick tap also records hands-free. A locked
/// recording can be stopped to listen first. Every send waits three seconds with Undo, because a
/// private note can't be taken back once it reaches the relays.
struct MPHoldToTalkBar: View {
    @Environment(\.mpPalette) private var palette
    @StateObject private var vm: RecordingViewModel
    @StateObject private var review = MPReviewPlayer()
    let title: String
    let replyingTo: String?
    let isSending: Bool
    let onStart: () -> Void
    let onCancelReply: () -> Void
    let onRecorded: (URL, Int) -> Void
    let onTooShort: () -> Void
    /// On the list of chats: no Undo, the note goes to "Send to" instead.
    let asksWho: Bool

    private enum Stage: Equatable { case idle, holding, locked, review(URL, Int), undo(URL, Int, Int) }
    @State private var stage: Stage = .idle
    @State private var pressStart: Date?
    @State private var drag: CGSize = .zero
    @State private var undoTask: Task<Void, Never>?

    private static let cancelDistance: CGFloat = 90
    private static let lockDistance: CGFloat = 70
    private static let maxSeconds: TimeInterval = 120
    private static let undoSeconds = 3

    init(title: String, replyingTo: String?, isSending: Bool, relayPool: RelayPool, keyManager: KeyManager, asksWho: Bool = false,
         onStart: @escaping () -> Void = {}, onCancelReply: @escaping () -> Void, onRecorded: @escaping (URL, Int) -> Void, onTooShort: @escaping () -> Void) {
        self.asksWho = asksWho
        self.title = title
        self.replyingTo = replyingTo
        self.isSending = isSending
        self.onStart = onStart
        self.onCancelReply = onCancelReply
        self.onRecorded = onRecorded
        self.onTooShort = onTooShort
        _vm = StateObject(wrappedValue: RecordingViewModel(relayPool: relayPool, keyManager: keyManager))
    }

    private var isRecording: Bool { stage == .holding || stage == .locked }

    var body: some View {
        VStack(spacing: 6) {
            if let replyingTo, stage == .idle {
                HStack(spacing: 6) {
                    Image(systemName: "arrowshape.turn.up.left").font(.system(size: 12, weight: .semibold))
                    Text("Replying to ").font(.system(size: 13)) + Text(replyingTo).font(.system(size: 13, weight: .semibold))
                    Spacer()
                    Button(action: onCancelReply) {
                        Image(systemName: "xmark").font(.system(size: 12, weight: .bold)).foregroundColor(palette.secondaryText)
                            .frame(width: 28, height: 28)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Cancel reply")
                }
                .foregroundColor(palette.signal)
                .padding(.horizontal, 12).frame(minHeight: 38)
                .background(RoundedRectangle(cornerRadius: 14).fill(palette.background.opacity(0.92)))
                .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(palette.rim, lineWidth: 1))
            }

            ZStack(alignment: .trailing) {
                switch stage {
                case _ where isSending:
                    HStack(spacing: 10) {
                        ProgressView().tint(palette.onSignal)
                        Text("Sending privately…").font(.system(size: 17, weight: .bold))
                    }
                    .foregroundColor(palette.onSignal)
                    .frame(maxWidth: .infinity, minHeight: 58)
                    .background(Capsule().fill(palette.signal.opacity(0.75)))
                case .holding, .locked:
                    recordingBar
                case .review(_, let seconds):
                    reviewBar(seconds: seconds)
                case .undo(_, _, let left):
                    undoBar(left: left)
                case .idle:
                    // A small mic: the conversation keeps the space.
                    Image(systemName: "mic")
                        .font(.system(size: 22, weight: .medium)).foregroundColor(.white)
                        .frame(width: 58, height: 58)
                        .background(Circle().fill(Color(hex: 0x1A1A1C)))
                        .overlay(Circle().strokeBorder(palette.signal, lineWidth: 2.5))
                        .shadow(color: palette.signal.opacity(0.35), radius: 8)
                }
                // While holding: the lock waits above the button.
                if stage == .holding {
                    Image(systemName: drag.height < -Self.lockDistance ? "lock.fill" : "lock.open")
                        .font(.system(size: 15, weight: .bold)).foregroundColor(.white)
                        .frame(width: 40, height: 40)
                        .background(Circle().fill(Color.white.opacity(drag.height < -Self.lockDistance ? 0.35 : 0.15)))
                        .offset(x: -12, y: -62 + max(drag.height, -Self.lockDistance) * 0.3)
                        .accessibilityHidden(true)
                }
            }
            .contentShape(Capsule())
            .gesture(isSending || !(stage == .idle || stage == .holding) ? nil : press)
            .accessibilityElement(children: stage == .idle || stage == .holding ? .ignore : .contain)
            .accessibilityLabel(stage == .idle ? title : "Recording, \(Int(vm.elapsedSeconds)) seconds")
            .accessibilityHint(stage == .idle ? "Double tap to start recording" : "")
            .accessibilityAddTraits(stage == .idle ? .isButton : [])
            .accessibilityAction { if stage == .idle { start(locked: true) } }
            .frame(maxWidth: .infinity)

            Text(hint).font(.system(size: 12)).foregroundColor(palette.secondaryText)
        }
        .onChange(of: vm.elapsedSeconds) { seconds in if isRecording, seconds >= Self.maxSeconds { stop(then: .send) } }
        .onDisappear {
            undoTask?.cancel()
            review.stop()
            if case .undo(let url, let seconds, _) = stage { onRecorded(url, seconds) }   // leaving the chat still sends
            if case .review(let url, _) = stage { try? FileManager.default.removeItem(at: url) }
        }
    }

    private var hint: String {
        if isSending { return "Encrypting and sending" }
        switch stage {
        case .idle: return title
        case .holding:
            if drag.width < -Self.cancelDistance { return "Let go to cancel" }
            if drag.height < -Self.lockDistance { return "Let go to keep recording" }
            return "Let go to send · ↑ lock · ← cancel"
        case .locked: return "■ to listen first · ↑ to send · ✕ to delete"
        case .review: return "Listen, then send or delete"
        case .undo: return "Not sent yet"
        }
    }

    private func circleButton(_ image: String, _ label: String, fill: Color, size: CGFloat = 44, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: image).font(.system(size: size * 0.36, weight: .bold)).foregroundColor(.white)
                .frame(width: size, height: size).background(Circle().fill(fill))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    private var recordingBar: some View {
        let locked = stage == .locked
        return HStack(spacing: 10) {
            Circle().fill(Color(hex: 0xFF4D40)).frame(width: 10, height: 10).shadow(color: Color(hex: 0xFF4D40), radius: 5)
            Text(MPRecordView.clock(vm.elapsedSeconds)).font(.system(size: 16, weight: .bold, design: .monospaced)).foregroundColor(.white)
            HStack(spacing: 2) {
                ForEach(Array(vm.amplitudeBars.suffix(locked ? 14 : 22).enumerated()), id: \.offset) { _, level in
                    Capsule().fill(Color(hex: 0xFF8A7A)).frame(width: 3, height: max(4, CGFloat(level) * 28))
                }
            }
            .frame(maxWidth: .infinity, maxHeight: 30)
            .accessibilityHidden(true)
            if locked {
                circleButton("xmark", "Delete recording", fill: Color.white.opacity(0.15), size: 36) { stop(then: .delete) }
                circleButton("stop.fill", "Stop and listen", fill: Color.white.opacity(0.15), size: 36) { stop(then: .review) }
                circleButton("arrow.up", "Send", fill: Color(hex: 0xFF4D40), size: 52) { stop(then: .send) }
            } else {
                Text("◀ cancel").font(.system(size: 12)).foregroundColor(Color(hex: 0xD9A09A)).lineLimit(1)
                Image(systemName: "mic.fill").font(.system(size: 22, weight: .bold)).foregroundColor(.white)
                    .frame(width: 60, height: 60)
                    .background(Circle().fill(Color(hex: 0xFF4D40)))
                    .shadow(color: Color(hex: 0xFF4D40).opacity(0.4), radius: 8)
                    .offset(x: max(min(drag.width, 0), -150))
            }
        }
        .padding(.leading, 16).padding(.trailing, locked ? 3 : 2)
        .frame(minHeight: 58)
        .background(Capsule().fill(Color(hex: 0x1D0F0E)))
        .overlay(Capsule().strokeBorder(Color(hex: 0x5A1F1A), lineWidth: 1))
        .opacity(!locked && drag.width < -Self.cancelDistance ? 0.55 : 1)
    }

    private func reviewBar(seconds: Int) -> some View {
        HStack(spacing: 10) {
            circleButton("trash", "Delete recording", fill: Color.white.opacity(0.15), size: 40) { deleteReviewed() }
            Button { if case .review(let url, _) = stage { review.toggle(url) } } label: {
                HStack(spacing: 8) {
                    Image(systemName: review.isPlaying ? "pause.fill" : "play.fill").font(.system(size: 15, weight: .bold))
                    ProgressView(value: review.progress).tint(palette.onSignal)
                    Text(MPRecordView.clock(TimeInterval(seconds))).font(.system(size: 14, weight: .semibold, design: .monospaced))
                }
                .foregroundColor(palette.onSignal)
                .padding(.horizontal, 14).frame(maxWidth: .infinity, minHeight: 44)
                .background(Capsule().fill(Color.white.opacity(0.12)))
            }
            .buttonStyle(.plain)
            .accessibilityLabel(review.isPlaying ? "Pause" : "Listen to your note")
            circleButton("arrow.up", "Send", fill: palette.signal, size: 52) {
                review.stop()
                guard case .review(let url, let s) = stage else { return }
                if asksWho { stage = .idle; onRecorded(url, s) } else { beginUndo(url, s) }
            }
        }
        .padding(.leading, 8).padding(.trailing, 3)
        .frame(minHeight: 58)
        .background(Capsule().fill(Color(hex: 0x1D1A22)))
        .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
    }

    private func undoBar(left: Int) -> some View {
        HStack(spacing: 10) {
            ProgressView().tint(palette.onSignal)
            Text("Sending in \(left)…").font(.system(size: 17, weight: .bold)).foregroundColor(palette.onSignal)
            Spacer()
            Button {
                undoTask?.cancel()
                if case .undo(let url, let s, _) = stage { stage = .review(url, s) }
                Haptics.trigger(.light)
            } label: {
                Text("Undo").font(.system(size: 16, weight: .bold)).foregroundColor(palette.signal)
                    .padding(.horizontal, 18).frame(minHeight: 44)
                    .background(Capsule().fill(palette.onSignal))
            }
            .buttonStyle(.plain)
            .accessibilityHint("Keeps the note so you can listen or delete it")
        }
        .padding(.leading, 20).padding(.trailing, 7)
        .frame(minHeight: 58)
        .background(Capsule().fill(palette.signal.opacity(0.85)))
    }

    private var press: some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { value in
                if pressStart == nil {
                    pressStart = Date()
                    if stage == .idle { start(locked: false) }
                }
                if stage == .holding { drag = CGSize(width: min(0, value.translation.width), height: min(0, value.translation.height)) }
            }
            .onEnded { _ in
                let held = Date().timeIntervalSince(pressStart ?? Date())
                pressStart = nil
                defer { drag = .zero }
                guard stage == .holding else { return }
                if drag.width < -Self.cancelDistance { stop(then: .delete); return }
                if drag.height < -Self.lockDistance || held < 0.35 { stage = .locked; Haptics.trigger(.light); return }
                stop(then: .send)
            }
    }

    private func start(locked: Bool) {
        review.stop()
        stage = locked ? .locked : .holding
        onStart()
        Haptics.trigger(.medium)
        Task { await vm.startRecording() }
    }

    private enum After { case send, review, delete }

    private func stop(then after: After) {
        Haptics.trigger(after == .delete ? .light : .medium)
        let wasHolding = stage == .holding
        stage = .idle
        Task {
            try? await vm.stopRecording()
            guard after != .delete, let url = vm.recordedFileURL else { vm.discard(); return }
            if vm.finalDuration < 0.8 {
                vm.discard()
                if wasHolding { onTooShort() }
                return
            }
            // Keep a copy: discard() deletes the recording.
            let copy = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".m4a")
            try? FileManager.default.copyItem(at: url, to: copy)
            let seconds = Int(vm.finalDuration.rounded())
            vm.discard()
            if after == .review { stage = .review(copy, seconds) }
            else if asksWho { onRecorded(copy, seconds) }
            else { beginUndo(copy, seconds) }
        }
    }

    private func beginUndo(_ url: URL, _ seconds: Int) {
        undoTask?.cancel()
        stage = .undo(url, seconds, Self.undoSeconds)
        undoTask = Task {
            for left in stride(from: Self.undoSeconds - 1, through: 0, by: -1) {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { return }
                if left > 0 { stage = .undo(url, seconds, left) }
            }
            stage = .idle
            onRecorded(url, seconds)
        }
    }

    private func deleteReviewed() {
        review.stop()
        if case .review(let url, _) = stage { try? FileManager.default.removeItem(at: url) }
        stage = .idle
        Haptics.trigger(.light)
    }
}

/// Plays back a recording before it's sent.
@MainActor
final class MPReviewPlayer: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published private(set) var isPlaying = false
    @Published private(set) var progress: Double = 0
    private var player: AVAudioPlayer?
    private var url: URL?
    private var timer: Timer?

    func toggle(_ file: URL) {
        if isPlaying { player?.pause(); isPlaying = false; timer?.invalidate(); return }
        if url != file || player == nil {
            url = file
            player = try? AVAudioPlayer(contentsOf: file)
            player?.delegate = self
        }
        try? AVAudioSession.sharedInstance().setActive(true)
        AudioPlayer.pauseOthers(except: nil)
        guard player?.play() == true else { return }
        isPlaying = true
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self, let p = self.player, p.duration > 0 else { return }
                self.progress = p.currentTime / p.duration
            }
        }
    }

    func stop() {
        player?.stop(); player = nil; url = nil
        isPlaying = false; progress = 0
        timer?.invalidate()
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor in self.isPlaying = false; self.progress = 0; self.timer?.invalidate() }
    }
}

// MARK: - Send to

/// After recording on the list of chats: who gets the note. One chat or group, someone new, or a
/// link for someone who isn't on MiniPod yet. Nothing is sent until Send.
struct MPSendToView: View {
    enum Target: Equatable { case peer(String), group(String) }
    struct Choice: Identifiable {
        let target: Target
        let title: String
        let subtitle: String
        let avatar: URL?
        var id: String { switch target { case .peer(let p): return "p" + p; case .group(let g): return "g" + g } }
        var isGroup: Bool { if case .group = target { return true }; return false }
    }

    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @StateObject private var review = MPReviewPlayer()
    @State private var picked: Target?
    let note: URL
    let seconds: Int
    let choices: [Choice]
    let onSend: (Target) -> Void
    let onFindSomeone: () -> Void
    let onNewGroup: () -> Void
    /// Someone not on MiniPod: makes a link that carries this note.
    var onSendLink: () async -> Void = {}
    @State private var makingLink = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Button { review.toggle(note) } label: {
                        HStack(spacing: 12) {
                            Image(systemName: review.isPlaying ? "pause.fill" : "play.fill").foregroundColor(palette.signal)
                                .frame(width: 30)
                            ProgressView(value: review.progress).tint(palette.signal)
                            Text(MPRecordView.clock(TimeInterval(seconds))).font(.system(size: 14, design: .monospaced))
                                .foregroundColor(palette.secondaryText)
                        }
                    }
                    .accessibilityLabel(review.isPlaying ? "Pause" : "Listen to your note")
                }
                if !choices.isEmpty {
                    Section {
                        ForEach(choices) { choice in
                            Button { picked = choice.target } label: {
                                HStack(spacing: 12) {
                                    if choice.isGroup {
                                        Image(systemName: "person.2.fill").font(.system(size: 14)).foregroundColor(palette.signal)
                                            .frame(width: 36, height: 36).background(Circle().fill(palette.signal.opacity(0.14)))
                                    } else {
                                        MPAvatar(name: choice.title, imageURL: choice.avatar, size: 36)
                                    }
                                    VStack(alignment: .leading, spacing: 1) {
                                        Text(choice.title).foregroundColor(palette.hiText).lineLimit(1)
                                        if !choice.subtitle.isEmpty {
                                            Text(choice.subtitle).font(.system(size: 13)).foregroundColor(palette.secondaryText).lineLimit(1)
                                        }
                                    }
                                    Spacer()
                                    Image(systemName: picked == choice.target ? "checkmark.circle.fill" : "circle")
                                        .font(.system(size: 22)).foregroundColor(picked == choice.target ? palette.signal : palette.secondaryText)
                                }
                            }
                            .accessibilityAddTraits(picked == choice.target ? .isSelected : [])
                        }
                    }
                }
                Section {
                    Button { onFindSomeone() } label: { Label("Someone else", systemImage: "magnifyingglass") }
                    Button { onNewGroup() } label: { Label("New group", systemImage: "person.2") }
                    Button {
                        review.stop()
                        makingLink = true
                        Task { await onSendLink(); makingLink = false }
                    } label: {
                        HStack {
                            Label("Not on MiniPod? Send a link", systemImage: "link")
                            Spacer()
                            if makingLink { ProgressView() }
                        }
                    }
                    .disabled(makingLink)
                    .accessibilityHint("They join, hear this note and reply")
                } footer: {
                    Text("Anyone with the link can listen until they reply, so send it only to who it's for. It ends after 7 days.")
                }
                .foregroundColor(palette.hiText)
            }
            .scrollContentBackground(.hidden)
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Send to")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Send") { if let picked { review.stop(); onSend(picked) } }
                        .fontWeight(.bold)
                        .disabled(picked == nil)
                }
            }
        }
        .tint(palette.signal)
        .presentationDetents([.medium, .large])
        .onDisappear { review.stop() }
    }
}
