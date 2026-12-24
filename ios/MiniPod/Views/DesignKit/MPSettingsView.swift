import SwiftUI
import UIKit

// MARK: - Settings
// Settings in the look: glass groups on the theme's background. Theme, account, relays,
// and legal. Keys and Wallet still open their current pages.

struct MPSettingsView: View {
    @ObservedObject private var push = PushNotifications.shared
    @ObservedObject private var handsFree = HandsFree.shared
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var relayPool: RelayPool
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var blockList: BlockList
    @EnvironmentObject private var draftStore: DraftStore
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss

    @AppStorage(MPStyleSetting.key) private var styleRaw = MPStyle.dark.rawValue
    @State private var confirmSignOut = false
    @State private var confirmDelete = false

    /// An account made here whose key is only on this device.
    private var needsBackup: Bool {
        keyManager.loginMethod == .generated && !KeyBackup.isBackedUp(keyManager.publicKeyNpub)
    }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 8) {
                    section("Theme") {
                        HStack(spacing: 8) {
                            ForEach(MPStyle.allCases) { style in
                                Button { styleRaw = style.rawValue } label: {
                                    VStack(spacing: 6) {
                                        Circle()
                                            .fill(style.palette.accent)
                                            .frame(width: 26, height: 26)
                                            .overlay(Circle().strokeBorder(style.palette.background, lineWidth: 5))
                                            .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
                                        Text(style.displayName).font(.system(size: 13, weight: .medium))
                                    }
                                    .foregroundColor(palette.text)
                                    .frame(maxWidth: .infinity, minHeight: 70)
                                    .background(RoundedRectangle(cornerRadius: 16, style: .continuous)
                                        .fill(styleRaw == style.rawValue ? palette.glassSelected : .clear))
                                    .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous)
                                        .strokeBorder(styleRaw == style.rawValue ? palette.playingRim : .clear, lineWidth: 1))
                                }
                                .buttonStyle(.plain)
                                .accessibilityAddTraits(styleRaw == style.rawValue ? .isSelected : [])
                            }
                        }
                        .padding(8)
                    }

                    if keyManager.isLoggedIn {
                        section("Account") {
                            nav("key", "Account key", value: needsBackup ? "Not backed up" : short(keyManager.publicKeyNpub)) { MPKeysView(relayPool: relayPool) }
                            divider
                            nav("bolt", "Wallet", value: walletValue) { MPWalletView(relayPool: relayPool) }
                            divider
                            row("rectangle.portrait.and.arrow.right", "Sign out") { confirmSignOut = true }
                            divider
                            row("trash", "Delete account from this device", destructive: true) { confirmDelete = true }
                        }
                    }

                    if keyManager.isLoggedIn {
                        section("Notifications") {
                            Button {
                                if push.enabled { push.turnOff() }
                                else {
                                    Task {
                                        if !(await push.turnOn()), let url = URL(string: UIApplication.openSettingsURLString) {
                                            await UIApplication.shared.open(url)   // iPhone Settings has them off
                                        }
                                    }
                                }
                            } label: {
                                HStack(spacing: 12) {
                                    icon("bell")
                                    Text("New private and group notes").font(.system(size: 16))
                                    Spacer()
                                    MPToggleKnob(isOn: push.enabled)
                                }
                                .foregroundColor(palette.text)
                                .padding(.horizontal, 14)
                                .frame(minHeight: 52)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityAddTraits(push.enabled ? .isSelected : [])
                        }
                        Text(MPPushText.footnote)
                            .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                            .padding(.horizontal, 8).padding(.top, -4)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    section("Ask") {
                        if keyManager.isLoggedIn {
                            nav("waveform.circle", "Memory and instructions") { MPTalkMemoryView() }
                            divider
                        }
                        Button {
                            if handsFree.isOn { handsFree.turnOff() }
                            else { Task { if let problem = await handsFree.turnOn() { toastStore.show(problem, type: .error) } } }
                        } label: {
                            HStack(spacing: 12) {
                                icon("mic")
                                Text("Hands-free").font(.system(size: 16))
                                Spacer()
                                MPToggleKnob(isOn: handsFree.isOn)
                            }
                            .foregroundColor(palette.text)
                            .padding(.horizontal, 14)
                            .frame(minHeight: 52)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(handsFree.isOn ? .isSelected : [])
                    }
                    Text("Say “Hey MiniPod”, then: play, stop, next, go back, or play my messages. Your phone listens by itself: nothing is saved or sent. It only listens while MiniPod is on screen, and it's off again next time you open the app.")
                        .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                        .padding(.horizontal, 8).padding(.top, -4)
                        .fixedSize(horizontal: false, vertical: true)

                    // Only once someone is blocked.
                    if !blockList.blockedPubkeys.isEmpty {
                        section("Safety") {
                            nav("nosign", "Blocked people", value: "\(blockList.blockedPubkeys.count)") {
                                MPBlockedView(relayPool: relayPool)
                            }
                        }
                    }

                    section("Network") {
                        nav("antenna.radiowaves.left.and.right", "Connection", value: relaySummary) { MPRelaysView() }
                    }

                    section("About") {
                        nav("info.circle", "About MiniPod") { MPAboutView(showsDone: false).navigationTitle("About").navigationBarTitleDisplayMode(.inline) }
                    }

                    section("Legal") {
                        nav("doc.text", "Terms of Service") { LegalView(document: .terms) }
                        divider
                        nav("hand.raised", "Privacy Policy") { LegalView(document: .privacy) }
                        divider
                        nav("shield", "Community Guidelines") { LegalView(document: .community) }
                    }

                }
                .padding(.horizontal, 16)
                .padding(.bottom, 30)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }.font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                }
            }
        }
        .tint(palette.text)
        .confirmationDialog("Sign out?", isPresented: $confirmSignOut, titleVisibility: .visible) {
            Button("Sign out") { signOut(deletingChats: false) }
            Button("Sign out and delete chats", role: .destructive) { signOut(deletingChats: true) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text((keyManager.loginMethod == .bunker
                 ? "You can sign back in with your remote signer."
                 : KeyBackup.contains(keyManager.publicKeyNpub)
                 ? "Your key is removed from this device. Your iCloud Keychain copy stays, so you can come back in one tap."
                 : needsBackup
                 ? "You haven't backed up your key. It will be removed from this device, and without a copy this account is lost for good. Open Account key first."
                 : "Your private key will be removed from this device. Make sure you still have your copy, or you won't be able to sign back in.")
                 + " Your chats and drafts stay on this phone unless you delete them too. Some private chats are only kept here and can't come back once deleted.")
        }
        .confirmationDialog("Delete account from this device?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete all data and sign out", role: .destructive) {
                Task {
                    let complete = await LocalDataEraser.eraseAll(settings: settings, blockList: blockList, draftStore: draftStore,
                                                                  keyManager: keyManager, relayPool: relayPool)
                    toastStore.show(complete ? "Account deleted from this device"
                                    : "Account deleted, but some of it couldn't be removed from this phone yet. MiniPod finishes the next time it opens.",
                                    type: complete ? .info : .error)
                    dismiss()
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("This permanently removes your keys and all local data from this device, including any old eCash balance you haven't recovered. Your Nostr profile on public relays is not affected, and neither is an iCloud Keychain copy (turn that off first in Account key).")
        }
    }

    private func signOut(deletingChats: Bool) {
        let account = keyManager.publicKeyHex
        settings.clearPrivateAccountData()
        FeedCache.shared.clearAll()
        let switched = keyManager.logout()
        let keysLeft = keyManager.keysLeftBehind
        let draftsGone = deletingChats ? draftStore.forget(account: account) : true
        Task {
            let deleted = (deletingChats ? await LocalDataEraser.forget(account) : true) && draftsGone
            toastStore.show(keysLeft ? "Signed out, but this phone wouldn't delete the key yet. MiniPod finishes deleting it the next time it opens."
                            : !deleted ? "Signed out, but some chats or drafts couldn't be deleted yet"
                            : switched ? "Signed out. Switched to your other account" : "Signed out", type: deleted && !keysLeft ? .info : .error)
            dismiss()
        }
    }

    // MARK: Values

    private var walletValue: String {
        if settings.isWalletConnected { return "Connected" }
        let address = settings.lightningAddress.trimmingCharacters(in: .whitespaces)
        return address.isEmpty ? "Not connected" : address
    }

    private var relaySummary: String {
        let connected = settings.activeRelays.filter { relayPool.relayStatusByURL[$0] == true }.count
        return connected == 0 ? "Offline" : "Connected · \(connected) of \(settings.activeRelays.count) servers"
    }

    private func short(_ npub: String) -> String {
        npub.count > 16 ? npub.prefix(10) + "…" + npub.suffix(4) : npub
    }

    // MARK: Building blocks

    private func section<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title.uppercased())
                .font(MPFont.sectionHeader)
                .tracking(0.5)
                .foregroundColor(palette.secondaryText)
                .padding(.horizontal, 6)
                .padding(.top, 14)
                .accessibilityAddTraits(.isHeader)
            VStack(spacing: 0) { content() }
                .background(RoundedRectangle(cornerRadius: 22, style: .continuous)
                    .fill(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom)))
                .overlay(RoundedRectangle(cornerRadius: 22, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
        }
    }

    private var divider: some View {
        Rectangle().fill(palette.rim).frame(height: 1).padding(.leading, 52)
    }

    private func icon(_ name: String, destructive: Bool = false) -> some View {
        Image(systemName: name)
            .font(.system(size: 16))
            .foregroundColor(destructive ? Color(hex: 0xFF8A80) : palette.icon)
            .frame(width: 26)
    }

    private func nav<Destination: View>(_ image: String, _ title: String, value: String = "",
                                        @ViewBuilder destination: @escaping () -> Destination) -> some View {
        NavigationLink(destination: destination()) {
            HStack(spacing: 12) {
                icon(image)
                Text(title).font(.system(size: 16))
                Spacer(minLength: 8)
                if !value.isEmpty {
                    Text(value).font(.system(size: 14)).foregroundColor(palette.secondaryText).lineLimit(1)
                }
                Image(systemName: "chevron.right").font(.system(size: 13, weight: .semibold)).foregroundColor(palette.secondaryText)
            }
            .foregroundColor(palette.text)
            .padding(.horizontal, 14)
            .frame(minHeight: 52)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func row(_ image: String, _ title: String, destructive: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                icon(image, destructive: destructive)
                Text(title).font(.system(size: 16))
                Spacer()
            }
            .foregroundColor(destructive ? Color(hex: 0xFF8A80) : palette.text)
            .padding(.horizontal, 14)
            .frame(minHeight: 52)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Talk memory

/// What Talk knows about the person, in their hands: their instructions, what it remembers, an off
/// switch and a way to forget everything.
struct MPTalkMemoryView: View {
    @Environment(\.mpPalette) private var palette
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var relayPool: RelayPool
    @EnvironmentObject private var toastStore: ToastStore
    @ObservedObject private var store = TalkMemory.shared
    @State private var instructions = ""
    @State private var memory = ""
    @State private var remember = true
    @State private var voice = TalkVoice.aoede
    @State private var style = TalkStyle.natural
    @State private var confirmForget = false

    private var changed: Bool {
        instructions != store.data.instructions || memory != store.data.memory || remember != store.data.remember
            || voice != store.data.voice || style != store.data.style
    }

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 10) {
                heading("Instructions", "How Ask should answer you. For example: keep answers short, reply in Spanish, call me Sam.")
                editor($instructions, placeholder: "Your instructions", minHeight: 110)

                heading("Voice", "How Ask sounds. You can also just ask it to change.")
                choice("Voice", voice.label) {
                    Picker("Voice", selection: $voice) { ForEach(TalkVoice.allCases) { Text($0.label).tag($0) } }
                }
                choice("Style", style.label) {
                    Picker("Style", selection: $style) { ForEach(TalkStyle.allCases) { Text($0.label).tag($0) } }
                }

                Button { remember.toggle() } label: {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Remember things about me").font(.system(size: 16))
                            Text("Ask notes your lasting interests and what you ask it to remember.")
                                .font(.system(size: 13)).foregroundColor(palette.secondaryText)
                        }
                        Spacer()
                        MPToggleKnob(isOn: remember)
                    }
                    .foregroundColor(palette.text)
                    .padding(14)
                    .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(palette.glassFill))
                    .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .padding(.top, 8)
                .accessibilityAddTraits(remember ? .isSelected : [])

                heading("What Ask remembers", "Change or remove anything. Ask adds to this while you talk.")
                editor($memory, placeholder: "Nothing yet", minHeight: 170)

                Button(action: save) {
                    Text("Save").font(.system(size: 16, weight: .semibold))
                        .foregroundColor(changed ? Color.black : palette.secondaryText)
                        .frame(maxWidth: .infinity, minHeight: 50)
                        .background(Capsule().fill(changed ? Color.white : palette.glassFill))
                }
                .buttonStyle(.plain)
                .disabled(!changed)
                .padding(.top, 10)

                Button { confirmForget = true } label: {
                    Text("Forget everything").font(.system(size: 16))
                        .foregroundColor(Color(hex: 0xFF8A80))
                        .frame(maxWidth: .infinity, minHeight: 46)
                }
                .buttonStyle(.plain)

                Text("Kept on this phone and on your relays, encrypted there so only your key can read it. It never goes to MiniPod's server. While you talk, your phone sends it straight to Google Gemini.")
                    .font(.system(size: 13))
                    .foregroundColor(palette.secondaryText)
                    .padding(.top, 6)
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Ask")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            store.load(for: keyManager.publicKeyHex)
            fill()
            await store.sync(signer: try? keyManager.makePrivateSigner(), pool: relayPool)
            fill()
        }
        .alert("Forget everything?", isPresented: $confirmForget) {
            Button("Cancel", role: .cancel) {}
            Button("Forget", role: .destructive) {
                memory = ""
                instructions = ""
                save()
            }
        } message: {
            Text("Ask forgets what it remembers about you and your instructions on this device now, and on your other devices once they next open Ask.")
        }
    }

    private func fill() {
        instructions = store.data.instructions
        memory = store.data.memory
        remember = store.data.remember
        voice = store.data.voice
        style = store.data.style
    }

    private func save() {
        var data = store.data
        data.instructions = String(instructions.prefix(2000))
        data.memory = String(memory.prefix(3000))
        data.remember = remember
        data.voice = voice
        data.style = style
        store.save(data, signer: try? keyManager.makePrivateSigner(), pool: relayPool)
        fill()
        toastStore.show("Saved", type: .success)
    }

    private func choice<Options: View>(_ title: String, _ value: String, @ViewBuilder options: @escaping () -> Options) -> some View {
        Menu { options() } label: {
            HStack(spacing: 8) {
                Text(title).font(.system(size: 16)).foregroundColor(palette.text)
                Spacer()
                Text(value).font(.system(size: 16)).foregroundColor(palette.secondaryText)
                Image(systemName: "chevron.up.chevron.down").font(.system(size: 12)).foregroundColor(palette.secondaryText)
            }
            .padding(14)
            .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(palette.glassFill))
            .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .accessibilityLabel("\(title): \(value)")
    }

    private func heading(_ title: String, _ detail: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title).font(.system(size: 17, weight: .semibold)).foregroundColor(palette.text)
                .accessibilityAddTraits(.isHeader)
            Text(detail).font(.system(size: 13)).foregroundColor(palette.secondaryText)
        }
        .padding(.top, 12)
    }

    private func editor(_ text: Binding<String>, placeholder: String, minHeight: CGFloat) -> some View {
        ZStack(alignment: .topLeading) {
            if text.wrappedValue.isEmpty {
                Text(placeholder).font(.system(size: 15)).foregroundColor(palette.secondaryText)
                    .padding(.horizontal, 14).padding(.vertical, 12)
                    .accessibilityHidden(true)
            }
            TextEditor(text: text)
                .font(.system(size: 15))
                .foregroundColor(palette.text)
                .scrollContentBackground(.hidden)
                .padding(.horizontal, 9).padding(.vertical, 4)
                .frame(minHeight: minHeight)
                .accessibilityLabel(placeholder)
        }
        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.glassFill))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
    }
}

