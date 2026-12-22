import CoreImage.CIFilterBuiltins
import SwiftUI

/// A private link opened in the app (minipod.net/n/… or /g/…, docs/invites.md): who it's from, their
/// voice note, then Reply or Ask to join. Without an account the note is locked, and the button makes one.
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
        return n.hasPrefix("npub") || n.hasPrefix("New person …") ? nil : n.components(separatedBy: " ").first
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
            if link.note != nil { if signedIn { player } else { locked } }
            Spacer(minLength: 8)
            if link.from == store.myPubkey {
                Text("This is your own invite link. Send it to someone who isn't on MiniPod yet.")
                    .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            } else if !signedIn {
                mainButton(link.group != nil ? "Join MiniPod to talk" : "Join MiniPod to listen", action: onGetStarted)
                Text("Free. No email, no phone number.\nOnly join if you know who sent you this.")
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

    private var locked: some View {
        HStack(spacing: 12) {
            Image(systemName: "lock.fill").foregroundColor(palette.signal).frame(width: 30)
            ProgressView(value: 0).tint(palette.signal)
            Text(MPRecordView.clock(TimeInterval(link.note?.duration ?? 0))).font(.system(size: 14, design: .monospaced))
                .foregroundColor(palette.secondaryText)
        }
        .padding(.horizontal, 16).frame(height: 54)
        .background(Capsule().fill(palette.signal.opacity(0.1)))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Locked voice note, \(link.note?.duration ?? 0) seconds")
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

/// "Share with family": your own link, ready to send or show as a code to someone next to you.
struct MPShareMeView: View {
    let pubkey: String
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @State private var link: URL?
    @State private var copied = false

    var body: some View {
        VStack(spacing: 14) {
            Text("Share with family and friends").font(.system(size: 21, weight: .bold)).foregroundColor(palette.hiText)
                .multilineTextAlignment(.center).accessibilityAddTraits(.isHeader)
            Text("They tap your link, join MiniPod, and land in a chat with you.")
                .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            Group {
                if let link, let code = Self.qr(link.absoluteString) {
                    Image(uiImage: code).interpolation(.none).resizable().scaledToFit().padding(12)
                        .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(.white))
                        .accessibilityLabel("A code that opens your MiniPod link")
                } else { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity) }
            }
            .frame(width: 230, height: 230)
            if let link {
                Text(link.absoluteString.replacingOccurrences(of: "https://", with: "")).font(.system(size: 15, weight: .semibold))
                    .foregroundColor(palette.hiText).lineLimit(2).multilineTextAlignment(.center)
            }
            Button {
                guard let link else { return }
                ShareSheet.present(UIActivityViewController(activityItems: ["I'm on MiniPod. Come and hear my voice: \(link.absoluteString)"], applicationActivities: nil))
            } label: {
                Label("Share link", systemImage: "square.and.arrow.up").font(.system(size: 17, weight: .semibold)).foregroundColor(palette.onSignal)
                    .frame(maxWidth: .infinity, minHeight: 52).background(Capsule().fill(palette.signal))
            }
            .disabled(link == nil)
            Button {
                UIPasteboard.general.url = link
                copied = true
            } label: {
                Label(copied ? "Copied" : "Copy link", systemImage: copied ? "checkmark" : "doc.on.doc").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                    .frame(maxWidth: .infinity, minHeight: 48).mpGlassCapsule()
            }
            .disabled(link == nil)
            Text("This link is public, like your profile. Your chats and groups stay private.")
                .font(.system(size: 13)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
        }
        .buttonStyle(.plain)
        .padding(24)
        .frame(maxWidth: 480)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(palette.background.ignoresSafeArea())
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        .task { link = await ShortLinks.person(pubkey) }
    }

    private static func qr(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "L"
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)),
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }
}
