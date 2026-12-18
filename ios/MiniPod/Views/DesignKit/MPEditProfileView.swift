import SwiftUI
import UIKit

// MARK: - Edit profile
// A round photo you tap to change, then name, a short "about you" and an optional Lightning
// address, each with a one-line hint. Photos are picked from the phone and uploaded for you,
// so nobody has to paste a link. There is no banner: the profile doesn't show one, and an
// existing banner is kept as it is when saving.

struct MPEditProfileView: View {
    let currentProfile: UserProfile?
    var onSaved: (MPProfileView.EditValues) -> Void = { _ in }

    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var relayPool: RelayPool
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss

    @State private var name = ""
    @State private var about = ""
    @State private var lightning = ""
    @State private var photoURL = ""
    @State private var photoImage: UIImage?
    @State private var photoRemoved = false
    @State private var uploading = false
    @State private var uploadFailed = false
    @State private var saving = false
    @State private var showPhotoChoices = false
    @State private var showPicker = false
    @FocusState private var focused: Field?

    private enum Field { case name, about, lightning }

    private var hasPhoto: Bool { photoImage != nil || !photoURL.isEmpty }
    private var canSave: Bool { !saving && !uploading && !uploadFailed }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(spacing: 22) {
                    photo
                    VStack(alignment: .leading, spacing: 18) {
                        field("Name", hint: "How people see you on MiniPod.", focus: .name) {
                            TextField("Your name", text: $name)
                                .textInputAutocapitalization(.words)
                                .submitLabel(.next)
                                .onSubmit { focused = .about }
                        }
                        field("About you", hint: "A line or two so people know who you are.", focus: .about) {
                            TextField("What you talk about, where you're from…", text: $about, axis: .vertical)
                                .lineLimit(2...5)
                        }
                        field("Lightning address (optional)",
                              hint: "Where people can send you tips (zaps). It looks like an email, e.g. you@walletofsatoshi.com.",
                              focus: .lightning) {
                            TextField("Lightning address", text: $lightning,
                                      prompt: Text(verbatim: "you@wallet.com").foregroundColor(palette.secondaryText))
                                .keyboardType(.emailAddress)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .submitLabel(.done)
                        }
                    }
                    Text("Your profile is public. Anyone on MiniPod and other Nostr apps can see it.")
                        .font(.system(size: 13))
                        .foregroundColor(palette.secondaryText)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 8)
                }
                .padding(.horizontal, 18)
                .padding(.top, 12)
                .padding(.bottom, 40)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Edit profile")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("Cancel") { dismiss() }.foregroundColor(palette.text)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    if saving {
                        ProgressView().tint(palette.text)
                    } else {
                        Button("Save") { Task { await save() } }
                            .font(.system(size: 17, weight: .bold))
                            .foregroundColor(canSave ? palette.hiText : palette.secondaryText)
                            .disabled(!canSave)
                    }
                }
            }
        }
        .presentationDetents([.large])
        .onAppear(perform: fill)
        .confirmationDialog("Profile photo", isPresented: $showPhotoChoices, titleVisibility: .visible) {
            Button(hasPhoto ? "Choose a new photo" : "Choose a photo") { showPicker = true }
            if hasPhoto {
                Button("Remove photo", role: .destructive) {
                    photoImage = nil; photoURL = ""; photoRemoved = true; uploadFailed = false
                }
            }
            Button("Cancel", role: .cancel) {}
        }
        .sheet(isPresented: $showPicker) {
            ImagePickerView { image in Task { await picked(image) } }
        }
    }

    // MARK: Photo

    private var photo: some View {
        VStack(spacing: 10) {
            Button { showPhotoChoices = true } label: {
                ZStack(alignment: .bottomTrailing) {
                    Group {
                        if let photoImage {
                            Image(uiImage: photoImage).resizable().scaledToFill()
                                .frame(width: 104, height: 104).clipShape(Circle())
                        } else {
                            MPAvatar(name: name.isEmpty ? "?" : name, imageURL: URL(string: photoURL), size: 104)
                        }
                    }
                    .overlay {
                        if uploading {
                            Circle().fill(Color.black.opacity(0.45))
                            ProgressView().tint(.white)
                        }
                    }
                    .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))

                    Image(systemName: uploadFailed ? "exclamationmark" : "camera.fill")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundColor(uploadFailed ? .white : palette.onAccent)
                        .frame(width: 32, height: 32)
                        .background(Circle().fill(uploadFailed ? Color.red : palette.accent))
                        .overlay(Circle().strokeBorder(palette.background, lineWidth: 3))
                        .offset(x: 2, y: 2)
                }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(hasPhoto ? "Change profile photo" : "Add a profile photo")

            Button { showPhotoChoices = true } label: {
                Text(uploading ? "Uploading photo…" : uploadFailed ? "Upload failed. Tap to try again" : hasPhoto ? "Change photo" : "Add a photo")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundColor(uploadFailed ? .red : palette.text)
            }
            .buttonStyle(.plain)
            .disabled(uploading)
        }
        .frame(maxWidth: .infinity)
    }

    // MARK: Fields

    private func field<Input: View>(_ title: String, hint: String, focus: Field,
                                    @ViewBuilder input: () -> Input) -> some View {
        VStack(alignment: .leading, spacing: 7) {
            Text(title)
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(palette.hiText)
            input()
                .font(.system(size: 16))
                .foregroundColor(palette.text)
                .tint(palette.accent)
                .focused($focused, equals: focus)
                .padding(.horizontal, 14)
                .padding(.vertical, 13)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(palette.glassFill))
                .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .strokeBorder(focused == focus ? palette.highlight : palette.rim, lineWidth: 1))
            Text(hint)
                .font(.system(size: 13))
                .foregroundColor(palette.secondaryText)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Load, pick, upload

    private func fill() {
        // An account with no name shows its short npub as a stand-in; don't offer that as the name.
        let placeholder = currentProfile.map { NostrName.shortNpub($0.id) }
        let existing = currentProfile?.displayName ?? currentProfile?.username ?? ""
        name = existing == placeholder ? "" : existing
        about = currentProfile?.bio ?? ""
        lightning = currentProfile?.lud16 ?? ""
        photoURL = currentProfile?.avatarUrl ?? ""
    }

    private func picked(_ image: UIImage) async {
        photoImage = image
        photoRemoved = false
        uploadFailed = false
        uploading = true
        guard let jpeg = Self.jpeg(image) else {
            uploading = false; uploadFailed = true
            toastStore.show("Couldn't use that photo. Try another one", type: .error)
            return
        }
        do {
            photoURL = try await upload(jpeg)
            uploading = false
        } catch {
            uploading = false; uploadFailed = true
            toastStore.show("Photo didn't upload. Tap it to try again", type: .error)
        }
    }

    /// Square-ish and small: profile photos show at most ~100pt.
    private static func jpeg(_ image: UIImage) -> Data? {
        let maxSide: CGFloat = 512
        let size = image.size
        let scale = min(1, maxSide / max(size.width, size.height))
        let target = CGSize(width: max(1, floor(size.width * scale)), height: max(1, floor(size.height * scale)))
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        // Drawing also applies the photo's orientation.
        let out = UIGraphicsImageRenderer(size: target, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
        return out.jpegData(compressionQuality: 0.86)
    }

    private func upload(_ data: Data) async throws -> String {
        let signer = try? keyManager.makeSigner()
        let servers = await BlossomServers.list(for: keyManager.publicKeyHex, relayPool: relayPool)
        var lastError: Error?
        for server in servers {
            do {
                return try await BlossomUploader(serverURL: server, signer: signer).upload(data: data, mimeType: "image/jpeg")
            } catch { lastError = error }
        }
        throw lastError ?? URLError(.badServerResponse)
    }

    // MARK: Save

    private func save() async {
        guard canSave else { return }
        focused = nil
        saving = true
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let about = about.trimmingCharacters(in: .whitespacesAndNewlines)
        let picture = photoURL.trimmingCharacters(in: .whitespaces)
        let lud16 = lightning.trimmingCharacters(in: .whitespaces)
        let banner = currentProfile?.bannerUrl ?? ""

        do {
            let signer = try keyManager.makeSigner()
            guard await waitForRelay() else {
                throw Self.failure("No connection right now. Try again in a moment.")
            }
            // A profile event replaces the whole profile, so start from the latest one and keep
            // what this screen doesn't edit (banner, website, NIP-05 address).
            let filter = NostrFilter(authors: [signer.publicKey], kinds: [NostrKind.metadata], limit: 1)
            let existing = await relayPool.queryWithStatus(filters: [filter], timeout: 5.0, eoseQuorum: 0.8)
            let latest = existing.events.max { $0.created_at < $1.created_at }
            guard latest != nil || existing.isComplete else {
                throw Self.failure("Couldn't load your current profile, so nothing was changed. Try again.")
            }
            var metadata = latest
                .flatMap { $0.content.data(using: .utf8) }
                .flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
            func set(_ key: String, _ value: String) { metadata[key] = value.isEmpty ? nil : value }
            set("display_name", name)
            set("name", name)
            set("about", about)
            set("picture", picture)
            set("lud16", lud16)
            if photoRemoved, picture.isEmpty { metadata["picture"] = "" }

            let content = String(data: try JSONSerialization.data(withJSONObject: metadata), encoding: .utf8) ?? "{}"
            let now = Int(Date().timeIntervalSince1970)
            let signed = try await signer.sign(event: UnsignedEvent(
                pubkey: signer.publicKey, created_at: now, kind: NostrKind.metadata, tags: [], content: content))
            guard await relayPool.publishConfirmed(event: signed) else {
                throw Self.failure("Your profile didn't save. Check your connection and try again.")
            }
            ProfileService.persistLocalProfile(
                pubkey: signer.publicKey,
                username: name.isEmpty ? (currentProfile?.username ?? String(signer.publicKey.prefix(8))) : name,
                displayName: name.isEmpty ? nil : name,
                avatarUrl: picture.isEmpty ? nil : picture,
                bannerUrl: banner.isEmpty ? nil : banner,
                bio: about.isEmpty ? nil : about,
                lud16: lud16.isEmpty ? nil : lud16,
                updatedAt: now
            )
            onSaved((displayName: name, bio: about, avatarURL: picture, bannerURL: banner))
            saving = false
            toastStore.show("Profile saved", type: .success)
            dismiss()
        } catch {
            saving = false
            toastStore.show(error.localizedDescription, type: .error)
        }
    }

    private func waitForRelay(timeout: TimeInterval = 5) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while relayPool.connectedCount == 0 {
            if Date() >= deadline { return false }
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
        return true
    }

    private static func failure(_ message: String) -> NSError {
        NSError(domain: "MiniPod.EditProfile", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
}