// MARK: - Relays

/// The relay list in the look: status, remove, add, and reset to the defaults.
struct MPRelaysView: View {
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var relayPool: RelayPool
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @State private var newRelay = ""

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 12) {
                Text("Your clips are sent to every relay here and read from all of them, so no single relay holds everything.")
                    .font(.system(size: 14.5))
                    .foregroundColor(palette.secondaryText)
                    .padding(.horizontal, 4)

                VStack(spacing: 0) {
                    ForEach(Array(settings.relays.enumerated()), id: \.element) { index, url in
                        if index > 0 { Rectangle().fill(palette.rim).frame(height: 1).padding(.leading, 38) }
                        HStack(spacing: 12) {
                            Circle()
                                .fill(relayPool.relayStatusByURL[url] == true ? Color(hex: 0x34C759) : palette.secondaryText.opacity(0.5))
                                .frame(width: 10, height: 10)
                                .accessibilityHidden(true)
                            Text(url.replacingOccurrences(of: "wss://", with: ""))
                                .font(.system(size: 15.5))
                                .foregroundColor(palette.text)
                                .lineLimit(1)
                            Spacer()
                            Button {
                                settings.removeRelay(url)
                            } label: {
                                Image(systemName: "minus.circle").font(.system(size: 18)).foregroundColor(palette.secondaryText)
                                    .frame(width: 40, height: 40)
                            }
                            .buttonStyle(.plain)
                            .disabled(settings.relays.count <= 1)
                            .accessibilityLabel("Remove \(url)")
                        }
                        .padding(.leading, 16)
                        .padding(.trailing, 6)
                        .frame(minHeight: 50)
                        .accessibilityElement(children: .contain)
                        .accessibilityValue(relayPool.relayStatusByURL[url] == true ? "Connected" : "Not connected")
                    }
                }
                .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(palette.glassFill))
                .overlay(RoundedRectangle(cornerRadius: 22, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))

                HStack(spacing: 8) {
                    TextField("", text: $newRelay, prompt: Text("wss://relay.example.com").foregroundColor(palette.secondaryText))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                        .font(.system(size: 16))
                        .foregroundColor(palette.text)
                        .padding(.horizontal, 14)
                        .frame(height: 48)
                        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.glassFill))
                        .accessibilityLabel("Relay address")
                    Button("Add") {
                        let before = settings.relays.count
                        settings.addRelay(newRelay)
                        if settings.relays.count > before { newRelay = "" } else {
                            toastStore.show("That isn't a relay address that can be added", type: .error)
                        }
                    }
                    .font(.system(size: 16, weight: .bold))
                    .foregroundColor(palette.onAccent)
                    .padding(.horizontal, 18)
                    .frame(height: 48)
                    .background(Capsule().fill(palette.accent))
                }

                Button("Reset to MiniPod defaults") { settings.relays = DefaultRelays.urls }
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundColor(palette.text)
                    .frame(maxWidth: .infinity, minHeight: 46)
            }
            .padding(16)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Servers")
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - Shared page pieces

