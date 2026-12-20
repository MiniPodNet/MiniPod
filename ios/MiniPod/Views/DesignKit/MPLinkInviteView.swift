import SwiftUI

/// An invite link opened in the app (minipod.net/i/…, docs/invites.md): who it's from, their voice
/// note, then Reply or Ask to join. Without an account the button makes one first.
struct MPLinkInviteView: View {
    struct Item: Identifiable { let link: InviteLink; var id: String { link.id } }

    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var store: PrivateChatStore
    @StateObject private var review = MPReviewPlayer()
    let link: InviteLink
    let signedIn: Bool
    let onReply: () -> Void
    let onJoin: () async -> Void
    let onGetStarted: () -> Void

    @State private var audio: URL?
    @State private var loading = false
    @State private var failed = false
    @State private var joining = false

    private var name: String? {
        let n = store.name(for: link.from)
        return n.hasPrefix("npub") ? nil : n.components(separatedBy: " ").first
    }
    private var title: String {
        let who = name ?? "Someone"
        if let group = link.group { return "\(who) invited you to “\(group.name)”" }
        return link.note != nil ? "\(who) sent you a voice note" : "\(who) invited you"
    }
    private var asked: Bool { link.group.map { store.asked[$0.id] != nil } ?? false }

    var body: some View {
        VStack(spacing: 16) {
            Capsule().fill(palette.secondaryText.opacity(0.35)).frame(width: 36, height: 5).padding(.top, 8)
            MPAvatar(name: store.name(for: link.from), imageURL: store.avatar(for: link.from), size: 76)
                .padding(.top, 8)
            Text(title).font(.system(size: 21, weight: .bold)).foregroundColor(palette.hiText)
                .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
            Text(link.group != nil ? "A private voice group. Only the people in it can hear it." : "Only you two can hear it.")
                .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            if link.note != nil { player }
            Spacer(minLength: 8)
            if link.from == store.myPubkey {
                Text("This is your own invite link. Send it to someone who isn't on MiniPod yet.")
                    .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            } else if !signedIn {
                mainButton(link.group != nil ? "Join" : "Reply with your voice", action: onGetStarted)
                Text("Free. No email, no phone number. You'll make a profile first.")
                    .font(.system(size: 13)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            } else if link.group != nil {
                if asked {
                    Text("You asked to join. You'll hear the group once they add you.")
                        .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                } else {
                    mainButton(joining ? "Asking…" : "Ask to join") {
                        joining = true
                        Task { await onJoin(); joining = false }
                    }
                    .disabled(joining)
                    Text(name.map { "\($0) gets your request and adds you." } ?? "They get your request and add you.")
                        .font(.system(size: 13)).foregroundColor(palette.secondaryText)
                }
            } else {
                mainButton(link.note != nil ? "Reply with your voice" : "Open the chat", action: onReply)
            }
        }
        .padding(.horizontal, 24).padding(.bottom, 24)
        .frame(maxWidth: 480)
        .frame(maxWidth: .infinity)
        .background(palette.background.ignoresSafeArea())
        .presentationDetents([.medium, .large])
        .task { await store.loadProfiles([link.from]) }
        .onDisappear { review.stop() }
    }

    private var player: some View {
        Button {
            if let audio { review.toggle(audio); return }
            loading = true
            Task {
                defer { loading = false }
                do { let url = try await store.linkAudio(link); audio = url; review.toggle(url) } catch { failed = true }
            }
        } label: {
            HStack(spacing: 12) {
                ZStack {
                    if loading { ProgressView().tint(palette.signal) } else {
                        Image(systemName: review.isPlaying ? "pause.fill" : "play.fill").foregroundColor(palette.signal)
                    }
                }
                .frame(width: 30)
                ProgressView(value: review.progress).tint(palette.signal)
                Text(MPRecordView.clock(TimeInterval(link.note?.duration ?? 0))).font(.system(size: 14, design: .monospaced))
                    .foregroundColor(palette.secondaryText)
            }
            .padding(.horizontal, 16).frame(height: 54)
            .background(Capsule().fill(palette.signal.opacity(0.1)))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(review.isPlaying ? "Pause" : "Play the voice note")
        .overlay(alignment: .bottom) {
            if failed {
                Text("This voice note couldn't be played. Ask for a new link.").font(.system(size: 13)).foregroundColor(palette.secondaryText)
                    .offset(y: 22)
            }
        }
    }

    private func mainButton(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).font(.system(size: 17, weight: .semibold)).foregroundColor(.white)
                .frame(maxWidth: .infinity).frame(height: 52)
                .background(Capsule().fill(palette.signal))
        }
        .buttonStyle(.plain)
    }
}
