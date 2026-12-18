import SwiftUI
import AVFoundation
import UIKit

// MARK: - Share as video
// A short portrait video of a clip: the cassette turning with the clip's sound, who it's from,
// and a "Get MiniPod" card at the end. Shared as a file, it plays inside any chat app (WhatsApp
// included) and in stories, where a link would only show a picture. Made on the phone: the
// clip's sound and the frames never go to a MiniPod server.

/// Makes the video and shows how far along it is.
@MainActor
final class ClipVideoShare: ObservableObject {
    static let shared = ClipVideoShare()

    /// 0...1 while a video is being made, nil otherwise.
    @Published private(set) var progress: Double?
    private var task: Task<Void, Never>?

    func share(_ post: AudioPost, link: URL?, onError: @escaping () -> Void) {
        guard progress == nil else { return }
        progress = 0
        task = Task { @MainActor in
            defer { progress = nil; task = nil }
            do {
                let file = try await ClipVideoMaker.make(post: post) { [weak self] p in
                    if self?.task?.isCancelled == false { self?.progress = p }
                }
                try Task.checkCancellation()
                let text = "Listen on MiniPod: \(link?.absoluteString ?? "https://minipod.net")"
                Self.present([file, text])
            } catch is CancellationError {
            } catch {
                onError()
            }
        }
    }

    func cancel() {
        task?.cancel()
        progress = nil
    }

    private static func present(_ items: [Any]) {
        let vc = UIActivityViewController(activityItems: items, applicationActivities: nil)
        ShareSheet.present(vc)
    }
}

/// Shows a share sheet over whatever is on screen. On iPad a share sheet must point at something
/// (without that it crashes), so there it opens in the middle of the screen without an arrow.
@MainActor
enum ShareSheet {
    static func present(_ vc: UIActivityViewController) {
        guard let scene = UIApplication.shared.connectedScenes.first(where: { $0.activationState == .foregroundActive }) as? UIWindowScene
                ?? UIApplication.shared.connectedScenes.first as? UIWindowScene,
              var top = scene.windows.first(where: \.isKeyWindow)?.rootViewController ?? scene.windows.first?.rootViewController
        else { return }
        while let next = top.presentedViewController { top = next }
        if let popover = vc.popoverPresentationController {
            popover.sourceView = top.view
            popover.sourceRect = CGRect(x: top.view.bounds.midX, y: top.view.bounds.midY, width: 0, height: 0)
            popover.permittedArrowDirections = []
        }
        top.present(vc, animated: true)
    }
}

/// "Making video 42%" with Cancel, shown above the tab bar while a video is being made.
struct ClipVideoProgressBanner: View {
    @Environment(\.mpPalette) private var palette
    @ObservedObject var share = ClipVideoShare.shared

    var body: some View {
        if let p = share.progress {
            HStack(spacing: 10) {
                ProgressView(value: p).tint(palette.signal).frame(width: 70)
                Text("Making video \(Int(p * 100))%")
                    .font(.system(size: 14, weight: .semibold)).monospacedDigit()
                    .foregroundColor(palette.text)
                Button("Cancel") { share.cancel() }
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(palette.signal)
            }
            .padding(.horizontal, 16).padding(.vertical, 10)
            .background(Capsule().fill(palette.background))
            .mpGlassCapsule()
            .padding(.bottom, 104)
            .transition(.move(edge: .bottom).combined(with: .opacity))
            .accessibilityElement(children: .combine)
            .accessibilityLabel("Making video, \(Int(p * 100)) percent")
        }
    }
}

@MainActor
enum ClipVideoMaker {
    static let size = CGSize(width: 720, height: 1280)
    static let fps: Int32 = 24
    /// Seconds of "Get MiniPod" after the clip.
    static let endSeconds = 2.5
    /// Where the cassette sits on the card (top-left origin), the same shape as on screen.
    /// Where the turning cassette sits in each frame: inside the card, as in the app.
    static let cassetteRect: CGRect = {
        let s = ClipVideoCard.scale, o = ClipVideoCard.origin
        return CGRect(x: o.x + ClipVideoCard.deckOrigin.x * s, y: o.y + ClipVideoCard.deckOrigin.y * s,
                      width: ClipVideoCard.deckWidth * s, height: MPCassetteScreen.height * s)
    }()

    enum Failure: Error { case noAudio, writer }