private struct MPPanel<Content: View>: View {
    @Environment(\.mpPalette) private var palette
    @ViewBuilder var content: () -> Content

    var body: some View {
        VStack(alignment: .leading, spacing: 12) { content() }
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 22, style: .continuous)
                .fill(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom)))
            .overlay(RoundedRectangle(cornerRadius: 22, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
    }
}

struct MPWideButton: View {
    @Environment(\.mpPalette) private var palette
    let title: String
    var icon: String?
    var primary = false
    var destructive = false
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 8) {
                if let icon { Image(systemName: icon).font(.system(size: 15, weight: .semibold)) }
                Text(title).font(.system(size: 16, weight: .semibold))
            }
            .foregroundColor(primary ? palette.onAccent : (destructive ? Color(hex: 0xFF8A80) : palette.text))
            .frame(maxWidth: .infinity, minHeight: 48)
            .background(Capsule().fill(primary ? palette.accent : palette.glassFill))
            .overlay(Capsule().strokeBorder(primary ? .clear : palette.rim, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Keys

struct MPKeysView: View {
    let relayPool: RelayPool
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @State private var revealed = false
    @State private var showBackup = false
    @State private var inICloud = false
    @State private var confirmRemoveICloud = false

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 14) {
                if keyManager.nsecString != nil {
                    MPPanel {
                        label("Backup", "Your key is your account, and there's no password reset. Keep a copy.")
                        Toggle(isOn: Binding(get: { inICloud }, set: { $0 ? saveToICloud() : (confirmRemoveICloud = true) })) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("iCloud Keychain").font(.system(size: 16, weight: .medium)).foregroundColor(palette.text)
                                Text("Encrypted end to end by Apple, for your devices only.")
                                    .font(.system(size: 13)).foregroundColor(palette.secondaryText)
                            }
                        }
                        .tint(palette.accent)
                        MPWideButton(title: "Make an encrypted backup", icon: "lock.doc") {
                            BiometricGate.authenticate(reason: "Back up your MiniPod account") { showBackup = true }
                        }
                    }
                }
                MPPanel {
                    label("Public key", "Share this so people can find and follow you.")
                    keyText(keyManager.publicKeyNpub)
                    MPWideButton(title: "Copy public key", icon: "doc.on.doc") {
                        UIPasteboard.general.string = keyManager.publicKeyNpub
                        toastStore.show("Public key copied", type: .success)
                    }
                }
                MPPanel {
                    label("Private key", "Anyone with this key can post as you. Never share it.")
                    if let nsec = keyManager.nsecString {
                        keyText(revealed ? nsec : String(repeating: "•", count: 48), dim: !revealed)
                        MPWideButton(title: revealed ? "Hide" : "Reveal private key", icon: revealed ? "eye.slash" : "eye") {
                            if revealed { revealed = false } else {
                                BiometricGate.authenticate(reason: "Show your private key") { revealed = true }
                            }
                        }
                        if revealed {
                            MPWideButton(title: "Copy private key", icon: "doc.on.doc", destructive: true) {
                                // Clears itself after 2 minutes and never syncs to other devices.
                                UIPasteboard.general.setItems([["public.utf8-plain-text": nsec]],
                                                              options: [.expirationDate: Date(timeIntervalSinceNow: 120), .localOnly: true])
                                KeyBackup.markCopied(keyManager.publicKeyNpub)
                                toastStore.show("Private key copied. It clears in 2 minutes", type: .info)
                            }
                        }
                    } else {
                        Text("Your private key is held by your remote signer, not on this device.")
                            .font(.system(size: 15)).foregroundColor(palette.secondaryText)
                    }
                }
            }
            .padding(16)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Account key")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { inICloud = KeyBackup.contains(keyManager.publicKeyNpub) }
        .onDisappear { revealed = false }
        .sheet(isPresented: $showBackup) {
            MPEncryptedBackupView()
                .environmentObject(keyManager)
                .environmentObject(toastStore)
                .environment(\.mpPalette, palette)
        }
        .confirmationDialog("Remove the iCloud Keychain copy?", isPresented: $confirmRemoveICloud, titleVisibility: .visible) {
            Button("Remove", role: .destructive) {
                do {
                    try KeyBackup.remove(keyManager.publicKeyNpub)
                    inICloud = false
                    toastStore.show("Removed from iCloud Keychain", type: .info)
                } catch { toastStore.show(error.localizedDescription, type: .error) }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("It's removed from all your devices. Your account stays signed in on this one.")
        }
    }

    private func saveToICloud() {
        guard let nsec = keyManager.nsecString else { return }
        let npub = keyManager.publicKeyNpub, hex = keyManager.publicKeyHex
        do {
            try KeyBackup.save(nsec: nsec, npub: npub, name: "")
            inICloud = true
            toastStore.show("Saved to iCloud Keychain", type: .success)
        } catch {
            toastStore.show(error.localizedDescription, type: .error)
            return
        }
        // The name makes it easy to recognise on the sign-in screen.
        Task {
            guard let name = await ProfileService(relayPool: relayPool).fetchProfile(pubkey: hex)?.displayUsername,
                  KeyBackup.contains(npub) else { return }
            try? KeyBackup.save(nsec: nsec, npub: npub, name: name)
        }
    }

    private func label(_ title: String, _ detail: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title).font(.system(size: 17, weight: .bold)).foregroundColor(palette.text)
            Text(detail).font(.system(size: 14)).foregroundColor(palette.secondaryText)
        }
    }

    private func keyText(_ text: String, dim: Bool = false) -> some View {
        Text(text)
            .font(.system(size: 13, design: .monospaced))
            .foregroundColor(dim ? palette.secondaryText : palette.text)
            .textSelection(.disabled)
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.glassFill))
            .accessibilityLabel(dim ? "Hidden" : text)
    }
}

