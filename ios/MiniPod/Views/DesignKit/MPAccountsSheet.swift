import SwiftUI

// MARK: - Accounts
// Opened from the name on Profile, like other social apps: every account on this phone, a tick
// on the one in use, and "Add account" (a new one, or one you already have).

struct MPAccountsSheet: View {
    let relayPool: RelayPool
    let onAdd: () -> Void

    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @State private var profiles: [String: UserProfile] = [:]

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                Text("Accounts").font(.system(size: 18, weight: .bold)).foregroundColor(palette.text)
                Spacer()
                Button("Done") { dismiss() }
                    .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
            }
            .padding(.horizontal, 20).padding(.top, 22).padding(.bottom, 12)

            ScrollView(showsIndicators: false) {
                VStack(spacing: 0) {
                    ForEach(keyManager.accountPubkeys, id: \.self) { pubkey in
                        row(pubkey)
                        Rectangle().fill(palette.rim).frame(height: 1).padding(.leading, 70)
                    }
                    Button {
                        dismiss()
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { onAdd() }
                    } label: {
                        HStack(spacing: 14) {
                            Image(systemName: "plus")
                                .font(.system(size: 18, weight: .semibold))
                                .frame(width: 44, height: 44)
                                .background(Circle().fill(palette.glassFill))
                                .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
                            Text("Add account").font(.system(size: 16, weight: .medium))
                            Spacer()
                        }
                        .foregroundColor(palette.text)
                        .padding(.horizontal, 16)
                        .frame(minHeight: 64)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityHint("Create a new account or sign in to another one")
                }
            }
            Text("Accounts stay signed in on this phone until you sign out of them in Settings.")
                .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                .padding(.horizontal, 20).padding(.bottom, 16)
                .fixedSize(horizontal: false, vertical: true)
        }
        .background(palette.background.ignoresSafeArea())
        .presentationDetents([.medium, .large])
        .task(id: keyManager.accountPubkeys) {
            let loaded = await ProfileService(relayPool: relayPool).fetchProfiles(pubkeys: keyManager.accountPubkeys)
            for profile in loaded { profiles[profile.id] = profile }
        }
    }

    private func name(_ pubkey: String) -> String {
        if let p = profiles[pubkey] {
            if let d = p.displayName, !d.isEmpty { return d }
            if !p.username.isEmpty, p.username != NostrName.shortNpub(pubkey) { return p.username }
        }
        return NostrName.shortNpub(pubkey)
    }

    private func row(_ pubkey: String) -> some View {
        let current = pubkey == keyManager.publicKeyHex
        return Button {
            guard !current else { dismiss(); return }
            let who = name(pubkey)
            if keyManager.switchTo(pubkey) {
                FeedCache.shared.clearAll()
                toastStore.show("Switched to \(who)", type: .success)
                dismiss()
            } else {
                toastStore.show("Couldn't open that account. Sign in to it again with Add account", type: .error)
            }
        } label: {
            HStack(spacing: 14) {
                MPAvatar(name: name(pubkey), imageURL: profiles[pubkey]?.avatarUrl.flatMap(URL.init(string:)), size: 44)
                VStack(alignment: .leading, spacing: 2) {
                    Text(name(pubkey)).font(.system(size: 16, weight: .semibold)).lineLimit(1)
                    Text(NostrName.shortNpub(pubkey)).font(MPFont.meta).foregroundColor(palette.secondaryText).lineLimit(1)
                }
                Spacer()
                if current {
                    Image(systemName: "checkmark.circle.fill").font(.system(size: 22)).foregroundColor(palette.accent)
                }
            }
            .foregroundColor(palette.text)
            .padding(.horizontal, 16)
            .frame(minHeight: 64)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(current ? "\(name(pubkey)), in use" : "Switch to \(name(pubkey))")
        .accessibilityAddTraits(current ? .isSelected : [])
    }
}
