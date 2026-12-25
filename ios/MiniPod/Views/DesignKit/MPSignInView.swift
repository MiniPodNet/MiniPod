import SwiftUI
import UIKit
import CoreImage.CIFilterBuiltins

// MARK: - Sign in
// New people: one screen and one tap. A name if they like, a backup switch that's already on, and
// the account is made; nobody has to see a key to start. People already on Nostr: open a signer app
// (NIP-46, their key never reaches MiniPod), or paste a private key, an encrypted backup (NIP-49)
// or a bunker:// link into one field. No email, no server: keys stay on the person's devices.

struct MPSignInView: View {
    /// Someone shown on the welcome screen to follow.
    struct Person: Identifiable {
        let pubkey: String
        let name: String
        let avatar: String?
        var id: String { pubkey }
    }

    let relayPool: RelayPool
    /// People from the feed to suggest following once a new account is made.
    var suggestions: [Person] = []
    /// Public key of whoever sent the invite link that brought them here.
    var invitedBy: String?
    /// Suggested to a new account (MiniPicks, and whoever's link brought them): shown ticked on the
    /// create screen, and followed only if still ticked when they tap Create. Nothing is published unseen.
    var followOnJoin: [String] = []
    /// A new account was just made here (not a sign-in).
    var onCreated: () -> Void = {}
    @State private var notFollowing: Set<String> = []
    @State private var inviter: UserProfile?
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var contactList: ContactListManager
    @ObservedObject private var push = PushNotifications.shared
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss

    private enum Step { case start, signIn, signer, welcome }
    @State private var step: Step = .start

    // Accounts in iCloud Keychain
    @State private var savedAccounts: [KeyBackup.Account] = []
    // Create
    @State private var name = ""
    /// Off until the person chooses it: a copy in iCloud is their decision.
    @State private var backUp = false
    @State private var createAnother = false
    // Sign in
    @State private var pasted = ""
    @State private var password = ""
    // Signer app
    @State private var invitation: (client: NIP46Client, uri: String, secret: String)?
    @State private var showQR = false
    @State private var openedPrimal = false
    @State private var authURL: String?

    @State private var working = false
    @State private var error: String?