// MARK: - Wallet

struct MPWalletView: View {
    let relayPool: RelayPool
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @State private var uri = ""
    @State private var address = ""
    @State private var savingAddress = false

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 14) {
                MPPanel {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Send tips").font(.system(size: 17, weight: .bold)).foregroundColor(palette.text)
                        Text("Connect a Lightning wallet with Nostr Wallet Connect (Alby, Primal, Coinos and others) to zap clips.")
                            .font(.system(size: 14)).foregroundColor(palette.secondaryText)
                    }
                    if settings.isWalletConnected {
                        HStack(spacing: 10) {
                            Circle().fill(Color(hex: 0x34C759)).frame(width: 10, height: 10)
                            Text("Wallet connected").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                        }
                        MPWideButton(title: "Disconnect", icon: "xmark", destructive: true) {
                            settings.disconnectWallet()
                            toastStore.show("Wallet disconnected", type: .info)
                        }
                    } else {
                        field("nostr+walletconnect://…", text: $uri)
                        HStack(spacing: 8) {
                            MPWideButton(title: "Paste", icon: "doc.on.clipboard") { uri = UIPasteboard.general.string ?? "" }
                            MPWideButton(title: "Connect", primary: true) { connect() }
                        }
                    }
                }
                MPPanel {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Receive tips").font(.system(size: 17, weight: .bold)).foregroundColor(palette.text)
                        Text("Your Lightning address, shown on your profile so listeners can zap you.")
                            .font(.system(size: 14)).foregroundColor(palette.secondaryText)
                    }
                    field("you@wallet.com", text: $address)
                    MPWideButton(title: savingAddress ? "Saving…" : "Save address", primary: true) { saveAddress() }
                        .disabled(savingAddress)
                }
                if !LegacyEcashRecovery.balances().isEmpty {
                    NavigationLink { LegacyEcashRecoveryView() } label: {
                        HStack {
                            Text("Recover old eCash balance").font(.system(size: 16, weight: .semibold))
                            Spacer()
                            Image(systemName: "chevron.right").font(.system(size: 13, weight: .semibold))
                        }
                        .foregroundColor(palette.text)
                        .padding(.horizontal, 16)
                        .frame(minHeight: 52)
                        .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(palette.glassFill))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(16)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Wallet")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { address = settings.lightningAddress }
    }

    private func field(_ placeholder: String, text: Binding<String>) -> some View {
        TextField("", text: text, prompt: Text(placeholder).foregroundColor(palette.secondaryText))
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .font(.system(size: 15))
            .foregroundColor(palette.text)
            .padding(.horizontal, 14)
            .frame(height: 48)
            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.glassFill))
            .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
    }

    /// Puts the address on the public profile (kind 0), where zap senders look for it.
    private func saveAddress() {
        let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.isEmpty || (trimmed.contains("@") && trimmed.contains(".")) else {
            toastStore.show("That doesn't look like a Lightning address", type: .error)
            return
        }
        guard keyManager.isLoggedIn, let signer = try? keyManager.makeSigner() else {
            toastStore.show("Sign in to receive tips", type: .info)
            return
        }
        savingAddress = true
        Task { @MainActor in
            let saved = await ProfileService(relayPool: relayPool).publishLightningAddress(trimmed, signer: signer)
            savingAddress = false
            guard saved else {
                toastStore.show("Couldn't update your profile, so nothing was changed. Try again", type: .error)
                return
            }
            settings.lightningAddress = trimmed
            toastStore.show(trimmed.isEmpty ? "Address removed" : "Address saved to your profile", type: .success)
        }
    }

    private func connect() {
        let trimmed = uri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (try? NWCClient(uri: trimmed)) != nil else {
            toastStore.show("That isn't a wallet connection link", type: .error)
            return
        }
        settings.nwcURI = trimmed
        settings.connectWallet()
        uri = ""
        toastStore.show("Wallet connected", type: .success)
    }
}