    static func make(post: AudioPost, onProgress: @escaping (Double) -> Void) async throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("clip-video", isDirectory: true)
        try? FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let audioFile = try await downloadAudio(post, into: dir)
        let audio = AVURLAsset(url: audioFile)
        let seconds = try await audio.load(.duration).seconds
        guard seconds.isFinite, seconds > 0.5 else { throw Failure.noAudio }
        let duration = min(seconds, 15 * 60)
        onProgress(0.03)

        let avatar = await loadImage(post.avatarUrl)
        let out = dir.appendingPathComponent(fileName(for: post))
        try await write(post: post, avatar: avatar, audio: audio, duration: duration, to: out) { onProgress(0.03 + $0 * 0.97) }
        try? FileManager.default.removeItem(at: audioFile)
        onProgress(1)
        return out
    }

    // MARK: Audio and pictures

    private static func downloadAudio(_ post: AudioPost, into dir: URL) async throws -> URL {
        guard let url = URLSafety.publicHTTPS(post.audioUrl) else { throw Failure.noAudio }
        let (tmp, response) = try await URLSession.shared.download(from: url)
        if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) { throw Failure.noAudio }
        var ext = url.pathExtension.lowercased()
        if ext.isEmpty || ext.count > 4 {
            switch response.mimeType ?? "" {
            case let m where m.contains("mpeg"): ext = "mp3"
            case let m where m.contains("wav"): ext = "wav"
            case let m where m.contains("aac"): ext = "aac"
            case let m where m.contains("video"): ext = "mp4"
            default: ext = "m4a"
            }
        }
        let file = dir.appendingPathComponent("audio.\(ext)")
        try FileManager.default.moveItem(at: tmp, to: file)
        return file
    }

    private static func loadImage(_ string: String?) async -> UIImage? {
        guard let string, let url = URLSafety.publicHTTPS(string),
              let (data, _) = try? await URLSession.shared.data(from: url) else { return nil }
        return UIImage(data: data)
    }

    private static func fileName(for post: AudioPost) -> String {
        let allowed = CharacterSet.alphanumerics.union(.whitespaces)
        let cleaned = String(post.title.unicodeScalars.filter { allowed.contains($0) }).trimmingCharacters(in: .whitespaces)
        let base = cleaned.isEmpty ? "MiniPod clip" : String(cleaned.prefix(40))
        return "\(base).mp4"
    }

    // MARK: Frames and sound
    // One pass: each frame is drawn and written with the sound up to that point, so there's no
    // second encode. About 1 MB for every 10 seconds.

    private static func write(post: AudioPost, avatar: UIImage?, audio: AVURLAsset, duration: Double, to url: URL,
                              onProgress: (Double) -> Void) async throws {
        let width = Int(size.width), height = Int(size.height)
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: width,
            AVVideoHeightKey: height,
            AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: 650_000, AVVideoMaxKeyFrameIntervalKey: Int(fps) * 4]
        ])
        input.expectsMediaDataInRealTime = false
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height
        ])
        guard writer.canAdd(input) else { throw Failure.writer }
        writer.add(input)

        // The clip's sound, read as plain samples and written as AAC alongside the frames.
        guard let track = try await audio.loadTracks(withMediaType: .audio).first else { throw Failure.noAudio }
        let reader = try AVAssetReader(asset: audio)
        let pcm = AVAssetReaderTrackOutput(track: track, outputSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVSampleRateKey: 44_100,
            AVNumberOfChannelsKey: 2,
            AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false,
            AVLinearPCMIsNonInterleaved: false
        ])
        guard reader.canAdd(pcm) else { throw Failure.noAudio }
        reader.add(pcm)
        let sound = AVAssetWriterInput(mediaType: .audio, outputSettings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 44_100,
            AVNumberOfChannelsKey: 2,
            AVEncoderBitRateKey: 96_000
        ])
        sound.expectsMediaDataInRealTime = false
        guard writer.canAdd(sound) else { throw Failure.writer }
        writer.add(sound)

        guard reader.startReading() else { throw reader.error ?? Failure.noAudio }
        guard writer.startWriting() else { throw writer.error ?? Failure.writer }
        writer.startSession(atSourceTime: .zero)

        var pending: CMSampleBuffer?
        var soundDone = false
        let audioEnd = CMTime(seconds: duration, preferredTimescale: 44_100)
        /// Writes sound up to `time` (a little ahead of the frames, so neither track waits).
        func pumpSound(until time: Double) {
            while !soundDone, sound.isReadyForMoreMediaData {
                if pending == nil { pending = pcm.copyNextSampleBuffer() }
                guard let sample = pending, CMSampleBufferGetPresentationTimeStamp(sample) < audioEnd else {
                    sound.markAsFinished(); soundDone = true; reader.cancelReading(); return
                }
                guard CMSampleBufferGetPresentationTimeStamp(sample).seconds <= time else { return }
                guard sound.append(sample) else { soundDone = true; return }
                pending = nil
            }
        }

        guard let card = render(ClipVideoCard(post: post, avatar: avatar), opaque: true),
              let end = render(ClipVideoEndCard(), opaque: true) else { throw Failure.writer }

        let length = Int(duration.rounded())
        let total = Int((duration + endSeconds) * Double(fps))
        let dt = 1 / Double(fps)
        var angleL = 0.0, angleR = 40.0
        var endBuffer: CVPixelBuffer?

        for i in 0..<total {
            try Task.checkCancellation()
            let t = Double(i) * dt
            pumpSound(until: t + 0.5)
            while !input.isReadyForMoreMediaData {
                pumpSound(until: t + 2)
                try await Task.sleep(nanoseconds: 3_000_000)
            }
            let buffer: CVPixelBuffer
            if t < duration {
                let progress = t / duration
                let (rL, rR) = MPCassetteScreen.reelRadii(progress: progress)
                angleL += 60 / Double(rL) * dt * 57.3
                angleR += 60 / Double(rR) * dt * 57.3
                let deck = MPCassetteScreen(seed: ListenCard.seed(post.id), progress: progress, isPlaying: true,
                                            elapsed: Int(t), length: length, reelAngles: (angleL, angleR))
                    .frame(width: ClipVideoCard.deckWidth, height: MPCassetteScreen.height)
                guard let deckImage = render(deck, scale: ClipVideoCard.scale, opaque: false),
                      let b = pixelBuffer(pool: adaptor.pixelBufferPool, draw: { ctx in
                          ctx.draw(card, in: CGRect(origin: .zero, size: size))
                          let r = cassetteRect
                          ctx.draw(deckImage, in: CGRect(x: r.minX, y: size.height - r.maxY, width: r.width, height: r.height))
                      }) else { throw Failure.writer }
                buffer = b
            } else {
                if endBuffer == nil {
                    endBuffer = pixelBuffer(pool: adaptor.pixelBufferPool) { ctx in
                        ctx.draw(end, in: CGRect(origin: .zero, size: size))
                    }
                }
                guard let b = endBuffer else { throw Failure.writer }
                buffer = b
            }
            guard adaptor.append(buffer, withPresentationTime: CMTime(value: Int64(i), timescale: fps)) else {
                throw writer.error ?? Failure.writer
            }
            if i % 12 == 0 {
                onProgress(Double(i) / Double(total))
                await Task.yield()
            }
        }
        input.markAsFinished()
        while !soundDone {
            pumpSound(until: .infinity)
            if !soundDone { try await Task.sleep(nanoseconds: 3_000_000) }
        }
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? Failure.writer }
    }

    private static func render<V: View>(_ view: V, scale: CGFloat = 1, opaque: Bool) -> CGImage? {
        let renderer = ImageRenderer(content: view.environment(\.colorScheme, .dark))
        renderer.scale = scale
        renderer.isOpaque = opaque
        return renderer.cgImage
    }

    private static func pixelBuffer(pool: CVPixelBufferPool?, draw: (CGContext) -> Void) -> CVPixelBuffer? {
        var buffer: CVPixelBuffer?
        if let pool {
            CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer)
        } else {
            CVPixelBufferCreate(nil, Int(size.width), Int(size.height), kCVPixelFormatType_32BGRA, nil, &buffer)
        }
        guard let buffer else { return nil }
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let ctx = CGContext(data: CVPixelBufferGetBaseAddress(buffer),
                                  width: Int(size.width), height: Int(size.height), bitsPerComponent: 8,
                                  bytesPerRow: CVPixelBufferGetBytesPerRow(buffer),
                                  space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue)
        else { return nil }
        ctx.interpolationQuality = .high
        draw(ctx)
        return buffer
    }

}