    // Welcome (after Create account)
    @State private var keySaved = false
    @State private var photo: UIImage?
    @State private var photoURL: String?
    @State private var uploadingPhoto = false
    @State private var pickPhoto = false
    @State private var notificationsBlocked = false

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(spacing: 18) {
                    switch step {
                    case .start: start
                    case .signIn: signIn
                    case .signer: signer
                    case .welcome: welcome
                    }
                    if let error {
                        Text(error).font(.system(size: 15)).foregroundColor(palette.text)
                            .multilineTextAlignment(.center)
                            .padding(12)
                            .frame(maxWidth: .infinity)
                            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Color(hex: 0xE5483D).opacity(0.22)))
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
                .animation(.easeOut(duration: 0.2), value: step)
                .animation(.easeOut(duration: 0.2), value: error)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(palette.background.ignoresSafeArea())
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if step != .start && step != .welcome {
                        Button { back() } label: { Image(systemName: "chevron.left") }
                            .foregroundColor(palette.text)
                            .accessibilityLabel("Back")
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(step == .welcome ? "Done" : "Cancel") { dismiss() }.foregroundColor(palette.text)
                }
            }
        }
        // Accounts already signed in on this phone aren't offered again (when adding one).
        .onAppear {
            let here = Set(keyManager.accountPubkeys.compactMap { try? NIP19.encodePubkey(hexPubkey: $0) })
            savedAccounts = KeyBackup.accounts().filter { !here.contains($0.npub) }
        }
        .sheet(isPresented: $pickPhoto) {
            ImagePickerView { image in Task { await setPhoto(image) } }
        }
        .onDisappear { invitation?.client.disconnect(); invitation = nil }
        .onChange(of: error) { if let message = $0 { UIAccessibility.post(notification: .announcement, argument: message) } }
        .alert("Approve in your signer", isPresented: Binding(get: { authURL != nil }, set: { if !$0 { authURL = nil } })) {
            Button("Open") {
                if let authURL, let url = URLSafety.publicHTTPS(authURL) { UIApplication.shared.open(url) }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Your signer wants you to approve MiniPod in the browser. Come back here afterwards.")
        }
    }

    // MARK: Start

    private var start: some View {
        VStack(spacing: 14) {
            if let inviterName {
                MPAvatar(name: inviterName, imageURL: inviter?.avatarUrl.flatMap(URL.init(string:)), size: 84).padding(.top, 20)
            } else {
                MPLogoMark(size: 64).padding(.top, 20)
            }
            VStack(spacing: 6) {
                Text(invitedBy == nil ? "Welcome to MiniPod" : inviterName.map { "\($0) invited you" } ?? "You're invited")
                    .font(.system(size: 26, weight: .bold)).foregroundColor(palette.text).multilineTextAlignment(.center)
                Text(invitedBy == nil ? "Reply with your voice, follow people and post your own clips. No email, no phone number."
                     : "Join to start talking. No email, no phone number.")
                    .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            }
            .padding(.bottom, 12)
            .task(id: invitedBy) {
                // On a new install the first relays may only just be connecting: ask again until one has it.
                guard let invitedBy else { return }
                for _ in 0..<6 where inviterName == nil && !Task.isCancelled {
                    inviter = await ProfileService(relayPool: relayPool).fetchProfile(pubkey: invitedBy) ?? inviter
                    if inviterName == nil { try? await Task.sleep(nanoseconds: 1_500_000_000) }
                }
            }
            if savedAccounts.isEmpty || createAnother {
                createForm
            } else {
                ForEach(savedAccounts) { account in
                    primary("Continue as \(account.name.isEmpty ? NostrName.shortNpub(account.npub) : account.name)") { resume(account) }
                }
                secondary("Create another account", icon: "plus") { createAnother = true }
            }
            secondary("I already use Nostr", icon: "key") { go(.signIn) }

            Text((invitedBy == nil ? "" : "\(inviterName ?? "The person who invited you") will see that you joined. ") + "By continuing you agree to the Terms. Clips you post for everyone are public on Nostr. Friends clips, groups and chats are end-to-end encrypted.")
                .font(.system(size: 12.5)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                .padding(.top, 10)
            HStack(spacing: 18) {
                Link("Terms", destination: URL(string: "https://minipod.net/terms")!)
                Link("Privacy", destination: URL(string: "https://minipod.net/privacy")!)
            }
            .font(.system(size: 13, weight: .medium)).foregroundColor(palette.text)
        }
    }

    // MARK: Create

    @ViewBuilder
    private var createForm: some View {
        TextField("", text: $name, prompt: Text(invitedBy == nil ? "Your name (optional)" : "Your name").foregroundColor(palette.secondaryText))
            .textContentType(.nickname).submitLabel(.done)
            .font(.system(size: 17)).foregroundColor(palette.text)
            .modifier(MPFieldStyle())
            .accessibilityLabel(invitedBy == nil ? "Your name, optional" : "Your name")
            .onChange(of: name) { if $0.count > 40 { name = String($0.prefix(40)) } }
        if invitedBy != nil {
            Text("So \(inviterName ?? "they") can see it’s you. Your name is public.")
                .font(.system(size: 13)).foregroundColor(palette.secondaryText)
                .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 4)
        }
        Toggle(isOn: $backUp) {
            VStack(alignment: .leading, spacing: 2) {
                Text("Keep a copy in iCloud Keychain").font(.system(size: 15, weight: .medium)).foregroundColor(palette.text)
                Text("Brings your account back on a new iPhone. Only you can read it.")
                    .font(.system(size: 13)).foregroundColor(palette.secondaryText)
            }
        }
        .tint(palette.accent)
        .padding(.horizontal, 4)
        .padding(.vertical, 2)
        // Following is public on Nostr, so it's shown and can be turned off before anything is sent.
        ForEach(joinPeople, id: \.pubkey) { person in
            Toggle(isOn: Binding(get: { !notFollowing.contains(person.pubkey) },
                                 set: { if $0 { notFollowing.remove(person.pubkey) } else { notFollowing.insert(person.pubkey) } })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Follow \(person.name)").font(.system(size: 15, weight: .medium)).foregroundColor(palette.text).lineLimit(1)
                    Text("Your follows are public on Nostr.").font(.system(size: 13)).foregroundColor(palette.secondaryText)
                }
            }
            .tint(palette.accent)
            .padding(.horizontal, 4)
            .padding(.vertical, 2)
        }
        primary(invitedBy == nil ? "Create account" : "Start talking", enabled: invitedBy == nil || !trimmedName.isEmpty) { create() }
        if invitedBy != nil && trimmedName.isEmpty {
            Button("Skip, join without a name") { create() }
                .font(.system(size: 16)).foregroundColor(palette.text).frame(minHeight: 44).buttonStyle(.plain)
        }
    }

    // MARK: Sign in

    @ViewBuilder
    private var signIn: some View {
        title("Sign in with Nostr", "A signer app is the safest way: your key never reaches MiniPod.")
        if Self.hasPrimal {
            primary("Continue with Primal") { go(.signer); startInvitation(); openSigner(primal: true) }
            secondary("Another signer app", icon: "arrow.up.forward.app") { go(.signer); startInvitation(); openSigner() }
        } else {
            primary("Open my signer app") { go(.signer); startInvitation(); openSigner() }
        }
        Text("Primal, Clave or another signer").font(.system(size: 13)).foregroundColor(palette.secondaryText)

        HStack(spacing: 12) {
            Rectangle().fill(palette.rim).frame(height: 1)
            Text("or paste").font(.system(size: 13)).foregroundColor(palette.secondaryText)
            Rectangle().fill(palette.rim).frame(height: 1)
        }
        .padding(.vertical, 4)

        SecureField("", text: $pasted, prompt: Text("nsec, backup or bunker link").foregroundColor(palette.secondaryText))
            .textInputAutocapitalization(.never).autocorrectionDisabled()
            .textContentType(.oneTimeCode)      // not a website password
            .font(.system(size: 16)).foregroundColor(palette.text)
            .padding(.trailing, 70)
            .accessibilityLabel("Private key, encrypted backup or bunker link")
            .onChange(of: pasted) { _ in error = nil }
            .modifier(MPFieldStyle())
            .overlay(alignment: .trailing) {
                // Apple's paste button: pastes at once, where reading the clipboard would first ask.
                PasteButton(payloadType: String.self) { items in
                    let text = items.first?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    DispatchQueue.main.async { pasted = text }
                }
                .labelStyle(.titleOnly)
                .buttonBorderShape(.capsule)
                .tint(palette.idleButton)
                .padding(.trailing, 10)
            }
        if kind == .backup {
            SecureField("", text: $password, prompt: Text("Password of this backup").foregroundColor(palette.secondaryText))
                .font(.system(size: 16)).foregroundColor(palette.text)
                .modifier(MPFieldStyle())
                .accessibilityLabel("Password of this backup")
        }
        secondaryPrimary(working ? (kind == .backup ? "Opening backup…" : "Signing in…") : "Sign in",
                         enabled: !trimmedPaste.isEmpty && !working && (kind != .backup || !password.isEmpty)) { submit() }
        Text("A pasted key is kept only in this phone's Keychain.")
            .font(.system(size: 13)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
    }

    // MARK: Signer app

    @ViewBuilder
    private var signer: some View {
        title("Approve in your signer", "Approve MiniPod there, then come back here.")
        if let invitation {
            secondary(openedPrimal ? "Open Primal" : "Open my signer app", icon: "arrow.up.forward.app") { openSigner(primal: openedPrimal) }
            Text("Primal asks each time you post a clip or send a private note, unless you choose full trust there.")
                .font(.system(size: 13)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            HStack(spacing: 10) {
                ProgressView().tint(palette.secondaryText)
                Text("Waiting for your signer…").font(.system(size: 15)).foregroundColor(palette.secondaryText)
            }
            .padding(.vertical, 4)
            secondary(showQR ? "Hide code" : "Signer on another device", icon: "qrcode") { showQR.toggle() }
            if showQR {
                if let image = Self.qr(invitation.client.invitationURI(secret: invitation.secret, permissions: false)) {
                    Image(uiImage: image).interpolation(.none).resizable().scaledToFit()
                        .frame(maxWidth: 260).padding(14)
                        .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(.white))
                        .accessibilityLabel("Sign-in code for your signer app")
                }
                secondary("Copy link", icon: "doc.on.doc") {
                    UIPasteboard.general.setItems([["public.utf8-plain-text": invitation.uri]],
                                                  options: [.expirationDate: Date(timeIntervalSinceNow: 300)])
                    toastStore.show("Link copied. Paste it in your signer", type: .success)
                }
            }
        } else if !working {
            primary("Try again") { error = nil; startInvitation() }
        }
    }

    // MARK: Welcome
    // One screen right after Create account: the account is ready, what's left to make it theirs
    // (a photo, alerts, a few people), and one button to start. All of it can be skipped.

    @ViewBuilder
    private var welcome: some View {
        Button { pickPhoto = true } label: {
            ZStack(alignment: .bottomTrailing) {
                Group {
                    if let photo {
                        Image(uiImage: photo).resizable().scaledToFill()
                    } else {
                        MPAvatar(name: trimmedName.isEmpty ? "M" : trimmedName, size: 88)
                    }
                }
                .frame(width: 88, height: 88).clipShape(Circle())
                .overlay { if uploadingPhoto { Circle().fill(.black.opacity(0.45)); ProgressView().tint(.white) } }
                Image(systemName: "camera.fill").font(.system(size: 13, weight: .bold))
                    .foregroundColor(palette.onAccent)
                    .frame(width: 30, height: 30).background(Circle().fill(palette.accent))
                    .overlay(Circle().strokeBorder(palette.background, lineWidth: 2))
            }
        }
        .buttonStyle(.plain)
        .accessibilityLabel(photoURL == nil ? "Add a photo" : "Change photo")
        .padding(.top, 20)

        title(trimmedName.isEmpty ? "You're in" : "Welcome, \(trimmedName)", "Your account is ready. A few things you can do now, or later in Settings.")

        // Where the key is. The account only lives on this phone until it's backed up.
        HStack(spacing: 12) {
            Image(systemName: keySaved ? "checkmark.shield.fill" : "exclamationmark.shield.fill")
                .font(.system(size: 20)).foregroundColor(keySaved ? Color(hex: 0x34C759) : palette.accent)
            VStack(alignment: .leading, spacing: 2) {
                Text(keySaved ? "Key saved in iCloud Keychain" : "Your key is only on this iPhone")
                    .font(.system(size: 15, weight: .medium)).foregroundColor(palette.text)
                Text(keySaved ? "Your account comes back on a new iPhone." : "Back it up in Settings so you can't lose your account.")
                    .font(.system(size: 13)).foregroundColor(palette.secondaryText)
            }
            Spacer(minLength: 0)
        }
        .padding(14)
        .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(palette.idleButton))
        .accessibilityElement(children: .combine)

        if photoURL == nil {
            secondary(uploadingPhoto ? "Uploading photo…" : "Add a photo", icon: "camera") { pickPhoto = true }
                .disabled(uploadingPhoto)
        }
        if push.enabled {
            Label("Notifications on", systemImage: "bell.badge.fill")
                .font(.system(size: 15, weight: .semibold)).foregroundColor(palette.secondaryText)
                .frame(maxWidth: .infinity, minHeight: 46)
        } else if notificationsBlocked {
            secondary("Allow notifications in iPhone Settings", icon: "gear") {
                if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
            }
        } else {
            secondary("Notify me about private and group notes", icon: "bell") {
                Task { notificationsBlocked = !(await push.turnOn()) }
            }
        }

        if !suggestions.isEmpty {
            Text("PEOPLE TO FOLLOW")
                .font(.system(size: 12, weight: .semibold)).tracking(1.2).foregroundColor(palette.secondaryText)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, 8)
            ForEach(suggestions) { person in
                let following = contactList.isFollowing(person.pubkey)
                HStack(spacing: 12) {
                    MPAvatar(name: person.name, imageURL: person.avatar.flatMap(URL.init(string:)), size: 40)
                    Text(person.name).font(.system(size: 15.5, weight: .medium)).foregroundColor(palette.text).lineLimit(1)
                    Spacer(minLength: 8)
                    Button { contactList.toggle(pubkey: person.pubkey) { toastStore.show("Couldn't load your follows. Try again", type: .error) } } label: {
                        Text(following ? "Following" : "Follow")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundColor(following ? palette.secondaryText : palette.onAccent)
                            .padding(.horizontal, 16).frame(minHeight: 34)
                            .background(Capsule().fill(following ? palette.idleButton : palette.accent))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(following ? "Following \(person.name). Tap to unfollow" : "Follow \(person.name)")
                }
                .padding(.vertical, 2)
            }
        }

        primary("Start listening") { dismiss() }
            .padding(.top, 10)
    }

    /// Shrinks the picked photo, uploads it, and adds it to the new profile.
    private func setPhoto(_ image: UIImage) async {
        photo = image
        uploadingPhoto = true
        defer { uploadingPhoto = false }
        let side: CGFloat = 512
        let scale = min(1, side / max(image.size.width, image.size.height))
        let size = CGSize(width: max(1, floor(image.size.width * scale)), height: max(1, floor(image.size.height * scale)))
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        let small = UIGraphicsImageRenderer(size: size, format: format).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
        guard let jpeg = small.jpegData(compressionQuality: 0.86), let signer = try? keyManager.makeSigner() else { return }
        for server in await BlossomServers.list(for: keyManager.publicKeyHex, relayPool: relayPool) {
            if let url = try? await BlossomUploader(serverURL: server, signer: signer).upload(data: jpeg, mimeType: "image/jpeg") {
                photoURL = url
                let pool = relayPool
                let name = trimmedName
                Task { await ProfileService(relayPool: pool).publishNewProfile(name: name, picture: url, signer: signer) }
                return
            }
        }
        photo = nil
        toastStore.show("Couldn't upload the photo. Try again", type: .error)
    }

    // MARK: Actions

    /// The inviter's name, once it's loaded and if they have one.
    /// The people suggested at sign-up, with a name to show for each.
    private var joinPeople: [(pubkey: String, name: String)] {
        var seen = Set<String>()
        return followOnJoin.filter { !$0.isEmpty && seen.insert($0).inserted }.map { pubkey in
            if pubkey == MiniPicksConfig.ownerPubkey { return (pubkey, "MiniPicks") }
            if pubkey == invitedBy, let inviterName { return (pubkey, inviterName) }
            if let known = suggestions.first(where: { $0.pubkey == pubkey }) { return (pubkey, known.name) }
            return (pubkey, pubkey == invitedBy ? "the person who invited you" : NostrName.shortNpub(pubkey))
        }
    }

    private var inviterName: String? {
        guard invitedBy != nil, let inviter else { return nil }
        let shown = (inviter.displayName ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let name = shown.isEmpty ? inviter.username : shown
        // Without a name, the username is a shortened npub, which says nothing to someone new.
        return name.isEmpty || name.hasPrefix("npub1") ? nil : String(name.prefix(40))
    }
    private var trimmedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var trimmedPaste: String {
        var text = pasted.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.lowercased().hasPrefix("nostr:") { text.removeFirst(6) }
        return text
    }

    private enum PastedKind { case key, backup, bunker }
    private var kind: PastedKind {
        let text = trimmedPaste.lowercased()
        if text.hasPrefix("ncryptsec1") { return .backup }
        if text.hasPrefix("bunker://") { return .bunker }
        return .key
    }

    private func go(_ next: Step) {
        error = nil
        step = next
    }

    private func back() {
        if step == .signer {
            invitation?.client.disconnect()
            invitation = nil
            showQR = false
            go(.signIn)
        } else {
            pasted = ""
            password = ""
            go(.start)
        }
    }

    private func resume(_ account: KeyBackup.Account) {
        // The key comes from iCloud: only the phone's owner brings it back.
        BiometricGate.authenticate(reason: "Sign in to your saved account") { resumeChecked(account) }
    }

    private func resumeChecked(_ account: KeyBackup.Account) {
        guard let nsec = KeyBackup.nsec(for: account.npub) else {
            error = "iCloud Keychain didn't return this account's key. Try again in a moment."
            return
        }
        do {
            try keyManager.loginWithNsec(nsec)
            toastStore.show("Welcome back", type: .success)
            dismiss()
        } catch { self.error = error.localizedDescription }
    }

    private func create() {
        error = nil
        do {
            let nsec = try keyManager.generateNewKeypair().nsec
            try keyManager.loginWithGeneratedNsec(nsec)
            InviteBook.newAccount = keyManager.publicKeyHex
            onCreated()
            let chosen = joinPeople.map(\.pubkey).filter { !notFollowing.contains($0) }
            contactList.follow(chosen, isNew: true)   // with nothing ticked, publishes nothing
            let newName = trimmedName
            if !newName.isEmpty, let signer = try? keyManager.makeSigner() {
                // Goes on in the background, so a slow relay never holds up signing up.
                let pool = relayPool
                Task { await ProfileService(relayPool: pool).publishNewProfile(name: newName, signer: signer) }
            }
            // The account already works. If the copy can't be made, Settings says it isn't backed up.
            keySaved = backUp && (try? KeyBackup.save(nsec: nsec, npub: keyManager.publicKeyNpub, name: newName)) != nil
            // Someone is waiting to hear from them: straight to that chat, the rest is in Settings.
            if invitedBy == nil { go(.welcome) } else {
                toastStore.show(keySaved ? "Welcome to MiniPod" : "Welcome. Back up your key in Settings", type: .success)
                dismiss()
            }
        } catch {
            self.error = "Couldn't save your key on this device. Please try again."
        }
    }

    private func submit() {
        error = nil
        let text = trimmedPaste
        switch kind {
        case .backup: openBackup(text)
        case .bunker: connectBunker(text)
        case .key:
            let lower = text.lowercased()
            if lower.hasPrefix("npub1") {
                error = "That's your public key (npub). Signing in needs the private one, which starts with nsec1."
                return
            }
            // Some apps export the key as plain hex.
            let isHex = lower.count == 64 && lower.allSatisfy(\.isHexDigit)
            signIn(nsec: isHex ? ((try? NIP19.encodePrivkey(hexPrivkey: lower)) ?? text) : text)
        }
    }

    private func signIn(nsec: String) {
        do {
            try keyManager.loginWithNsec(nsec)
            pasted = ""
            password = ""
            toastStore.show("Signed in", type: .success)
            dismiss()
        } catch { self.error = error.localizedDescription }
    }

    private func openBackup(_ text: String) {
        working = true
        let secret = password
        Task {
            // Slow on purpose (NIP-49), so off the main thread.
            let result = await Task.detached(priority: .userInitiated) {
                Result { try NIP19.encodePrivkey(hexPrivkey: NIP19.bytesToHex(NIP49.decrypt(text, password: secret))) }
            }.value
            working = false
            switch result {
            case .success(let nsec): signIn(nsec: nsec)
            case .failure(let failure): error = failure.localizedDescription
            }
        }
    }

    private func connectBunker(_ uri: String) {
        working = true
        Task { @MainActor in
            do {
                try await keyManager.loginWithBunker(uri: uri, onAuthURL: { authURL = $0 })
                toastStore.show("Signed in", type: .success)
                dismiss()
            } catch { self.error = error.localizedDescription }
            working = false
        }
    }

    /// Primal has its own link type, so it opens even when another app also takes nostrconnect links.
    private static var hasPrimal: Bool {
        URL(string: "primalconnect://").map(UIApplication.shared.canOpenURL) ?? false
    }

    private func openSigner(primal: Bool = false) {
        openedPrimal = primal
        guard let invitation else { return }
        // `callback` lets the signer come back here by itself. Only for this phone, so not in the code.
        var link = invitation.uri + "&callback=minipod%3A%2F%2Fsigned-in"
        if primal { link = link.replacingOccurrences(of: "nostrconnect://", with: "primalconnect://") }
        guard let url = URL(string: link) else { return }
        UIApplication.shared.open(url) { opened in
            guard !opened, step == .signer else { return }
            error = "No signer app found on this phone. Scan the code with one on another device, or go back and paste a key."
            showQR = true
        }
    }

    /// Listens from the moment the screen opens, so it doesn't matter how the signer gets the link.
    private func startInvitation() {
        guard let new = try? keyManager.inviteSigner() else { error = "Couldn't prepare a sign-in link. Try again."; return }
        invitation?.client.disconnect()
        invitation = new
        new.client.onAuthURL = { authURL = $0 }
        Task { @MainActor in
            do {
                try await keyManager.loginWithSigner(new.client, secret: new.secret)
                invitation = nil
                toastStore.show("Signed in", type: .success)
                dismiss()
            } catch {
                // Left the screen, or started over: not an error.
                guard invitation?.client === new.client, step == .signer else { return }
                invitation = nil
                self.error = error.localizedDescription
            }
        }
    }

    private static func qr(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "L"
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 6, y: 6)),
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }

    // MARK: Pieces

    private func title(_ heading: String, _ detail: String) -> some View {
        VStack(spacing: 6) {
            Text(heading).font(.system(size: 24, weight: .bold)).foregroundColor(palette.text)
                .accessibilityAddTraits(.isHeader)
            Text(detail).font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
        }
        .padding(.top, 12)
    }

    private func primary(_ label: String, enabled: Bool = true, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label).font(.system(size: 17, weight: .bold))
                .foregroundColor(enabled ? palette.onAccent : palette.secondaryText)
                .frame(maxWidth: .infinity, minHeight: 54)
                .background(Capsule().fill(enabled ? palette.accent : palette.idleButton))
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
    }

    /// The main action of the pasted-key path, quieter than the signer button above it.
    private func secondaryPrimary(_ label: String, enabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                if working { ProgressView().tint(palette.text) }
                Text(label).font(.system(size: 17, weight: .semibold))
            }
            .foregroundColor(enabled ? palette.text : palette.secondaryText)
            .frame(maxWidth: .infinity, minHeight: 52).mpGlassCapsule(selected: enabled)
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
    }

    private func secondary(_ label: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(label, systemImage: icon).font(.system(size: 15, weight: .semibold)).foregroundColor(palette.text)
                .frame(maxWidth: .infinity, minHeight: 46).mpGlassCapsule()
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Did someone invite you? (first open)
// The App Store can't pass an invite on to a new install, so the invite page copies it and this
// screen offers to paste it. MiniPod only knows that some web link was copied; it reads nothing
// until Paste is tapped.

struct MPInvitePasteView: View {
    let onLink: (AppLink) -> Void
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @State private var wrong = false

    private static let askedKey = "mp.askedInvite"

    /// True once, on an iPhone where nobody has signed in and a web link was just copied.
    static func shouldAsk() async -> Bool {
        guard !UserDefaults.standard.bool(forKey: askedKey) else { return false }
        UserDefaults.standard.set(true, forKey: askedKey)
        guard UIPasteboard.general.hasStrings || UIPasteboard.general.hasURLs else { return false }
        return await withCheckedContinuation { done in
            UIPasteboard.general.detectPatterns(for: [.probableWebURL]) { result in
                done.resume(returning: (try? result.get())?.contains(.probableWebURL) == true)
            }
        }
    }

    var body: some View {
        VStack(spacing: 14) {
            Spacer()
            Image(systemName: "person.wave.2").font(.system(size: 38)).foregroundColor(palette.text)
                .frame(width: 84, height: 84)
                .background(RoundedRectangle(cornerRadius: 24, style: .continuous).fill(palette.idleButton))
                .accessibilityHidden(true)
            Text("Did someone invite you?").font(.system(size: 26, weight: .bold)).foregroundColor(palette.text)
                .multilineTextAlignment(.center).accessibilityAddTraits(.isHeader)
            Text(wrong ? "That isn't a MiniPod invite. Open the link again, or just start." : "Tap Paste to go straight to them.")
                .font(.system(size: 16)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            Spacer()
            MPPasteControl(fill: UIColor(palette.accent), text: UIColor(palette.onAccent)) { text in
                guard let link = text.flatMap({ AppLink(in: $0) }) else { wrong = true; return }
                // It may hold the key to a private note, so it doesn't stay on the clipboard.
                UIPasteboard.general.items = []
                onLink(link)
                dismiss()
            }
            .frame(height: 54)
            Button("No, just start") { dismiss() }
                .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                .frame(minHeight: 46)
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(palette.background.ignoresSafeArea())
    }
}

/// Apple's paste button at full width and in MiniPod's colours (SwiftUI's own can't be sized).
private struct MPPasteControl: UIViewRepresentable {
    let fill: UIColor
    let text: UIColor
    let onPaste: (String?) -> Void

    final class Target: UIView {
        var onPaste: (String?) -> Void = { _ in }
        override init(frame: CGRect) {
            super.init(frame: frame)
            pasteConfiguration = UIPasteConfiguration(forAccepting: NSString.self)
        }
        required init?(coder: NSCoder) { nil }
        override func paste(itemProviders: [NSItemProvider]) {
            guard let provider = itemProviders.first(where: { $0.canLoadObject(ofClass: NSString.self) }) else { onPaste(nil); return }
            provider.loadObject(ofClass: NSString.self) { [weak self] value, _ in
                let text = value as? String
                DispatchQueue.main.async { self?.onPaste(text) }
            }
        }
    }

    func makeUIView(context: Context) -> Target {
        let look = UIPasteControl.Configuration()
        look.displayMode = .labelOnly
        look.cornerStyle = .capsule
        look.baseBackgroundColor = fill
        look.baseForegroundColor = text
        let target = Target()
        let button = UIPasteControl(configuration: look)
        button.target = target
        button.frame = target.bounds
        button.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        target.addSubview(button)
        return target
    }
    func updateUIView(_ view: Target, context: Context) { view.onPaste = onPaste }
}

/// The rounded field used on the sign-in and backup screens. The whole box opens the keyboard, not
/// only the line of text in it.
struct MPFieldStyle: ViewModifier {
    @Environment(\.mpPalette) private var palette
    @FocusState private var focused: Bool
    func body(content: Content) -> some View {
        content
            .focused($focused)
            .padding(.horizontal, 14)
            .frame(minHeight: 54)
            .contentShape(Rectangle())
            .onTapGesture { focused = true }
            .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(palette.glassFill))
            .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
    }
}

// MARK: - Encrypted backup (NIP-49)

/// Makes a copy of the key that only a password opens, to keep in Files, a password manager or an
/// email to yourself.
struct MPEncryptedBackupView: View {
    var onSaved: () -> Void = {}
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @State private var password = ""
    @State private var again = ""
    @State private var working = false
    @State private var backup: String?
    @State private var file: URL?
    @State private var error: String?

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(spacing: 16) {
                    Text("Encrypted backup").font(.system(size: 24, weight: .bold)).foregroundColor(palette.text)
                        .accessibilityAddTraits(.isHeader).padding(.top, 8)
                    if let backup, let file {
                        Text("Keep it anywhere: Files, a password manager or an email to yourself. It can't be opened without your password, and MiniPod can't reset it.")
                            .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                        Button { share(file) } label: {
                            Label("Save or send", systemImage: "square.and.arrow.up").font(.system(size: 17, weight: .bold))
                                .foregroundColor(palette.onAccent).frame(maxWidth: .infinity, minHeight: 54)
                                .background(Capsule().fill(palette.accent))
                        }
                        .buttonStyle(.plain)
                        MPWideButton(title: "Copy", icon: "doc.on.doc") {
                            UIPasteboard.general.string = backup
                            saved()
                            toastStore.show("Encrypted backup copied", type: .success)
                        }
                        Button("Done") { dismiss() }
                            .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text).frame(minHeight: 44)
                    } else {
                        Text("Choose a password only you know. You'll need it to open the backup, in MiniPod or another Nostr app.")
                            .font(.system(size: 15)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                        field("Password (12 characters or more)", $password)
                        field("Password again", $again)
                        if let error { Text(error).font(.system(size: 14)).foregroundColor(Color(hex: 0xFF8A80)) }
                        Button(action: make) {
                            HStack(spacing: 8) {
                                if working { ProgressView().tint(palette.text) }
                                Text(working ? "Encrypting…" : "Create backup").font(.system(size: 17, weight: .bold))
                            }
                            .foregroundColor(ready ? palette.onAccent : palette.secondaryText)
                            .frame(maxWidth: .infinity, minHeight: 54)
                            .background(Capsule().fill(ready ? palette.accent : palette.idleButton))
                        }
                        .buttonStyle(.plain)
                        .disabled(!ready)
                    }
                }
                .padding(20)
            }
            .background(palette.background.ignoresSafeArea())
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Close") { dismiss() }.foregroundColor(palette.text) } }
        }
        .onDisappear { if let file { try? FileManager.default.removeItem(at: file) } }
    }

    private var ready: Bool { password.count >= 12 && !again.isEmpty && !working }

    private func field(_ label: String, _ text: Binding<String>) -> some View {
        SecureField("", text: text, prompt: Text(label).foregroundColor(palette.secondaryText))
            .textContentType(.oneTimeCode)      // not a website password: keep iOS from replacing it
            .font(.system(size: 16)).foregroundColor(palette.text)
            .modifier(MPFieldStyle())
            .accessibilityLabel(label)
    }

    private func make() {
        guard password == again else { error = "The two passwords aren't the same."; return }
        guard let nsec = keyManager.nsecString, let decoded = try? NIP19.decode(nsec),
              let key = try? NIP19.hexToBytes(decoded.hex) else { error = "There's no key on this device to back up."; return }
        error = nil
        working = true
        let secret = password
        Task {
            let result = await Task.detached(priority: .userInitiated) {
                Result { try NIP49.encrypt(privateKey: key, password: secret) }
            }.value
            working = false
            switch result {
            case .success(let text):
                let note = "MiniPod account backup (encrypted)\n\(keyManager.publicKeyNpub)\n\n\(text)\n\n"
                    + "To use it: in MiniPod choose \"I already use Nostr\", paste the line starting with ncryptsec1 and enter your password.\n"
                let url = FileManager.default.temporaryDirectory.appendingPathComponent("MiniPod-backup.txt")
                guard (try? note.write(to: url, atomically: true, encoding: .utf8)) != nil else { error = "Couldn't write the backup. Try again."; return }
                password = ""; again = ""
                backup = text
                file = url
            case .failure(let failure): error = failure.localizedDescription
            }
        }
    }

    /// Counts as saved only when the share sheet says it went somewhere, not when it's cancelled.
    private func share(_ file: URL) {
        let sheet = UIActivityViewController(activityItems: [file], applicationActivities: nil)
        sheet.completionWithItemsHandler = { _, completed, _, _ in
            guard completed else { return }
            saved()
            toastStore.show("Backup saved", type: .success)
        }
        ShareSheet.present(sheet)
    }

    private func saved() {
        KeyBackup.markCopied(keyManager.publicKeyNpub)
        onSaved()
    }
}
