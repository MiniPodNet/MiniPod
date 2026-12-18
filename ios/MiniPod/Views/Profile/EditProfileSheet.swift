import SwiftUI
import UIKit
import PhotosUI

// MARK: - ImagePickerView (PHPickerViewController — works on iPhone & iPad)

struct ImagePickerView: UIViewControllerRepresentable {
    let onImage: (UIImage) -> Void
    @Environment(\.dismiss) private var dismiss

    func makeUIViewController(context: Context) -> PHPickerViewController {
        var config = PHPickerConfiguration()
        config.filter = .images
        config.selectionLimit = 1
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ vc: PHPickerViewController, context: Context) {}
    func makeCoordinator() -> Coordinator { Coordinator(self) }

    class Coordinator: NSObject, PHPickerViewControllerDelegate {
        let parent: ImagePickerView
        init(_ parent: ImagePickerView) { self.parent = parent }

        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            picker.dismiss(animated: true)
            guard let provider = results.first?.itemProvider,
                  provider.canLoadObject(ofClass: UIImage.self) else { return }
            provider.loadObject(ofClass: UIImage.self) { object, _ in
                if let image = object as? UIImage {
                    DispatchQueue.main.async { self.parent.onImage(image) }
                }
            }
        }
    }
}

// MARK: - EditProfileSheet