// MARK: - The video's pictures

/// Everything that stays still while the clip plays: the same cassette card as in the app (header,
/// cassette shell, keys and actions in the metal frame). The cassette is drawn on top each frame.
struct ClipVideoCard: View {
    let post: AudioPost
    let avatar: UIImage?
    @Environment(\.mpPalette) private var palette

    /// The card is laid out at phone size and scaled up into the 720×1280 video.
    static let width: CGFloat = 360
    static let scale: CGFloat = 1.8
    static let origin = CGPoint(x: (ClipVideoMaker.size.width - width * scale) / 2, y: 270)
    static let headerHeight: CGFloat = 100
    static let deckWidth: CGFloat = width - 2 * 9 - 2 * 6
    /// The cassette's top-left corner inside the card.
    static let deckOrigin = CGPoint(x: 9 + 6, y: 9 + headerHeight + 6 + 6)

    var body: some View {
        ZStack(alignment: .topLeading) {
            LinearGradient(colors: [Color(hex: 0x1C130C), Color(hex: 0x050505), .black], startPoint: .top, endPoint: .bottom)
            Circle().fill(palette.signal.opacity(0.12)).frame(width: 900).blur(radius: 140).position(x: 360, y: 640)

            HStack(spacing: 16) {
                MPLogoMark(size: 60)
                Text("MiniPod").font(.system(size: 40, weight: .bold, design: .rounded)).foregroundColor(.white)
            }
            .frame(width: ClipVideoMaker.size.width)
            .position(x: 360, y: 150)

            card
                .scaleEffect(Self.scale, anchor: .topLeading)
                .offset(x: Self.origin.x, y: Self.origin.y)

            VStack(spacing: 10) {
                Text("Listen on MiniPod").font(.system(size: 36, weight: .bold)).foregroundColor(palette.signal)
                Text("minipod.net").font(.system(size: 30, weight: .medium)).foregroundColor(Color(hex: 0x9A9A95))
            }
            .frame(width: ClipVideoMaker.size.width)
            .position(x: 360, y: 1130)
        }
        .frame(width: ClipVideoMaker.size.width, height: ClipVideoMaker.size.height)
    }

