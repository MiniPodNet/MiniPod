import SwiftUI
import UIKit

// MARK: - Report
// Pick a reason; the clip is hidden on this device at once (a reported person is blocked), and
// the report goes to Nostr as a NIP-56 event, which is public and signed. Emailing MiniPod is the
// private way, and works without an email app by copying the report.

struct MPReportTarget: Identifiable {
    let pubkey: String
    let name: String
    /// Nil when the person is reported rather than one clip.
    var eventId: String?
    var id: String { eventId ?? pubkey }
}

enum MPReportEmail {
    static let address = "info@minipod.net"

    /// Opens an email draft, or copies the report when there's no email app to open.
    @MainActor
    static func send(_ target: MPReportTarget, reason: String?, toastStore: ToastStore) {
        let subject = "Report: \(target.pubkey.prefix(16))"
        var lines = ["I would like to report this \(target.eventId == nil ? "user" : "clip").", ""]
        if let reason { lines.append("Reason: \(reason)") }
        lines.append("User pubkey: \(target.pubkey)")
        if let eventId = target.eventId { lines.append("Clip id: \(eventId)") }
        let body = lines.joined(separator: "\n")

        func copyInstead() {
            UIPasteboard.general.string = "To: \(address)\nSubject: \(subject)\n\n\(body)"
            toastStore.show("No email app. Report copied; send it to \(address)", type: .info)
        }
        var components = URLComponents()
        components.scheme = "mailto"
        components.path = address
        components.queryItems = [URLQueryItem(name: "subject", value: subject), URLQueryItem(name: "body", value: body)]
        guard let url = components.url else { copyInstead(); return }
        UIApplication.shared.open(url) { opened in if !opened { copyInstead() } }
    }
}

struct MPReportSheet: View {
    let target: MPReportTarget
    let relayPool: RelayPool
    /// Called once the clip is hidden or the person blocked.
    let onReported: () -> Void

    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var blockList: BlockList
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @State private var reason: NIP56.Reason?

    private var isClip: Bool { target.eventId != nil }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 14) {
                    VStack(spacing: 0) {
                        ForEach(NIP56.Reason.allCases) { option in
                            row(option)
                            if option != NIP56.Reason.allCases.last {
                                Rectangle().fill(palette.rim).frame(height: 1).padding(.leading, 14)
                            }
                        }
                    }
                    .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(palette.glassFill))
                    .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))

                    Text(note).font(.system(size: 14)).foregroundColor(palette.secondaryText)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 4)

                    Button(action: submit) {
                        Text(primaryTitle).font(.system(size: 17, weight: .bold))
                            .foregroundColor(reason == nil ? palette.secondaryText : palette.onAccent)
                            .frame(maxWidth: .infinity, minHeight: 52)
                            .background(Capsule().fill(reason == nil ? palette.idleButton : palette.accent))
                    }
                    .buttonStyle(.plain)
                    .disabled(reason == nil)

                    Button(action: email) {
                        Label("Email MiniPod privately", systemImage: "envelope")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(palette.text)
                            .frame(maxWidth: .infinity, minHeight: 46)
                            .mpGlassCapsule()
                    }
                    .buttonStyle(.plain)
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(isClip ? "Report clip" : "Report \(target.name)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Cancel") { dismiss() }.foregroundColor(palette.text)
                }
            }
        }
        .presentationDetents([.large])
    }

    private func row(_ option: NIP56.Reason) -> some View {
        Button { reason = option } label: {
            HStack {
                Text(option.title).font(.system(size: 16)).foregroundColor(palette.text)
                Spacer()
                Image(systemName: reason == option ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 20))
                    .foregroundColor(reason == option ? palette.accent : palette.secondaryText)
            }
            .padding(.horizontal, 14)
            .frame(minHeight: 50)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(reason == option ? .isSelected : [])
    }

    private var primaryTitle: String {
        guard keyManager.isLoggedIn else { return isClip ? "Hide clip" : "Block" }
        return isClip ? "Report and hide" : "Report and block"
    }

    private var note: String {
        let first = isClip ? "The clip is hidden for you straight away." : "This person is blocked for you straight away."
        guard keyManager.isLoggedIn else {
            return first + " You're signed out, so no report is published. You can email MiniPod instead."
        }
        return first + " The report is public on Nostr and shows your account. To keep it private, email MiniPod."
    }

    private func hide() {
        if let eventId = target.eventId { MPReportedClips.add(eventId) } else { blockList.block(target.pubkey) }
        onReported()
    }

    private func submit() {
        guard let reason else { return }
        let target = target, pool = relayPool, toasts = toastStore
        let signer = keyManager.isLoggedIn ? try? keyManager.makeSigner() : nil
        let wasLoggedIn = keyManager.isLoggedIn
        let done = isClip ? "hidden" : "blocked"
        hide()
        dismiss()
        guard wasLoggedIn else {
            toasts.show(isClip ? "Clip hidden" : "Blocked \(target.name)", type: .info)
            return
        }
        Task { @MainActor in
            var sent = false
            if let signer, let event = try? await NIP56.makeReport(
                pubkey: target.pubkey, eventId: target.eventId, reason: reason, signer: signer
            ) { sent = await pool.publishConfirmed(event: event) }
            toasts.show(sent ? "Reported and \(done)" : "It's \(done), but the report didn't reach any relay",
                        type: sent ? .success : .error)
        }
    }

    private func email() {
        hide()
        dismiss()
        MPReportEmail.send(target, reason: reason?.title, toastStore: toastStore)
    }
}