struct EditProfileSheet: View {
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var relayPool: RelayPool
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.dismiss) private var dismiss

    let currentProfile: UserProfile?
    /// Called just before dismiss with the final saved values so the parent can update immediately.
    var onSaved: ((displayName: String, bio: String, avatarURL: String, bannerURL: String)) -> Void = { _ in }

    // Form
    @State private var displayName = ""
    @State private var bio = ""
    @State private var lightning = ""

    // Final upload URLs (sent in the kind:0 event)
    @State private var avatarURL = ""
    @State private var bannerURL = ""

    // In-memory previews
    @State private var avatarImage: UIImage?
    @State private var bannerImage: UIImage?

    // Upload state — tracks per-target
    @State private var uploadingAvatar = false
    @State private var uploadingBanner = false
    @State private var avatarUploadFailed = false
    @State private var bannerUploadFailed = false
    @State private var isSaving = false

    // Image picker
    enum PickTarget { case avatar, banner }
    @State private var pickTarget: PickTarget = .avatar
    @State private var showSourceDialog = false
    @State private var showImagePicker = false
    @State private var targetHasExisting = false

    // Track explicit removal so save() can send "" to clear
    @State private var avatarRemoved = false
    @State private var bannerRemoved = false

    private var isUploading: Bool { uploadingAvatar || uploadingBanner }
    private var canSave: Bool { !isSaving && !isUploading }

    var body: some View {
        NavigationStack {
            ZStack {
                settings.colors.appBgGradient.ignoresSafeArea()
                ScrollView {
                    VStack(spacing: 0) {
                        photoHeader
                        formSection
                    }
                    .padding(.bottom, 40)
                }
            }
            .navigationTitle("Edit Profile")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(settings.colors.cardBg.opacity(0.9), for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("Cancel") { dismiss() }
                        .foregroundColor(settings.colors.textSecondary)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    if isUploading || isSaving {
                        ProgressView().tint(settings.colors.accent)
                    } else {
                        Button("Save") { Task { await save() } }
                            .font(.system(size: 15, weight: .bold))
                            .foregroundColor(canSave ? settings.colors.accent : settings.colors.textSecondary.opacity(0.4))
                            .disabled(!canSave)
                    }
                }
            }
        }
        .preferredColorScheme(settings.colorMode.colorScheme)
        .onAppear(perform: populateFields)
        .confirmationDialog("Change Photo", isPresented: $showSourceDialog, titleVisibility: .visible) {
            Button("Choose from Library") { showImagePicker = true }
            if targetHasExisting {
                Button("Remove \(pickTarget == .avatar ? "Photo" : "Banner")", role: .destructive) {
                    removeImage(for: pickTarget)
                }
            }
            Button("Cancel", role: .cancel) {}
        }
        .sheet(isPresented: $showImagePicker) {
            ImagePickerView { image in
                Task { await handlePicked(image, target: pickTarget) }
            }
        }
    }

    // MARK: - Photo Header

    private var photoHeader: some View {
        ZStack(alignment: .bottomLeading) {
            // Banner
            Button {
                pickTarget = .banner
                targetHasExisting = bannerImage != nil || !bannerURL.isEmpty
                showSourceDialog = true
            } label: {
                ZStack {
                    bannerContent.frame(height: 140).clipped()
                    Color.black.opacity(0.38).frame(height: 140)
                    bannerOverlay
                }
            }
            .buttonStyle(.plain)

            // Avatar
            Button {
                pickTarget = .avatar
                targetHasExisting = avatarImage != nil || !avatarURL.isEmpty
                showSourceDialog = true
            } label: {
                ZStack(alignment: .bottomTrailing) {
                    avatarContent
                        .frame(width: 80, height: 80)
                        .clipShape(RoundedRectangle(cornerRadius: 22))
                        .overlay(RoundedRectangle(cornerRadius: 22).stroke(settings.colors.appBg, lineWidth: 3))
                        .shadow(color: settings.colors.accent.opacity(0.3), radius: 10, y: 4)

                    avatarBadge
                        .offset(x: 2, y: 2)
                }
            }
            .buttonStyle(.plain)
            .padding(.leading, 20)
            .offset(y: 40)
        }
        .frame(height: 180)
    }

    @ViewBuilder private var bannerOverlay: some View {
        if uploadingBanner {
            VStack(spacing: 6) {
                ProgressView().tint(.white)
                Text("Uploading…").font(.system(size: 12, weight: .medium)).foregroundColor(.white)
            }
        } else if bannerUploadFailed {
            VStack(spacing: 6) {
                Image(systemName: "exclamationmark.circle.fill").font(.system(size: 20)).foregroundColor(.white)
                Text("Tap to retry").font(.system(size: 12, weight: .medium)).foregroundColor(.white.opacity(0.9))
            }
        } else {
            VStack(spacing: 5) {
                Image(systemName: "camera.fill").font(.system(size: 22, weight: .semibold)).foregroundColor(.white)
                Text(bannerImage != nil ? "Change Banner" : "Add Banner")
                    .font(.system(size: 12, weight: .medium)).foregroundColor(.white.opacity(0.9))
            }
        }
    }

    @ViewBuilder private var avatarBadge: some View {
        ZStack {
            Circle()
                .fill(avatarUploadFailed ? Color(hex: 0xff5252) : (uploadingAvatar ? settings.colors.cardBg : settings.colors.accent))
                .frame(width: 28, height: 28)
            if uploadingAvatar {
                ProgressView().scaleEffect(0.55)
            } else if avatarUploadFailed {
                Image(systemName: "exclamationmark").font(.system(size: 12, weight: .bold)).foregroundColor(.white)
            } else {
                Image(systemName: "camera.fill").font(.system(size: 12, weight: .bold)).foregroundColor(.white)
            }
        }
    }

    @ViewBuilder private var avatarContent: some View {
        if let img = avatarImage {
            Image(uiImage: img).resizable().scaledToFill()
        } else if let url = URL(string: avatarURL), !avatarURL.isEmpty {
            AsyncImage(url: url) { phase in
                if case .success(let img) = phase { img.resizable().scaledToFill() }
                else { AvatarPatternView(patternId: String(keyManager.publicKeyHex.prefix(6))) }
            }
        } else {
            AvatarPatternView(patternId: String(keyManager.publicKeyHex.prefix(6)))
        }
    }

    @ViewBuilder private var bannerContent: some View {
        if let img = bannerImage {
            Image(uiImage: img).resizable().scaledToFill()
        } else if let url = URL(string: bannerURL), !bannerURL.isEmpty {
            AsyncImage(url: url) { phase in
                if case .success(let img) = phase { img.resizable().scaledToFill() }
                else { bannerGradient }
            }
        } else {
            bannerGradient
        }
    }

    private var bannerGradient: some View {
        LinearGradient(
            colors: [
                Color(red: settings.colors.rgb.0 * 0.4, green: settings.colors.rgb.1 * 0.4, blue: settings.colors.rgb.2 * 0.4),
                settings.colors.accent.opacity(0.35)
            ],
            startPoint: .topLeading, endPoint: .bottomTrailing
        )
    }

    // MARK: - Form

    private var formSection: some View {
        let isDark = settings.colorMode == .dark
        return VStack(spacing: 14) {
            card(isDark: isDark) {
                row(icon: "person.fill", placeholder: "Display Name", text: $displayName)
                rowDivider(isDark: isDark)
                row(icon: "text.alignleft", placeholder: "Bio", text: $bio, multiline: true)
            }
            card(isDark: isDark) {
                row(icon: "bolt.fill", placeholder: "Lightning Address", text: $lightning, keyboard: .emailAddress)
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 52)
    }

    private func card<C: View>(isDark: Bool, @ViewBuilder content: () -> C) -> some View {
        VStack(spacing: 0) { content() }
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(settings.colors.cardBg.opacity(isDark ? 0.88 : 0.97))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .stroke(settings.colors.borderBase.opacity(isDark ? 0.3 : 0.22), lineWidth: 0.6))
            )
            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func row(icon: String, placeholder: String, text: Binding<String>, multiline: Bool = false, keyboard: UIKeyboardType = .default) -> some View {
        HStack(alignment: multiline ? .top : .center, spacing: 12) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(settings.colors.accent)
                .frame(width: 22)
                .padding(.top, multiline ? 3 : 0)
            if multiline {
                TextField(placeholder, text: text, axis: .vertical)
                    .lineLimit(3...6)
                    .font(.system(size: 15))
                    .foregroundColor(settings.colors.textPrimary)
                    .autocorrectionDisabled()
            } else {
                TextField(placeholder, text: text)
                    .keyboardType(keyboard)
                    .font(.system(size: 15))
                    .foregroundColor(settings.colors.textPrimary)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
    }

    private func rowDivider(isDark: Bool) -> some View {
        Divider()
            .background(settings.colors.borderBase.opacity(isDark ? 0.3 : 0.2))
            .padding(.leading, 50)
    }

    // MARK: - Image Handling

    private func removeImage(for target: PickTarget) {
        if target == .avatar {
            avatarImage = nil
            avatarURL = ""
            avatarRemoved = true
            avatarUploadFailed = false
        } else {
            bannerImage = nil
            bannerURL = ""
            bannerRemoved = true
            bannerUploadFailed = false
        }
    }

    private func handlePicked(_ image: UIImage, target: PickTarget) async {
        // Show preview instantly
        await MainActor.run {
            if target == .avatar {
                avatarImage = image
                uploadingAvatar = true
                avatarUploadFailed = false
                avatarRemoved = false
            } else {
                bannerImage = image
                uploadingBanner = true
                bannerUploadFailed = false
                bannerRemoved = false
            }
        }

        guard let jpeg = preparedImageData(from: image, target: target) else {
            await MainActor.run {
                if target == .avatar { uploadingAvatar = false; avatarUploadFailed = true }
                else { uploadingBanner = false; bannerUploadFailed = true }
                toastStore.show("Could not process that image", type: .error)
            }
            return
        }

        do {
            let url = try await uploadImage(jpeg)
            await MainActor.run {
                if target == .avatar { avatarURL = url; uploadingAvatar = false }
                else { bannerURL = url; uploadingBanner = false }
                toastStore.show("Photo uploaded ✓", type: .success)
            }
        } catch {
            await MainActor.run {
                if target == .avatar { uploadingAvatar = false; avatarUploadFailed = true }
                else { uploadingBanner = false; bannerUploadFailed = true }
                toastStore.show("Upload failed — tap photo to retry", type: .error)
            }
        }
    }

    private func preparedImageData(from image: UIImage, target: PickTarget) -> Data? {
        let maxDimension: CGFloat = target == .avatar ? 512 : 1400
        let quality: CGFloat = target == .avatar ? 0.86 : 0.82
        let normalized = normalizedImage(image)
        let size = normalized.size
        let longestSide = max(size.width, size.height)
        let scale = longestSide > maxDimension ? (maxDimension / longestSide) : 1
        let outputImage: UIImage

        if scale < 1 {
            let targetSize = CGSize(
                width: max(1, floor(size.width * scale)),
                height: max(1, floor(size.height * scale))
            )
            let format = UIGraphicsImageRendererFormat.default()
            format.scale = 1
            outputImage = UIGraphicsImageRenderer(size: targetSize, format: format).image { _ in
                normalized.draw(in: CGRect(origin: .zero, size: targetSize))
            }
        } else {
            outputImage = normalized
        }

        return outputImage.jpegData(compressionQuality: quality)
    }

    private func normalizedImage(_ image: UIImage) -> UIImage {
        guard image.imageOrientation != .up else { return image }
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = image.scale
        return UIGraphicsImageRenderer(size: image.size, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: image.size))
        }
    }

    private func uploadImage(_ data: Data) async throws -> String {
        let signer = try? keyManager.makeSigner()
        let blossomServers = await BlossomServers.list(for: keyManager.publicKeyHex, relayPool: relayPool)
        var lastError: Error?

        for server in blossomServers {
            do {
                let uploader = BlossomUploader(serverURL: server, signer: signer)
                return try await uploader.upload(data: data, mimeType: "image/jpeg")
            } catch {
                lastError = error
            }
        }

        throw lastError ?? URLError(.badServerResponse)
    }

    // MARK: - Populate & Save

    private func populateFields() {
        // An account with no name gets its short npub as a stand-in; don't offer that as the
        // name to save, or saving would make the npub their name.
        let placeholder = currentProfile.map { NostrName.shortNpub($0.id) }
        let existing = currentProfile?.displayName ?? currentProfile?.username ?? ""
        displayName = existing == placeholder ? "" : existing
        bio = currentProfile?.bio ?? ""
        avatarURL = currentProfile?.avatarUrl ?? ""
        bannerURL = currentProfile?.bannerUrl ?? ""
        lightning = currentProfile?.lud16 ?? ""
        avatarRemoved = false
        bannerRemoved = false
    }

    private func waitForRelayConnection(timeout: TimeInterval = 5.0) async -> Bool {
        if await MainActor.run(body: { relayPool.connectedCount > 0 }) {
            return true
        }

        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            try? await Task.sleep(nanoseconds: 250_000_000)
            if await MainActor.run(body: { relayPool.connectedCount > 0 }) {
                return true
            }
        }

        return false
    }

    private func save() async {
        guard canSave else { return }
        // Block save if a photo was picked but upload failed
        if avatarUploadFailed || bannerUploadFailed {
            toastStore.show("Fix photo upload errors first", type: .error)
            return
        }
        await MainActor.run { isSaving = true }

        let name = displayName.trimmingCharacters(in: .whitespaces)
        let about = bio.trimmingCharacters(in: .whitespaces)
        let picture = avatarURL.trimmingCharacters(in: .whitespaces)
        let banner = bannerURL.trimmingCharacters(in: .whitespaces)
        let lud16 = lightning.trimmingCharacters(in: .whitespaces)

        do {
            let signer = try keyManager.makeSigner()
            let now = Int(Date().timeIntervalSince1970)
            guard await waitForRelayConnection() else {
                throw NSError(
                    domain: "MiniPod.ProfileEdit",
                    code: 1,
                    userInfo: [NSLocalizedDescriptionKey: "No relay connection available. Try again once relays reconnect."]
                )
            }

            // A kind-0 event replaces the whole profile. Starting from the latest one keeps
            // fields this screen doesn't edit, such as a NIP-05 address or website.
            let filter = NostrFilter(authors: [signer.publicKey], kinds: [NostrKind.metadata], limit: 1)
            let existing = await relayPool.queryWithStatus(filters: [filter], timeout: 5.0, eoseQuorum: 0.8)
            let latest = existing.events.max { $0.created_at < $1.created_at }
            guard latest != nil || existing.isComplete else {
                throw NSError(
                    domain: "MiniPod.ProfileEdit",
                    code: 2,
                    userInfo: [NSLocalizedDescriptionKey: "Couldn't load your current profile, so nothing was changed. Try again."]
                )
            }
            var metadata = latest
                .flatMap { $0.content.data(using: .utf8) }
                .flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]

            func setField(_ key: String, _ value: String) {
                metadata[key] = value.isEmpty ? nil : value
            }
            setField("display_name", name)
            setField("name", name)
            setField("about", about)
            setField("picture", picture)
            setField("banner", banner)
            setField("lud16", lud16)
            if avatarRemoved, picture.isEmpty { metadata["picture"] = "" }
            if bannerRemoved, banner.isEmpty { metadata["banner"] = "" }

            let contentData = try JSONSerialization.data(withJSONObject: metadata)
            let contentStr = String(data: contentData, encoding: .utf8) ?? "{}"
            let unsigned = UnsignedEvent(
                pubkey: signer.publicKey,
                created_at: now,
                kind: NostrKind.metadata,
                tags: [],
                content: contentStr
            )
            let signed = try await signer.sign(event: unsigned)
            guard await relayPool.publishConfirmed(event: signed) else {
                throw NSError(
                    domain: "MiniPod.ProfileEdit",
                    code: 3,
                    userInfo: [NSLocalizedDescriptionKey: "No relay accepted your profile. Try again."]
                )
            }

            // Notify parent immediately with new values (optimistic update)
            let savedAvatar = avatarURL.trimmingCharacters(in: .whitespaces)
            let savedBanner = bannerURL.trimmingCharacters(in: .whitespaces)
            let fallbackUsername = currentProfile?.username ?? String(signer.publicKey.prefix(8))
            ProfileService.persistLocalProfile(
                pubkey: signer.publicKey,
                username: name.isEmpty ? fallbackUsername : name,
                displayName: name.isEmpty ? nil : name,
                avatarUrl: savedAvatar.isEmpty ? nil : savedAvatar,
                bannerUrl: savedBanner.isEmpty ? nil : savedBanner,
                bio: about.isEmpty ? nil : about,
                lud16: lud16.isEmpty ? nil : lud16,
                updatedAt: now
            )
            await MainActor.run {
                onSaved((displayName: name, bio: about, avatarURL: savedAvatar, bannerURL: savedBanner))
                isSaving = false
                toastStore.show("Profile saved", type: .success)
                dismiss()
            }
        } catch {
            await MainActor.run {
                isSaving = false
                toastStore.show(error.localizedDescription, type: .error)
            }
        }
    }
}