    private var card: some View {
        VStack(alignment: .leading, spacing: 6) {
            header
            // The cassette goes here, drawn each frame.
            Color.clear
                .frame(width: Self.deckWidth, height: MPCassetteScreen.height)
                .padding(6)
                .background(RoundedRectangle(cornerRadius: 20, style: .continuous)
                    .fill(LinearGradient(colors: [palette.shellBottom, palette.shellTop], startPoint: .top, endPoint: .bottom)))
                .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
            VStack(spacing: 0) {
                HStack(spacing: 10) {
                    key { Text("1.0×").font(.system(size: 15.5, weight: .semibold)).foregroundColor(palette.text).frame(width: 84) }
                    key(glow: true) {
                        Image(systemName: "pause.fill").font(.system(size: 21, weight: .semibold))
                            .foregroundColor(palette.signal).frame(maxWidth: .infinity)
                    }
                    key {
                        HStack(spacing: 7) {
                            Image(systemName: "mic").font(.system(size: 16, weight: .medium))
                            Text("Reply").font(.system(size: 16, weight: .semibold))
                        }
                        .foregroundColor(palette.text).frame(width: 108)
                    }
                }
                Rectangle().fill(palette.rim).frame(height: 1).padding(.top, 9)
                HStack {
                    ForEach(["heart", "bubble.left", "arrow.2.squarepath", "bolt", "bookmark", "square.and.arrow.up"], id: \.self) { icon in
                        Image(systemName: icon).font(.system(size: 17)).foregroundColor(palette.text).frame(maxWidth: .infinity)
                    }
                }
                .frame(height: 38)
            }
            .padding(.horizontal, 10)
            .padding(.top, 7)
            .modifier(MPCassettePanel(radius: 16))
        }
        .padding(9)
        .frame(width: Self.width)
        .background(MPCassetteFrame())
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 7) {
                Group {
                    if let avatar {
                        Image(uiImage: avatar).resizable().scaledToFill()
                    } else {
                        Text(String(post.username.prefix(1)).uppercased())
                            .font(.system(size: 13, weight: .bold)).foregroundColor(.white)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .background(Color(hex: 0x3A3A3E))
                    }
                }
                .frame(width: 26, height: 26)
                .clipShape(Circle())
                Text(post.username.isEmpty ? "On MiniPod" : post.username)
                    .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text).lineLimit(1)
                Spacer(minLength: 4)
                HStack(spacing: 4) {
                    Image(systemName: "globe").font(.system(size: 11))
                    Text("Public").font(.system(size: 12))
                }
                .foregroundColor(palette.text)
                .padding(.horizontal, 9).padding(.vertical, 3)
                .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
            }
            Text(post.title.isEmpty ? "A voice clip" : post.title)
                .font(.system(size: 18.5, weight: .bold)).tracking(-0.3)
                .foregroundColor(palette.hiText)
                .lineLimit(2).minimumScaleFactor(0.8)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .frame(width: Self.width - 18, height: Self.headerHeight, alignment: .topLeading)
        .modifier(MPCassettePanel())
    }

    @ViewBuilder
    private func key<Label: View>(glow: Bool = false, @ViewBuilder _ label: () -> Label) -> some View {
        label()
            .frame(height: 38)
            .background(RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(glow ? palette.signal : palette.rim, lineWidth: glow ? 2 : 1))
            .shadow(color: glow ? palette.signal.opacity(0.45) : .clear, radius: 9)
            .shadow(color: .black.opacity(0.45), radius: 0, y: 4)
    }
}

