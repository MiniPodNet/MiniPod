import Foundation
import AVFoundation
import Combine

// MARK: - AudioRecorder
// Manages microphone capture using AVAudioEngine.
// Phase 6: Full waveform metering + real-time amplitude streaming.

enum AudioRecorderError: LocalizedError {
    case permissionDenied
    case engineStartFailed(Error)
    case noRecordingInProgress
    case fileCreationFailed

    var errorDescription: String? {
        switch self {
        case .permissionDenied:
            return "Microphone access denied. Enable it in Settings > Privacy > Microphone."
        case .engineStartFailed(let err):
            return "Audio engine failed to start: \(err.localizedDescription)"
        case .noRecordingInProgress:
            return "No recording is currently in progress."
        case .fileCreationFailed:
            return "Could not create a file to save the recording."
        }
    }
}

final class AudioRecorder: ObservableObject {
    @Published private(set) var isRecording = false
    @Published private(set) var elapsedSeconds: TimeInterval = 0
    @Published private(set) var amplitudeBars: [Float] = Array(repeating: 0.05, count: 30)

    private var engine: AVAudioEngine?
    private var audioFile: AVAudioFile?
    private var startDate: Date?
    private var timer: Timer?
    private var outputURL: URL?

    // MARK: - Request permission

    func requestPermission() async -> Bool {
        await withCheckedContinuation { continuation in
            AVAudioSession.sharedInstance().requestRecordPermission { granted in
                continuation.resume(returning: granted)
            }
        }
    }

    // MARK: - Start recording

    func startRecording() async throws -> URL {
        guard await requestPermission() else {
            throw AudioRecorderError.permissionDenied
        }

        try AudioSession.shared.activateForRecording()

        let fileName = "sharp_recording_\(Int(Date().timeIntervalSince1970)).m4a"
        let tempDir = FileManager.default.temporaryDirectory
        let fileURL = tempDir.appendingPathComponent(fileName)
        outputURL = fileURL

        let newEngine = AVAudioEngine()
        let inputNode = newEngine.inputNode
        let inputFormat = inputNode.outputFormat(forBus: 0)

        // Guard against a degenerate input format (sim with no mic routed, etc.).
        // Without this, installTap raises an NSException that bypasses Swift's
        // do/catch and SIGABRTs the app.
        guard inputFormat.sampleRate > 0, inputFormat.channelCount > 0 else {
            throw AudioRecorderError.engineStartFailed(
                NSError(domain: "AudioRecorder", code: -1, userInfo: [
                    NSLocalizedDescriptionKey: "No audio input available."
                ])
            )
        }

        // Compress to AAC at 32 kbps — same sample rate as input so no conversion
        // is needed. A 60-second voice note goes from ~5 MB (PCM) to ~240 KB.
        let compressionSettings: [String: Any] = [
            AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
            AVSampleRateKey: inputFormat.sampleRate,
            AVNumberOfChannelsKey: inputFormat.channelCount,
            AVEncoderBitRateKey: 32_000
        ]
        guard let file = try? AVAudioFile(
            forWriting: fileURL,
            settings: compressionSettings,
            commonFormat: .pcmFormatFloat32,
            interleaved: false
        ) else {
            throw AudioRecorderError.fileCreationFailed
        }

        audioFile = file

        // Pass nil so the engine uses the node's actual hardware format. Passing
        // a manually-fetched format risks a mismatch that raises NSException.
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: nil) { [weak self] buffer, _ in
            guard let self else { return }
            try? self.audioFile?.write(from: buffer)
            self.updateAmplitude(from: buffer)
        }

        do {
            try newEngine.start()
        } catch {
            throw AudioRecorderError.engineStartFailed(error)
        }

        engine = newEngine
        startDate = Date()

        await MainActor.run {
            isRecording = true
            elapsedSeconds = 0
            // A Timer only fires on a thread with a run loop, so it's created here on main.
            timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
                guard let self, let start = self.startDate else { return }
                self.elapsedSeconds = Date().timeIntervalSince(start)
            }
        }

        return fileURL
    }

    // MARK: - Stop recording

    func stopRecording() async throws -> (url: URL, duration: TimeInterval) {
        guard isRecording, let engine else {
            throw AudioRecorderError.noRecordingInProgress
        }

        await MainActor.run {
            timer?.invalidate()
            timer = nil
        }

        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        audioFile = nil
        self.engine = nil

        let duration = Date().timeIntervalSince(startDate ?? Date())
        startDate = nil

        await MainActor.run {
            isRecording = false
            amplitudeBars = Array(repeating: 0.05, count: 30)
        }

        try? AudioSession.shared.activateForPlayback()

        guard let url = outputURL else {
            throw AudioRecorderError.fileCreationFailed
        }

        return (url, duration)
    }

    // MARK: - Amplitude metering

    private func updateAmplitude(from buffer: AVAudioPCMBuffer) {
        guard let channelData = buffer.floatChannelData?[0] else { return }
        let frameLength = Int(buffer.frameLength)
        guard frameLength > 0 else { return }

        var rms: Float = 0
        for i in 0..<frameLength {
            rms += channelData[i] * channelData[i]
        }
        rms = sqrt(rms / Float(frameLength))
        let normalized = min(1.0, rms * 8)

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            var bars = self.amplitudeBars
            bars.removeFirst()
            bars.append(normalized)
            self.amplitudeBars = bars
        }
    }
}