// MARK: - Erase local data

/// Everyone blocked on this device, each with Unblock.
struct MPBlockedView: View {
    let relayPool: RelayPool
    @EnvironmentObject private var blockList: BlockList
    @Environment(\.mpPalette) private var palette
    @State private var profiles: [String: UserProfile] = [:]

    private var people: [String] { blockList.blockedPubkeys.sorted() }

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(spacing: 10) {
                if people.isEmpty {
                    Text("Nobody is blocked.").font(.system(size: 15)).foregroundColor(palette.secondaryText)
                        .padding(.top, 30)
                }
                ForEach(people, id: \.self) { pubkey in
                    let name = profiles[pubkey]?.displayUsername ?? NostrName.shortNpub(pubkey)
                    HStack(spacing: 12) {
                        MPAvatar(name: name, imageURL: profiles[pubkey]?.avatarUrl.flatMap(URL.init(string:)))
                        Text(name).font(.system(size: 16, weight: .medium)).foregroundColor(palette.text).lineLimit(1)
                        Spacer(minLength: 8)
                        Button { blockList.unblock(pubkey) } label: {
                            Text("Unblock").font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                                .padding(.horizontal, 14).frame(minHeight: 36).mpGlassCapsule()
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Unblock \(name)")
                    }
                    .padding(.horizontal, 12)
                    .frame(minHeight: 58)
                    .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(palette.glassFill))
                    .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
                }
            }
            .padding(16)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Blocked people")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            let loaded = await ProfileService(relayPool: relayPool).fetchProfiles(pubkeys: people)
            profiles = Dictionary(loaded.map { ($0.id, $0) }, uniquingKeysWith: { _, last in last })
        }
    }
}