/// The last seconds: how to get MiniPod.
private struct ClipVideoEndCard: View {
    private let orange = Color(hex: 0xFF6B1A)

    var body: some View {
        ZStack {
            LinearGradient(colors: [Color(hex: 0x1C130C), .black], startPoint: .top, endPoint: .bottom)
            VStack(spacing: 26) {
                MPLogoMark(size: 170)
                Text("Get MiniPod").font(.system(size: 72, weight: .bold, design: .rounded)).foregroundColor(.white)
                Text("Voice clips and private voice chats")
                    .font(.system(size: 34)).foregroundColor(Color(hex: 0xC9C9C4))
                Text("Free on iPhone and Android")
                    .font(.system(size: 30)).foregroundColor(Color(hex: 0x9A9A95))
                Text("minipod.net")
                    .font(.system(size: 44, weight: .bold)).foregroundColor(orange)
                    .padding(.top, 20)
            }
            .multilineTextAlignment(.center)
        }
        .frame(width: ClipVideoMaker.size.width, height: ClipVideoMaker.size.height)
    }
}

#if DEBUG
// MARK: - Link picture (development only)
// `-mpRenderLinkPicture` writes the 1200×630 picture link previews use (og:image) to the app's
// tmp folder as link-cassette.png, drawn with the same cassette as the app.
extension ClipVideoMaker {
    static func renderLinkPicture() {
        let view = ZStack {
            LinearGradient(colors: [Color(hex: 0x1C130C), .black], startPoint: .top, endPoint: .bottom)
            VStack(spacing: 34) {
                HStack {
                    HStack(spacing: 16) {
                        MPLogoMark(size: 76)
                        Text("MiniPod").font(.system(size: 48, weight: .bold, design: .rounded)).foregroundColor(.white)
                    }
                    Spacer()
                    Text("Tap to listen").font(.system(size: 40, weight: .semibold)).foregroundColor(Color(hex: 0xFF6B1A))
                }
                ZStack {
                    MPCassetteScreen(seed: ListenCard.seed("minipod-link"), progress: 0.32, isPlaying: true, elapsed: 0, length: 0,
                                     reelAngles: (20, 75), statusOverride: "VOICE CLIP")
                        .frame(width: 340)
                        .scaleEffect(1040 / 340)
                        .frame(width: 1040, height: 1040 * MPCassetteScreen.height / 340)
                    Circle().fill(Color(hex: 0xFF6B1A)).frame(width: 124, height: 124)
                        .overlay(Image(systemName: "play.fill").font(.system(size: 52)).foregroundColor(Color(hex: 0x1A0A00)).offset(x: 5))
                        .offset(y: -18)
                }
            }
            .padding(.horizontal, 80)
        }
        .frame(width: 1200, height: 630)
        let renderer = ImageRenderer(content: view.environment(\.colorScheme, .dark))
        renderer.scale = 1
        renderer.isOpaque = true
        guard let image = renderer.uiImage, let data = image.pngData() else { return }
        try? data.write(to: FileManager.default.temporaryDirectory.appendingPathComponent("link-cassette.png"))
    }
}
#endif
