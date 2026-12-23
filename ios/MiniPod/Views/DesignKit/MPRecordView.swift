import SwiftUI
import UniformTypeIdentifiers

// MARK: - Record
// New clip, opened with the plus on Home, one step at a time. First only the big mic (hold to talk, or tap to start and
// tap again to stop, up to 2 minutes) and a clear "Upload an audio file" button. Once there's a
// clip, one panel holds everything needed to send it: play it back, a title, then the one question
// "Who can hear this?": Everyone (a public post, with hashtags and language) or Friends (a private
// copy for each person on the Friends list).

struct MPRecordView: View {
    @ObservedObject var vm: RecordingViewModel
    @ObservedObject var audioPlayer: AudioPlayer
    let isSignedIn: Bool
    let onSignIn: () -> Void
    let onPosted: () -> Void
    @ObservedObject var friendList: FriendList
    @ObservedObject var privateChats: PrivateChatStore
    let onFriends: () -> Void
    let makeSigner: () throws -> PrivateSigner
    let blossomServers: (String) async -> [String]
    /// The key is in a signer app, which may ask for every friend.
    var usesSignerApp = false
    var barHidden: Binding<Bool> = .constant(false)

    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var draftStore: DraftStore
    @EnvironmentObject private var blockList: BlockList
    @Environment(\.mpPalette) private var palette

    @State private var pressStart: Date?
    @State private var holding = false
    @State private var showImporter = false
    @State private var importedName: String?
    @State private var pulse = false
    @State private var hashtagText = ""
    @State private var showHashtags = false
    @State private var language = MPLanguage.spoken

    /// "everyone", "friends" or "me": the last choice, or empty until the first one, so a first clip is
    /// never public by accident.
    @AppStorage("mp.speakAudience") private var audience = ""
    /// The clip on its way to Friends, kept while someone hasn't got it yet.
    @State private var friendsClip: PrivateMessageService.FriendsClip?
    @State private var sendingToFriends = false
    @State private var reached = 0
    @State private var friendsProblem: String?

    private static let maxSeconds: TimeInterval = 120

