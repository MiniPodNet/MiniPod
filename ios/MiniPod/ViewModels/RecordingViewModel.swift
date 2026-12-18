import Foundation
import Combine
import AVFoundation

final class RecordingViewModel: ObservableObject {
    enum Phase { case idle, recording, preview, metadata, publishing, done }

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var elapsedSeconds: TimeInterval = 0
    @Published private(set) var amplitudeBars: [Float] = Array(repeating: 0.3, count: 30)
    @Published private(set) var recordedFileURL: URL?
    @Published private(set) var finalDuration: TimeInterval = 0
    @Published private(set) var errorMessage: String?
    @Published private(set) var uploadProgress: Double = 0
    @Published var title: String = ""
    @Published var description: String = ""
    @Published var tags: [String] = []
    /// The language spoken in the clip (ISO-639-1), published with it.
    var language: String?

    private let recorder: AudioRecorder
    private let relayPool: RelayPool
    private let keyManager: KeyManager
    private(set) var replyTo: AudioPost?
    private var cancellables = Set<AnyCancellable>()

    init(
        recorder: AudioRecorder = AudioRecorder(),
        relayPool: RelayPool,
        keyManager: KeyManager,
        replyTo: AudioPost? = nil
    ) {
        self.recorder = recorder
        self.relayPool = relayPool
        self.keyManager = keyManager
        self.replyTo = replyTo

        recorder.$elapsedSeconds
            .receive(on: DispatchQueue.main)
            .sink { [weak self] elapsed in
                guard let self, self.phase == .recording else { return }
                self.elapsedSeconds = elapsed
            }
            .store(in: &cancellables)

        recorder.$amplitudeBars
            .receive(on: DispatchQueue.main)
            .sink { [weak self] bars in
                self?.amplitudeBars = bars
            }
            .store(in: &cancellables)
    }

    func startRecording() async {
        await MainActor.run { self.errorMessage = nil }
        do {
            let url = try await recorder.startRecording()
            await MainActor.run {
                self.recordedFileURL = url
                self.elapsedSeconds = 0
                self.finalDuration = 0
                self.phase = .recording
            }
        } catch {
            await MainActor.run {
                self.errorMessage = error.localizedDescription
            }
        }
    }

    func stopRecording() async throws {
        let result = try await recorder.stopRecording()
        await MainActor.run {
            self.recordedFileURL = result.url
            self.finalDuration = result.duration
            self.elapsedSeconds = result.duration
            self.phase = .preview
        }
    }

    func publishPost() async throws {
        guard let fileURL = recordedFileURL else {
            throw RecordingError.noRecording
        }

        await MainActor.run {
            self.errorMessage = nil
            self.uploadProgress = 0
            self.phase = .publishing
        }

        do {
            let signer = try keyManager.makeSigner()
            let blossomServers = await BlossomServers.list(for: signer.publicKey, relayPool: relayPool)
            let mimeType = mimeType(for: fileURL)

            var uploadedAudioURL: String?
            var lastUploadError: Error?

            for server in blossomServers {
                do {
                    let uploader = BlossomUploader(serverURL: server, signer: signer)
                    uploadedAudioURL = try await uploader.upload(
                        fileURL: fileURL,
                        mimeType: mimeType,
                        onProgress: { [weak self] fraction in
                            self?.uploadProgress = fraction
                        }
                    )
                    break
                } catch {
                    lastUploadError = error
                }
            }

            guard let audioURL = uploadedAudioURL else {
                throw lastUploadError ?? BlossomError.noServerConfigured
            }

            let now = Int(Date().timeIntervalSince1970)
            let eventTags: [[String]]
            let kind: Int
            let content: String

            if let replyTo {
                // 31338 is in the addressable range (30000-39999): without a unique "d" tag every
                // reply by the same person would replace the previous one on relays.
                eventTags = [
                    ["d", UUID().uuidString.lowercased()],
                    ["url", audioURL],
                    ["duration", String(max(1, Int(finalDuration.rounded())))],
                    ["e", replyTo.id],
                    ["p", replyTo.pubkey]
                ]
                kind = NostrKind.voiceComment
                content = audioURL
            } else {
                var tags: [[String]] = [
                    ["url", audioURL],
                    ["duration", String(max(1, Int(finalDuration.rounded())))]
                ]
                if !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    tags.append(["title", title.trimmingCharacters(in: .whitespacesAndNewlines)])
                }
                if !description.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    tags.append(["summary", description.trimmingCharacters(in: .whitespacesAndNewlines)])
                }
                // Hashtags chosen for the clip, plus any typed in the title.
                var seenTags = Set<String>()
                for tag in self.tags + MPHashtags.inText(title) {
                    let trimmed = tag.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                    if !trimmed.isEmpty, seenTags.insert(trimmed).inserted { tags.append(["t", trimmed]) }
                }
                if let language {
                    tags.append(["L", "ISO-639-1"])
                    tags.append(["l", language, "ISO-639-1"])
                }
                eventTags = tags
                kind = NostrKind.audioPost
                // NIP-A0: a voice clip's content is its audio link (the title is a tag). With the
                // title here, other Nostr apps couldn't play the clip.
                content = audioURL
            }

