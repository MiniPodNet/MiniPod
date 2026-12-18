import SwiftUI

// MARK: - Waiting for you
// MiniPicks clips to approve: listen, then Publish or Delete. Only the MiniPicks account sees this.

struct MPPicksView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var store: PrivateChatStore
    @ObservedObject var blockList: BlockList
    let relayPool: RelayPool
    let makeSigner: () throws -> PrivateSigner
    @EnvironmentObject private var toastStore: ToastStore
    @StateObject private var player = AudioPlayer()
    @State private var loadingId: String?
    @State private var playingId: String?
    @State private var publishingId: String?
    @State private var problems: [String: String] = [:]
    @State private var askPublish: NIP17.Message?
    @State private var askDelete: NIP17.Message?

    var body: some View {
        let waiting = store.waitingPicks(blocked: blockList.blockedPubkeys)
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 12) {
                    Text(waiting.isEmpty ? "Nothing is waiting. New clips show up here before they're public."
                                         : "Only you can hear these. Nothing is public until you tap Publish.")
                        .font(.system(size: 14.5)).foregroundColor(palette.secondaryText)
                        .padding(.horizontal, 6)
                    ForEach(waiting) { row($0) }
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Waiting for you")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { Button("Done") { dismiss() }.foregroundColor(palette.text) }
            }
        }
        .onDisappear { player.pause() }
        .task { await store.dropPublishedPicks(relayPool: relayPool) }
        .alert("Publish to everyone?", isPresented: asking($askPublish), presenting: askPublish) { message in
            Button("Publish") { publish(message) }
            Button("Cancel", role: .cancel) {}
        } message: { Text("“\(title($0))” goes on MiniPicks, where anyone can play and share it.") }
        .alert("Delete this clip?", isPresented: asking($askDelete), presenting: askDelete) { message in
            Button("Delete", role: .destructive) { stop(message); store.deletePick(message) }
            Button("Cancel", role: .cancel) {}
        } message: { Text("“\(title($0))” won't be published. You can't get it back here.") }
    }

    private func asking(_ item: Binding<NIP17.Message?>) -> Binding<Bool> {
        Binding(get: { item.wrappedValue != nil }, set: { if !$0 { item.wrappedValue = nil } })
    }

    private func title(_ message: NIP17.Message) -> String {
        message.title.flatMap { $0.isEmpty ? nil : $0 } ?? "Voice note"
    }

    private func row(_ message: NIP17.Message) -> some View {
        let isPlaying = playingId == message.id && player.state == .playing
        let seconds = message.file?.durationSeconds ?? 0
        return VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 12) {
                Button { play(message) } label: {
                    Group {
                        if loadingId == message.id { ProgressView().scaleEffect(0.8) }
                        else { Image(systemName: isPlaying ? "pause.fill" : "play.fill").font(.system(size: 17)) }
                    }
                    .foregroundColor(palette.text)
                    .frame(width: 48, height: 48)
                    .background(Circle().fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
                    .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(isPlaying ? "Pause" : "Play \(title(message))")
                VStack(alignment: .leading, spacing: 3) {
                    Text(title(message)).font(.system(size: 17, weight: .semibold)).foregroundColor(palette.hiText)
                        .fixedSize(horizontal: false, vertical: true)
                    Text("\(seconds / 60):" + String(format: "%02d", seconds % 60) + " · " + message.age)
                        .font(.system(size: 13.5)).monospacedDigit().foregroundColor(palette.secondaryText)
                }
                Spacer(minLength: 0)
            }
            if let summary = message.pick?.summary, !summary.isEmpty {
                Text(summary).font(.system(size: 14.5)).foregroundColor(palette.text).fixedSize(horizontal: false, vertical: true)
            }
            if let hashtags = message.pick?.hashtags, !hashtags.isEmpty {
                Text(hashtags.map { "#" + $0 }.joined(separator: "  ")).font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
            }
            if let problem = problems[message.id] {
                Text(problem).font(.system(size: 13.5)).foregroundColor(Color(hex: 0xFF8A80))
            }
            HStack(spacing: 8) {
                button(publishingId == message.id ? "Publishing…" : "Publish", primary: true) { askPublish = message }
                button("Delete") { askDelete = message }
            }
            .disabled(publishingId != nil)
            .opacity(publishingId != nil && publishingId != message.id ? 0.5 : 1)
        }
        .padding(14)
        .background(MPCardBackground())
    }

    private func button(_ text: String, primary: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(text).font(.system(size: 16, weight: .semibold))
                .foregroundColor(primary ? palette.onSignal : palette.text)
                .frame(maxWidth: .infinity).frame(height: 46)
                .background(RoundedRectangle(cornerRadius: 23).fill(primary ? palette.signal : palette.idleButton.opacity(0.25)))
        }
        .buttonStyle(.plain)
    }

    private func play(_ message: NIP17.Message) {
        if playingId == message.id, player.state == .playing || player.state == .paused { player.togglePlayPause(); return }
        loadingId = message.id
        problems[message.id] = nil
        Task {
            defer { if loadingId == message.id { loadingId = nil } }
            do {
                let url = try await store.audioFile(for: message)
                // Another clip was tapped while this one was loading.
                guard loadingId == message.id else { return }
                playingId = message.id
                player.load(url: url)
            } catch { problems[message.id] = "This clip couldn't be played. Check your connection and try again." }
        }
    }

    private func stop(_ message: NIP17.Message) {
        if loadingId == message.id { loadingId = nil }
        if playingId == message.id { player.pause(); playingId = nil }
    }

    private func publish(_ message: NIP17.Message) {
        guard publishingId == nil else { return }
        publishingId = message.id
        problems[message.id] = nil
        Task {
            defer { publishingId = nil }
            do {
                try await store.publishPick(message, signer: try makeSigner(), relayPool: relayPool)
                stop(message)
                toastStore.show("Published on MiniPicks", type: .success)
            } catch { problems[message.id] = "Not published. " + error.localizedDescription }
        }
    }
}