    var body: some View {
        GeometryReader { geo in
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 12) {
                if isSignedIn {
                    if hasClip, !isRecording {
                        capture
                        postPanel.transition(.move(edge: .bottom).combined(with: .opacity))
                    } else {
                        // Before and during recording the screen is one clear, centred task:
                        // heading, big mic, clock and bars, how-to, and Upload at the bottom.
                        heading
                        Spacer(minLength: 12)
                        capture
                        if !isRecording { uploadOption.transition(.opacity) }
                        Spacer(minLength: 12)
                    }
                } else {
                    signInPanel
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 4)
            .padding(.bottom, 110)
            .frame(minHeight: geo.size.height, alignment: .top)
            .animation(.spring(response: 0.35, dampingFraction: 0.86), value: hasClip)
            .animation(.easeOut(duration: 0.2), value: isRecording)
        }
        }
        .mpHidesBarOnScroll(barHidden)
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.audio]) { result in
            guard case .success(let url) = result else { return }
            importedName = url.lastPathComponent
            Task { await vm.importAudioFile(from: url) }
        }
        .onChange(of: vm.elapsedSeconds) { seconds in
            if vm.phase == .recording, seconds >= Self.maxSeconds { stop() }
        }
        .onChange(of: vm.phase) { phase in
            if phase == .done {
                toastStore.show("Posted", type: .success)
                reset()
                onPosted()
            }
        }
    }

    // MARK: Panels

    /// The mic, the clock, the moving bars and one line of help. No frame around it: it's the
    /// only thing on the screen until there's a clip.
    private var heading: some View {
        VStack(spacing: 6) {
            if isRecording {
                HStack(spacing: 8) {
                    Circle().fill(Color(hex: 0xE5483D)).frame(width: 10, height: 10)
                        .opacity(pulse ? 0.35 : 1)
                        .animation(.easeInOut(duration: 0.7).repeatForever(autoreverses: true), value: pulse)
                    Text("Recording").font(.system(size: 24, weight: .bold)).foregroundColor(palette.text)
                }
            } else {
                Text("Share your voice").font(.system(size: 24, weight: .bold)).foregroundColor(palette.text)
            }
            Text(isRecording ? "Speak naturally. Up to 2 minutes." : "Record first. You choose who hears it after.")
                .font(.system(size: 16)).foregroundColor(palette.secondaryText)
        }
        .frame(maxWidth: .infinity)
        .multilineTextAlignment(.center)
        .padding(.top, 8)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder
    private var capture: some View {
        if hasClip, !isRecording { preview } else { recorder }
    }

    /// Once there's a clip, the screen plays it back before anything is posted: listen,
    /// tap or drag the dots to jump, then Post it below, delete it, or record again.
    private var preview: some View {
        VStack(spacing: 12) {
            MPDotScreen(seed: previewSeed, progress: previewLoaded ? audioPlayer.progress : 0,
                        isPlaying: previewPlaying,
                        elapsed: previewLoaded ? Int(audioPlayer.currentTime) : 0,
                        length: Int(vm.finalDuration), trailing: "PREVIEW",
                        onSeek: { fraction in
                            if previewLoaded { audioPlayer.seek(to: fraction) } else { togglePreview() }
                        })
                .padding(.horizontal, 4)
            HStack(spacing: 30) {
                previewSideButton("trash", "Delete") { reset() }
                MPRingPlayButton(isPlaying: previewPlaying, progress: previewLoaded ? audioPlayer.progress : 0,
                                 size: 58) { togglePreview() }
                previewSideButton("mic", "Record again") { start() }
            }
            Text(importedName.map { "\($0) · Listen, then send" } ?? "Listen back, then send")
                .textCase(.uppercase)
                .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
                .tracking(1.4)
                .foregroundColor(palette.secondaryText)
                .lineLimit(1)
                .padding(.horizontal, 8)
            if let error = vm.errorMessage {
                Text(error)
                    .font(.system(size: 14))
                    .foregroundColor(Color(hex: 0xFF8A80))
                    .multilineTextAlignment(.center)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.bottom, 4)
    }

    private func previewSideButton(_ icon: String, _ label: String, action: @escaping () -> Void) -> some View {
        Button { Haptics.trigger(.light); action() } label: {
            VStack(spacing: 5) {
                Image(systemName: icon)
                    .font(.system(size: 17, weight: .medium))
                    .foregroundColor(palette.text)
                    .frame(width: 46, height: 46)
                    .mpGlass(in: Circle())
                Text(label).font(.system(size: 11.5, weight: .medium)).foregroundColor(palette.secondaryText)
            }
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    private var previewLoaded: Bool { vm.recordedFileURL != nil && audioPlayer.currentURL == vm.recordedFileURL }
    private var previewSeed: Int {
        (vm.recordedFileURL?.lastPathComponent ?? "clip").unicodeScalars.reduce(7) { ($0 &* 31 &+ Int($1.value)) & 0x7fff_ffff }
    }

    private var recorder: some View {
        VStack(spacing: 14) {
            // A small meter and clock, so the mic stays the main thing on the screen.
            VStack(spacing: 6) {
                liveBars.frame(width: 180, height: 30)
                HStack(spacing: 6) {
                    if isRecording {
                        Circle().fill(Color(hex: 0xFF3B30)).frame(width: 7, height: 7)
                    }
                    Text("\(Self.clock(isRecording ? vm.elapsedSeconds : vm.finalDuration)) / 2:00")
                        .font(.system(size: 14, weight: .medium, design: .monospaced))
                        .foregroundColor(isRecording ? palette.text : palette.secondaryText)
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityLabel(isRecording ? "Recording, \(Self.clock(vm.elapsedSeconds)) of 2 minutes" : "Up to 2 minutes")
            .padding(.top, 8)
            micButton
            if hasClip, !isRecording {
                Text(hint).font(.system(size: 16)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            } else {
                howTo
            }
            if let error = vm.errorMessage {
                Text(error)
                    .font(.system(size: 14))
                    .foregroundColor(Color(hex: 0xFF8A80))
                    .multilineTextAlignment(.center)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.bottom, 8)
    }

    /// The two ways to record. One mono line under the button, as in the design.
    private var howTo: some View {
        Text(isRecording ? (holding ? "Let go to finish" : "Tap the button to stop") : "Hold to talk, or tap to start")
            .font(.system(size: 15))
            .foregroundColor(palette.secondaryText)
            .padding(.top, 2)
    }

    private func tip(_ icon: String, _ text: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: icon).font(.system(size: 14))
            Text(text).font(.system(size: 15, weight: .medium))
        }
        .foregroundColor(palette.text)
        .padding(.horizontal, 12)
        .frame(minHeight: 36)
        .background(Capsule().fill(palette.glassFill))
        .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
    }

    /// Upload: a quiet link under the mic, the second way to make a clip.
    private var uploadOption: some View {
        Button { showImporter = true } label: {
            HStack(spacing: 6) {
                Image(systemName: "square.and.arrow.up").font(.system(size: 14, weight: .semibold))
                Text("Upload an audio file").font(.system(size: 15, weight: .semibold))
            }
            .foregroundColor(palette.signal)
            .frame(maxWidth: .infinity, minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityHint("MP3, M4A, WAV or AAC from Files")
    }

    /// Everything needed to post the clip, in one place.
    private var postPanel: some View {
        VStack(alignment: .leading, spacing: 12) {
            TextField("", text: $vm.title, prompt: Text("Add a title (optional)").foregroundColor(palette.secondaryText))
                .font(.system(size: 16))
                .foregroundColor(palette.text)
                .padding(.horizontal, 14)
                .frame(height: 48)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.glassFill))
                .accessibilityLabel("Title (optional)")

            Text("Who can hear this?")
                .font(.system(size: 20, weight: .bold)).foregroundColor(palette.hiText)
                .padding(.top, 4)
                .accessibilityAddTraits(.isHeader)
            choice("everyone", icon: "globe", title: "Everyone", detail: "On Home. Anyone can play and share it.")
            choice("friends", icon: "lock", title: "Friends",
                   detail: friends.isEmpty ? "Only people you pick. You have none yet."
                       : friends.count == 1 ? "Only \(privateChats.firstName(for: friends[0]))." : "Only the \(friends.count) people you picked.")

            choice("me", icon: "person", title: "Only me", detail: "On your Home, under Follow. Nobody else can hear it.")

            if audience == "everyone" {
                hashtagRow
                languageRow
            } else if audience == "friends", !friends.isEmpty {
                Button(action: onFriends) {
                    Text("Change friends").font(.system(size: 15, weight: .semibold)).foregroundColor(palette.text)
                        .frame(maxWidth: .infinity, minHeight: 40).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }

            if audience == "friends" || audience == "me" {
                if let friendsProblem {
                    Text(friendsProblem).font(.system(size: 14)).foregroundColor(Color(hex: 0xFF8A80))
                        .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                } else if audience == "friends", usesSignerApp, friends.count > 1 {
                    Text("Your signer app may ask you once for each friend.")
                        .font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                        .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                }
            }

            Button(action: primary) {
                HStack(spacing: 9) {
                    if isSending { ProgressView().tint(palette.onSignal) }
                    else if audience == "me" || audience == "friends" && !friends.isEmpty { Image(systemName: "lock.fill").font(.system(size: 14)) }
                    Text(primaryTitle)
                }
                .font(.system(size: 17, weight: .bold))
                .foregroundColor(palette.onSignal)
                .frame(maxWidth: .infinity, minHeight: 54)
                .background(Capsule().fill(palette.signal))
            }
            .buttonStyle(.plain)
            .disabled(isSending || audience.isEmpty)
            .opacity(audience.isEmpty ? 0.45 : 1)

            if audience == "everyone", vm.errorMessage != nil, vm.phase != .publishing {
                Button("Save as draft instead") { saveDraft() }
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundColor(palette.text)
                    .frame(maxWidth: .infinity, minHeight: 44)
            }
        }
        .padding(14)
        .background(panelBackground)
    }

    private var isSending: Bool { vm.phase == .publishing || sendingToFriends }

    private var primaryTitle: String {
        if sendingToFriends, friendsClip?.onlyMe == true { return "Saving…" }
        if sendingToFriends { return reached == 0 ? "Sending…" : "Sent to \(reached) of \(friendsClip?.friends.count ?? friends.count)" }
        if vm.phase == .publishing {
            return vm.uploadProgress > 0 && vm.uploadProgress < 1 ? "Uploading \(Int(vm.uploadProgress * 100))%" : "Posting…"
        }
        switch audience {
        case "everyone": return "Post for everyone"
        case "me": return friendsProblem == nil ? "Save for only me" : "Try again"
        case "friends":
            if friends.isEmpty { return "Choose friends" }
            if friendsClip?.delivered.isEmpty == false { return "Try again" }
            return friends.count == 1 ? "Send to \(privateChats.firstName(for: friends[0]))" : "Send to \(friends.count) friends"
        default: return "Choose who can hear it"
        }
    }

    private func primary() {
        if audience == "everyone" { send() }
        else if audience == "me" { keepForMe() }
        else if friends.isEmpty { onFriends() }
        else { sendToFriends() }
    }

    private func choice(_ id: String, icon: String, title: String, detail: String) -> some View {
        let on = audience == id
        return Button {
            Haptics.trigger(.light)
            if audience != id { friendsProblem = nil }
            audience = id
            if id == "friends", friends.isEmpty { onFriends() }
        } label: {
            HStack(spacing: 14) {
                Image(systemName: icon).font(.system(size: 21)).foregroundColor(on ? palette.signal : palette.text)
                    .frame(width: 28)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.system(size: 17, weight: .semibold)).foregroundColor(palette.hiText)
                    Text(detail).font(.system(size: 14)).foregroundColor(palette.secondaryText)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 4)
                Image(systemName: on ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 23)).foregroundColor(on ? palette.signal : palette.secondaryText)
            }
            .padding(.horizontal, 15).padding(.vertical, 13)
            .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(on ? palette.signal.opacity(0.12) : palette.glassFill))
            .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(on ? palette.signal : palette.rim, lineWidth: on ? 2 : 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        // Part of the clip is already with friends: finish or delete it, don't switch.
        .disabled(isSending || (friendsClip?.delivered.isEmpty == false && id != "friends"))
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// The topics and hashtags the clip is posted with. Closed, it's one row; open, it offers the
    /// feed's topics as one-tap hashtags, and a field for your own.
    private var hashtagRow: some View {
        VStack(alignment: .leading, spacing: 10) {
            Button { withAnimation(.easeOut(duration: 0.2)) { showHashtags.toggle() } } label: {
                HStack(spacing: 8) {
                    Text("Hashtags").font(.system(size: 15)).foregroundColor(palette.secondaryText)
                    Spacer(minLength: 8)
                    Text(vm.tags.isEmpty ? "Help people find it" : vm.tags.map { "#" + $0 }.joined(separator: " "))
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(vm.tags.isEmpty ? palette.secondaryText : palette.text)
                        .lineLimit(1)
                    Image(systemName: "chevron.down").font(.system(size: 11, weight: .semibold))
                        .rotationEffect(.degrees(showHashtags ? 180 : 0))
                        .foregroundColor(palette.text)
                }
                .frame(minHeight: 40)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(vm.tags.isEmpty ? "Hashtags, none" : "Hashtags: " + vm.tags.joined(separator: ", "))

            if MPClipFilters.isNews(hashtags: vm.tags) {
                Text("News leaves the feeds after \(MPClipFilters.newsDays) days. It stays on your profile.")
                    .font(MPFont.meta).foregroundColor(palette.secondaryText)
            }

            if showHashtags {
                MPFlowLayout(spacing: 7) {
                    ForEach(hashtagChoices, id: \.self) { tag in hashtagChip(tag) }
                }
                HStack(spacing: 8) {
                    Text("#").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.secondaryText)
                    TextField("", text: $hashtagText, prompt: Text("Add your own").foregroundColor(palette.secondaryText))
                        .font(.system(size: 16))
                        .foregroundColor(palette.text)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .submitLabel(.done)
                        .onSubmit(addTypedHashtags)
                        // A space or comma finishes a hashtag, as people expect.
                        .onChange(of: hashtagText) { text in
                            if let last = text.last, last == " " || last == "," { addTypedHashtags() }
                        }
                        .accessibilityLabel("Add your own hashtag")
                }
                .padding(.horizontal, 14)
                .frame(height: 46)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.glassFill))
            }
        }
    }

    /// The language spoken, so people can filter by it. Set to the phone's language, then to the
    /// last choice, so most people never need to touch it.
    private var languageRow: some View {
        HStack {
            Text("Spoken in").font(.system(size: 15)).foregroundColor(palette.secondaryText)
            Spacer()
            Menu {
                Picker("Spoken in", selection: $language) {
                    ForEach(MPLanguage.spokenChoices, id: \.code) { Text($0.name).tag($0.code) }
                }
            } label: {
                HStack(spacing: 6) {
                    Text(MPLanguage.name(of: language)).font(.system(size: 15, weight: .semibold))
                    Image(systemName: "chevron.down").font(.system(size: 11, weight: .semibold))
                }
                .foregroundColor(palette.text)
                .padding(.horizontal, 14)
                .frame(minHeight: 38)
                .mpGlassCapsule()
            }
            .accessibilityLabel("Spoken in: \(MPLanguage.name(of: language))")
            .onChange(of: language) { MPLanguage.spoken = $0 }
        }
    }

    /// What was picked, then the topics; a picked topic is followed by its sub-topics.
    private var hashtagChoices: [String] {
        var choices: [String] = []
        for topic in MPClipFilters.topicList {
            let name = topic.name.lowercased()
            choices.append(name)
            let subs = topic.subs.map { $0.lowercased() }
            if vm.tags.contains(name) || subs.contains(where: vm.tags.contains) { choices += subs }
        }
        return vm.tags.filter { !choices.contains($0) } + choices
    }

    private func hashtagChip(_ tag: String) -> some View {
        let picked = vm.tags.contains(tag)
        return Button {
            if picked { vm.tags.removeAll { $0 == tag } } else { addHashtags([tag]) }
        } label: {
            Text("#" + tag)
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(picked ? palette.onAccent : palette.text)
                .padding(.horizontal, 12)
                .frame(minHeight: 36)
                .background(Capsule().fill(picked ? palette.accent : palette.glassFill))
                .overlay(Capsule().strokeBorder(picked ? .clear : palette.rim, lineWidth: 1))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(picked ? .isSelected : [])
    }

    private func addTypedHashtags() {
        addHashtags(MPHashtags.parse(hashtagText))
        hashtagText = ""
    }

    private func addHashtags(_ new: [String]) {
        for tag in new where !vm.tags.contains(tag) {
            guard vm.tags.count < MPHashtags.limit else {
                toastStore.show("Up to \(MPHashtags.limit) hashtags", type: .info)
                return
            }
            vm.tags.append(tag)
        }
    }

    private var previewPlaying: Bool {
        audioPlayer.currentURL == vm.recordedFileURL && audioPlayer.state == .playing
    }

    private func togglePreview() {
        guard let url = vm.recordedFileURL else { return }
        if audioPlayer.currentURL == url { audioPlayer.togglePlayPause() } else { audioPlayer.load(url: url) }
    }

    private var signInPanel: some View {
        VStack(spacing: 14) {
            Image(systemName: "mic").font(.system(size: 34)).foregroundColor(palette.icon)
            Text("Share your voice").font(.system(size: 22, weight: .bold)).foregroundColor(palette.text)
            Text("Talk to everyone, or only to your friends.")
                .font(.system(size: 16)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            Button(action: onSignIn) {
                Text("Get started")
                    .font(.system(size: 17, weight: .bold))
                    .foregroundColor(palette.onAccent)
                    .frame(maxWidth: .infinity, minHeight: 54)
                    .background(Capsule().fill(palette.accent))
            }
            .buttonStyle(.plain)
        }
        .padding(20)
        .background(panelBackground)
    }

    private var panelBackground: some View {
        RoundedRectangle(cornerRadius: 28, style: .continuous)
            .fill(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom))
            .overlay(RoundedRectangle(cornerRadius: 28, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
    }

    // MARK: Mic

    /// Smaller once there's a clip, so everything down to Post fits on the screen.
    private var micSize: CGFloat { hasClip && !isRecording ? 84 : 130 }

    private var micButton: some View {
        ZStack {
            // A ring that breathes while recording, so it's clear the mic is live.
            Circle()
                .stroke(Color(hex: 0xE5483D).opacity(isRecording ? 0.35 : 0), lineWidth: 3)
                .frame(width: micSize, height: micSize)
                .scaleEffect(isRecording && pulse ? 1.32 : 1)
                .opacity(isRecording && pulse ? 0 : 1)
                .animation(isRecording ? .easeOut(duration: 1.2).repeatForever(autoreverses: false) : .default, value: pulse)
            // The one thing to press is the one orange thing on the screen; a red stop square on
            // graphite while recording.
            Circle()
                .fill(isRecording ? AnyShapeStyle(LinearGradient(colors: [palette.playingSlabTop, palette.playingSlabBottom], startPoint: .top, endPoint: .bottom))
                                  : AnyShapeStyle(palette.signal))
                .frame(width: micSize, height: micSize)
                .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
                .shadow(color: .black.opacity(0.5), radius: 12, y: 6)
            Circle()
                .strokeBorder(palette.signal.opacity(isRecording ? 1 : 0.35), lineWidth: isRecording ? 3 : 7)
                .frame(width: micSize + 14, height: micSize + 14)
                .shadow(color: palette.signal.opacity(isRecording ? 0.8 : 0.45), radius: isRecording ? 8 : 5)
            if isRecording {
                RoundedRectangle(cornerRadius: micSize * 0.08, style: .continuous)
                    .fill(Color(hex: 0xFF3B30))
                    .frame(width: micSize * 0.32, height: micSize * 0.32)
            } else {
                Image(systemName: "mic.fill")
                    .font(.system(size: micSize * 0.32, weight: .regular))
                    .foregroundColor(palette.onSignal)
            }
        }
        .padding(10)
        .scaleEffect(holding ? 0.94 : 1)
        .animation(.spring(response: 0.25, dampingFraction: 0.7), value: holding)
        .onChange(of: isRecording) { recording in pulse = recording }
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
                    if holding {
                        holding = false
                        // A short press is a tap: keep recording until the next tap.
                        if held >= 0.5 { stop() }
                    } else if isRecording {
                        stop()
                    }
                }
        )
        .accessibilityElement()
        .accessibilityLabel(isRecording ? "Stop recording" : "Record")
        .accessibilityHint(isRecording ? "" : "Starts recording. Activate again to stop.")
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { isRecording ? stop() : start() }
    }

    /// While recording, the bars follow the voice and also ripple gently, so the screen looks
    /// alive even during a pause. Otherwise they're still.
    private var liveBars: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !isRecording)) { context in
            let t = context.date.timeIntervalSinceReferenceDate
            GeometryReader { geo in
                HStack(alignment: .center, spacing: 2) {
                    ForEach(Array(bars.enumerated()), id: \.offset) { index, level in
                        let ripple = isRecording ? 0.18 + 0.2 * (sin(t * 5 + Double(index) * 0.55) + 1) : 0
                        RoundedRectangle(cornerRadius: 2)
                            .fill(isRecording ? palette.accent : palette.wave)
                            .frame(height: max(4, geo.size.height * max(level, CGFloat(ripple))))
                            .frame(maxWidth: .infinity)
                    }
                }
                .frame(maxHeight: .infinity)
            }
        }
        .accessibilityHidden(true)
    }

    private var bars: [CGFloat] {
        if isRecording { return vm.amplitudeBars.map { CGFloat(min(max($0, 0), 1)) } }
        if hasClip { return (0..<30).map { CGFloat(0.18 + abs(sin(Double($0 + 2) * 1.7)) * 0.82) } }
        return Array(repeating: 0.12, count: 30)
    }

    // MARK: State

    private var isRecording: Bool { vm.phase == .recording }
    private var hasClip: Bool { vm.recordedFileURL != nil && (vm.phase == .preview || vm.phase == .metadata) }
    private var canSend: Bool { hasClip }


    private var hint: String {
        if isRecording { return holding ? "Let go to stop" : "Tap to stop · up to 2 minutes" }
        if hasClip { return importedName != nil ? "File ready. Or hold to record instead" : "Recorded. Hold to record again" }
        return "Hold to talk, or tap to start"
    }

    private func start() {
        if hasClip { vm.discard() }
        importedName = nil
        friendsClip = nil
        friendsProblem = nil
        Haptics.trigger(.medium)
        Task { await vm.startRecording() }
    }

    private func stop() {
        guard isRecording else { return }
        Haptics.trigger(.medium)
        Task { try? await vm.stopRecording() }
    }

    private func send() {
        guard canSend else {
            toastStore.show("Record something first", type: .info)
            return
        }
        addTypedHashtags()
        vm.language = language
        Task { try? await vm.publishPost() }
    }

    /// The friends who get the clip. Someone blocked hears nothing, also when still on the list.
    private var friends: [String] { friendList.friends.filter { !blockList.isBlocked($0) } }

    private func sendToFriends() {
        guard let url = vm.recordedFileURL, !friends.isEmpty, !sendingToFriends else { return }
        audioPlayer.pause()
        friendsProblem = nil
        sendingToFriends = true
        let people = friends, title = vm.title.trimmingCharacters(in: .whitespacesAndNewlines)
        Task { @MainActor in
            defer { sendingToFriends = false }
            do {
                let signer = try makeSigner()
                // Trying again after some people got it: the same clip, only to the others.
                let clip: PrivateMessageService.FriendsClip
                if let started = friendsClip, !started.delivered.isEmpty, started.sender == signer.publicKey {
                    started.keepOnly(Set(people))
                    clip = started
                } else {
                    clip = .init(title: title, mimeType: vm.mimeType(for: url), durationSeconds: max(1, Int(vm.finalDuration.rounded())),
                                 sender: signer.publicKey, friends: people)
                }
                friendsClip = clip
                reached = clip.delivered.count
                if !clip.waiting.isEmpty {
                    try await privateChats.sendToFriends(clip, fileURL: url, signer: signer,
                                                         blossomServers: await blossomServers(signer.publicKey)) { reached = $0 }
                }
                // Another account was chosen, or the clip was deleted, meanwhile.
                guard friendsClip === clip else { return }
                let missed = clip.waiting
                if missed.isEmpty {
                    Haptics.trigger(.medium)
                    toastStore.show(clip.delivered.count == 1 ? "Sent to 1 friend" : "Sent to \(clip.delivered.count) friends", type: .success)
                    reset()
                } else {
                    let names = missed.prefix(3).map { privateChats.firstName(for: $0) }.joined(separator: ", ")
                    friendsProblem = "\(clip.delivered.count) of \(clip.friends.count) got it. Not yet: \(names)\(missed.count > 3 ? " and \(missed.count - 3) more" : "")."
                }
            } catch {
                if let error = error as? PrivateMessageService.SendError, case .notDelivered = error {
                    friendsProblem = "It didn't reach anyone. Check your connection and try again."
                } else {
                    friendsProblem = (error as? LocalizedError)?.errorDescription ?? "Couldn't send it. Try again."
                }
            }
        }
    }

    private func keepForMe() {
        guard let url = vm.recordedFileURL, !sendingToFriends else { return }
        audioPlayer.pause()
        friendsProblem = nil
        reached = 0
        sendingToFriends = true
        let title = vm.title.trimmingCharacters(in: .whitespacesAndNewlines)
        Task { @MainActor in
            defer { sendingToFriends = false }
            do {
                let signer = try makeSigner()
                // Trying again: the same clip, so its audio isn't uploaded twice.
                let clip: PrivateMessageService.FriendsClip
                if let started = friendsClip, started.onlyMe, started.sender == signer.publicKey {
                    started.title = title
                    clip = started
                } else {
                    clip = .init(title: title, mimeType: vm.mimeType(for: url), durationSeconds: max(1, Int(vm.finalDuration.rounded())),
                                 sender: signer.publicKey, friends: [], onlyMe: true)
                }
                friendsClip = clip
                try await privateChats.sendToFriends(clip, fileURL: url, signer: signer,
                                                     blossomServers: await blossomServers(signer.publicKey)) { _ in }
                guard friendsClip === clip else { return }
                Haptics.trigger(.medium)
                toastStore.show("Saved for you. It's on Home, under Follow.", type: .success)
                reset()
            } catch {
                friendsProblem = "Couldn't save it. Check your connection and try again."
            }
        }
    }

    private func saveDraft() {
        Task {
            do {
                try await vm.saveDraft(store: draftStore)
                await MainActor.run {
                    toastStore.show("Saved to drafts", type: .success)
                    reset()
                }
            } catch {
                await MainActor.run { toastStore.show("Couldn't save the draft", type: .error) }
            }
        }
    }

    private func reset() {
        if audioPlayer.currentURL == vm.recordedFileURL { audioPlayer.pause() }
        vm.discard()
        importedName = nil
        friendsClip = nil
        friendsProblem = nil
        hashtagText = ""
        showHashtags = false
    }

    static func clock(_ seconds: TimeInterval) -> String {
        let total = max(0, Int(seconds.rounded(.down)))
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}