/// Removes the account and everything MiniPod keeps on this device. Used by both Settings screens.
enum LocalDataEraser {
    /// True when everything is gone; otherwise what's left (group chats a locked phone wouldn't let go)
    /// is deleted at the next launch.
    @MainActor
    @discardableResult
    static func eraseAll(settings: SettingsViewModel, blockList: BlockList, draftStore: DraftStore,
                         keyManager: KeyManager, relayPool: RelayPool) async -> Bool {
        settings.clearPrivateAccountData()
        LegacyEcashRecovery.deleteAll()
        blockList.clearAll()
        let draftsGone = draftStore.clearAll()
        keyManager.removeAllAccounts()
        relayPool.disconnectAll()
        FeedCache.shared.clearAll()
        URLCache.shared.removeAllCachedResponses()
        await VerifiedBlobCache.shared.clearAll()
        clearUserDefaults(prefixes: [
            "minipod.profile.local",
            "sharp.profile.local",
            "contactList_",
            "net.minipod.minipicks.",
            "minipod.voicecomments.",
            "mp2.notifications.",
            "mp2.deleted",
            "mp2.heard",
            "mp2.feeds",
            "mp2.language",
            "mp2.keyCopied",
            "minipod.audioScan.",
            // The private side: chats, who was followed privately, and what Ask remembers.
            "minipod.private.",
            "privateFollows_",
            "friends_",
            "minipod.talk.memory.",
            "minipod.talk.consent",
            "minipod.push.lastSent"
        ])
        TalkMemory.shared.forget()
        VoiceNoteText.shared.clear()
        removePrivateNotes()
        MPDeletedClips.clear()
        MPReportedClips.clear()
        clearTemporaryRecordings()
        UserDefaults.standard.removeObject(forKey: "net.minipod.eulaAccepted")
        // Last: closing the group chats can take a while, and nothing else should wait for it.
        let chatsGone = await MarmotService.shared.forgetAll()
        clearUserDefaults(prefixes: ["minipod.private."])   // in case a chat was saved meanwhile
        // A key the Keychain wouldn't delete counts as not done (it's deleted at the next launch).
        return chatsGone && draftsGone && !keyManager.keysLeftBehind
    }