            let unsigned = UnsignedEvent(
                pubkey: signer.publicKey,
                created_at: now,
                kind: kind,
                tags: eventTags,
                content: content
            )
            let event = try await signer.sign(event: unsigned)
            guard await relayPool.publishConfirmed(event: event) else {
                throw RecordingError.notPublished
            }

            try? FileManager.default.removeItem(at: fileURL)
            await MainActor.run { self.phase = .done }
        } catch {
            await MainActor.run {
                self.errorMessage = error.localizedDescription
                self.phase = replyTo != nil ? .preview : .metadata
            }
            throw error
        }
    }

    func saveDraft(store: DraftStore) async throws {
        guard let fileURL = recordedFileURL else { throw RecordingError.noRecording }
        try store.save(
            recordingURL: fileURL,
            duration: finalDuration,
            title: title,
            description: description,
            tags: tags
        )
        await MainActor.run {
            phase = .idle
            title = ""
            description = ""
            tags = []
            recordedFileURL = nil
            elapsedSeconds = 0
            finalDuration = 0
            errorMessage = nil
            amplitudeBars = Array(repeating: 0.3, count: 30)
        }
    }

    /// Import an existing audio file from the device (Files app, iCloud Drive, etc.)
    /// instead of recording. Copies it into the app's temp directory, reads its
    /// duration, and advances to the preview phase so the normal publish/draft
    /// flow can take over.
    func importAudioFile(from sourceURL: URL) async {
        await MainActor.run {
            self.errorMessage = nil
        }

        // Files picked outside the app sandbox are security-scoped.
        let needsAccess = sourceURL.startAccessingSecurityScopedResource()
        defer { if needsAccess { sourceURL.stopAccessingSecurityScopedResource() } }

        do {
            // Uploads are read into memory, so very large files are refused up front.
            let size = (try? sourceURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            guard size <= 100 * 1024 * 1024 else { throw RecordingError.invalidAudioFile }

            let ext = sourceURL.pathExtension.isEmpty ? "m4a" : sourceURL.pathExtension
            let fileName = "sharp_import_\(Int(Date().timeIntervalSince1970)).\(ext)"
            let destURL = FileManager.default.temporaryDirectory.appendingPathComponent(fileName)
            if FileManager.default.fileExists(atPath: destURL.path) {
                try FileManager.default.removeItem(at: destURL)
            }
            // Its hidden details (names, artwork, where and when it was made) are removed: they'd be
            // published with it. A file whose size wasn't known up front is checked once read.
            let original = try Data(contentsOf: sourceURL, options: .mappedIfSafe)
            guard original.count <= 100 * 1024 * 1024 else { throw RecordingError.invalidAudioFile }
            try AudioTags.strip(original).write(to: destURL)

            let asset = AVURLAsset(url: destURL)
            let duration = try await asset.load(.duration)
            let seconds = CMTimeGetSeconds(duration)
            guard seconds.isFinite, seconds > 0 else {
                try? FileManager.default.removeItem(at: destURL)
                throw RecordingError.invalidAudioFile
            }

            await MainActor.run {
                self.recordedFileURL = destURL
                self.finalDuration = seconds
                self.elapsedSeconds = seconds
                self.phase = .preview
            }
        } catch {
            await MainActor.run {
                self.errorMessage = (error as? RecordingError)?.errorDescription
                    ?? (error as? AudioTagsError)?.errorDescription
                    ?? "Couldn't import that audio file."
            }
        }
    }

    func discard() {
        if recorder.isRecording {
            Task { try? await recorder.stopRecording() }
        }

        if let fileURL = recordedFileURL {
            try? FileManager.default.removeItem(at: fileURL)
        }

        phase = .idle
        title = ""
        description = ""
        tags = []
        recordedFileURL = nil
        elapsedSeconds = 0
        finalDuration = 0
        errorMessage = nil
        uploadProgress = 0
        amplitudeBars = Array(repeating: 0.3, count: 30)
    }

    func mimeType(for fileURL: URL) -> String {
        switch fileURL.pathExtension.lowercased() {
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "ogg", "oga": return "audio/ogg"
        case "opus": return "audio/opus"
        case "aac": return "audio/aac"
        case "m4a", "mp4": return "audio/mp4"
        default: return "audio/m4a"
        }
    }
}

enum RecordingError: LocalizedError {
    case noRecording
    case invalidAudioFile
    case notPublished

    var errorDescription: String? {
        switch self {
        case .noRecording:
            return "No recording found to publish."
        case .invalidAudioFile:
            return "That file isn't a valid audio file, or it's larger than 100 MB."
        case .notPublished:
            return "No relay accepted your post. Check your connection and try again."
        }
    }
}