    /// Deletes what this phone keeps for one account that has signed out: chats, the notes decrypted to
    /// play, lists and what Ask remembers. False when the Marmot chats couldn't be deleted.
    @MainActor
    static func forget(_ pubkey: String) async -> Bool {
        guard pubkey.count == 64 else { return true }
        let gone = await MarmotService.shared.forget(pubkey)
        for key in UserDefaults.standard.dictionaryRepresentation().keys
        where key.hasSuffix(pubkey) || key == "minipod.private." + pubkey.prefix(16) {
            UserDefaults.standard.removeObject(forKey: key)
        }
        VoiceNoteText.shared.clear()
        removePrivateNotes()
        return gone
    }

    private static func clearUserDefaults(prefixes: [String]) {
        for key in UserDefaults.standard.dictionaryRepresentation().keys
        where prefixes.contains(where: { key.hasPrefix($0) }) {
            UserDefaults.standard.removeObject(forKey: key)
        }
    }

    /// The private notes this phone decrypted to play.
    private static func removePrivateNotes() {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        try? FileManager.default.removeItem(at: caches.appendingPathComponent("PrivateNotes", isDirectory: true))
    }

    /// Recordings, copies of sent notes, shared videos and key backup files.
    private static func clearTemporaryRecordings() {
        let tempDir = FileManager.default.temporaryDirectory
        guard let urls = try? FileManager.default.contentsOfDirectory(at: tempDir, includingPropertiesForKeys: nil) else { return }
        for url in urls {
            try? FileManager.default.removeItem(at: url)
        }
    }
}

/// What notifications share, said the same way in the question and in Settings.
enum MPPushText {
    static let question = "Get notified of new notes?"
    static let footnote = "Works for every account on this phone. MiniPod's server will know their npubs and when a note arrives for one of them. It never sees who sent it or what it says. Turning this off removes them."
}
