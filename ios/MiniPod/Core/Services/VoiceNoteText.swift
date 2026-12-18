import AVFoundation
import Foundation
import Speech
#if canImport(UIKit)
import UIKit
#endif

// MARK: - Text for voice notes
// "Show text" turns a private voice note into words, on this phone only (on-device speech
// recognition), so a note can be read in a meeting. Nothing is sent anywhere. The words are kept
// on this phone so they show again next time.

@MainActor
final class VoiceNoteText: ObservableObject {
    static let shared = VoiceNoteText()
    private static let storeKey = "minipod.noteText"

    @Published private(set) var texts: [String: String] = [:]
    @Published private(set) var working: Set<String> = []

    private init() {
        texts = UserDefaults.standard.dictionary(forKey: Self.storeKey) as? [String: String] ?? [:]
    }

    enum Failure: LocalizedError {
        case notAllowed, notOnThisPhone, nothingHeard
        var errorDescription: String? {
            switch self {
            case .notAllowed: return "Allow Speech Recognition for MiniPod in iPhone Settings to see the text."
            case .notOnThisPhone: return "This phone can't make text for this language without sending it away, so MiniPod won't."
            case .nothingHeard: return "No words were found in this note."
            }
        }
    }

    func text(for id: String) -> String? { texts[id] }

    /// Makes the text from the note's audio file (already on the phone).
    func make(id: String, file: URL) async throws {
        guard texts[id] == nil, !working.contains(id) else { return }
        working.insert(id)
        defer { working.remove(id) }
        guard await Self.allowed() else { throw Failure.notAllowed }
        guard let recognizer = SFSpeechRecognizer() ?? SFSpeechRecognizer(locale: Locale(identifier: "en-US")),
              recognizer.supportsOnDeviceRecognition else { throw Failure.notOnThisPhone }
        let request = SFSpeechURLRecognitionRequest(url: file)
        request.requiresOnDeviceRecognition = true   // never leaves the phone
        request.shouldReportPartialResults = false
        let words: String = try await withCheckedThrowingContinuation { continuation in
            var finished = false
            recognizer.recognitionTask(with: request) { result, error in
                guard !finished else { return }
                if let result, result.isFinal {
                    finished = true
                    continuation.resume(returning: result.bestTranscription.formattedString)
                } else if let error {
                    finished = true
                    continuation.resume(throwing: error)
                }
            }
        }
        let trimmed = words.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw Failure.nothingHeard }
        texts[id] = trimmed
        if texts.count > 400 { texts.remove(at: texts.startIndex) }
        UserDefaults.standard.set(texts, forKey: Self.storeKey)
    }

    func clear() {
        texts = [:]
        UserDefaults.standard.removeObject(forKey: Self.storeKey)
    }

    func hide(_ id: String) {
        texts[id] = nil
        UserDefaults.standard.set(texts, forKey: Self.storeKey)
    }

    static func allowed() async -> Bool {
        switch SFSpeechRecognizer.authorizationStatus() {
        case .authorized: return true
        case .notDetermined:
            return await withCheckedContinuation { c in SFSpeechRecognizer.requestAuthorization { c.resume(returning: $0 == .authorized) } }
        default: return false
        }
    }
}

// MARK: - Hands-free
// "Hey MiniPod, next": the phone itself listens for the name and a few simple commands while MiniPod is
// open. The sound goes to on-device speech recognition only. It's never saved, sent or logged, and
// Google isn't involved. Off until the person turns it on, and off again each time the app starts.

enum HandsFreeCommand: String {
    case play, stop, next, back, messages
}

/// Finds the name and the command in what was heard.
enum HandsFreeWords {
    /// Speech recognition doesn't know the word "MiniPod", so these are the ways it writes it.
    private static let name = try? NSRegularExpression(
        pattern: #"\b(?:hey|hay|hi|okay|ok) (?:mini|minnie|many|mimi) ?(?:pods?|pot|pad|part|port|board|pop|park)\b"#)

    static func plain(_ text: String) -> String {
        text.lowercased().replacingOccurrences(of: "’", with: "'")
            .components(separatedBy: CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "'")).inverted)
            .filter { !$0.isEmpty }.joined(separator: " ")
    }

    /// What was said after the last "Hey MiniPod"; nil when the name wasn't said.
    static func afterName(_ text: String) -> String? {
        let text = plain(text)
        guard let last = name?.matches(in: text, range: NSRange(text.startIndex..., in: text)).last,
              let range = Range(last.range, in: text) else { return nil }
        return text[range.upperBound...].trimmingCharacters(in: .whitespaces)
    }

    static func command(_ said: String) -> HandsFreeCommand? {
        let words = plain(said).split(separator: " ").map(String.init)
        // Commands are short. A longer sentence is talk or a question.
        guard !words.isEmpty, words.count <= 9 else { return nil }
        let has = { (options: String...) in options.contains { words.contains($0) } }
        if has("don't", "not", "never") { return nil }
        if has("stop", "pause", "quiet") { return .stop }
        if has("message", "messages", "notes") { return has("play", "listen", "hear", "read") ? .messages : nil }
        if has("back", "previous") { return .back }
        if has("next", "skip") { return .next }
        if has("play", "continue", "resume") { return .play }
        return nil
    }
}

@MainActor
final class HandsFree: ObservableObject {
    static let shared = HandsFree()

    /// waiting: for the name. awake: it heard its name and waits for the command. resting: something
    /// else has the microphone, or MiniPod isn't on screen.
    enum Phase { case off, waiting, awake, resting }
    @Published private(set) var phase: Phase = .off
    var isOn: Bool { phase != .off }

    /// What to do; nil when it heard its name but not a command it knows.
    var onCommand: ((HandsFreeCommand?) -> Void)?
    /// Quiets the clip while the person speaks to it.
    var onAwake: ((Bool) -> Void)?
    /// It had to turn itself off; says why.
    var onProblem: ((String) -> Void)?

    private let words = SFSpeechRecognizer(locale: Locale(identifier: Locale.current.identifier.hasPrefix("en") ? Locale.current.identifier : "en-US"))
        ?? SFSpeechRecognizer(locale: Locale(identifier: "en-US"))
    private var engine: AVAudioEngine?
    private let ear = Ear()
    private var task: SFSpeechRecognitionTask?
    /// Answers from an earlier request are ignored.
    private var round = 0
    private var failures = 0
    private var said = ""
    private var timer: Task<Void, Never>?
    private var engineWatch: NSObjectProtocol?

    private init() {
        AudioSession.shared.onMicTaken = { Self.onMain { $0.rest(.recording) } }
        AudioSession.shared.onMicFree = { Task { @MainActor in HandsFree.shared.wake(.recording) } }
        #if canImport(UIKit)
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { _ in Self.onMain { $0.rest(.background) } }
        center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in Self.onMain { $0.wake(.background, .call) } }
        center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { note in
            let began = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt) == AVAudioSession.InterruptionType.began.rawValue
            Self.onMain { if began { $0.rest(.call) } else { $0.wake(.call) } }
        }
        #endif
    }

    nonisolated private static func onMain(_ work: @escaping @MainActor (HandsFree) -> Void) {
        if Thread.isMainThread { MainActor.assumeIsolated { work(.shared) } }
        else { DispatchQueue.main.sync { MainActor.assumeIsolated { work(.shared) } } }
    }

    /// Returns what to tell the person when it can't be turned on.
    func turnOn() async -> String? {
        guard !isOn else { return nil }
        guard await VoiceNoteText.allowed() else { return "Allow Speech Recognition for MiniPod in iPhone Settings first." }
        guard words?.supportsOnDeviceRecognition == true else {
            return "This phone can't understand speech without sending it away, so MiniPod won't listen."
        }
        guard await AVCaptureDevice.requestAccess(for: .audio) else { return "Allow the Microphone for MiniPod in iPhone Settings first." }
        phase = .resting
        failures = 0
        wake()
        return isOn ? nil : "The microphone couldn't start. Try again."
    }

    func turnOff() {
        letGo()
        phase = .off
    }

    /// Why it isn't listening right now. It starts again only when every reason is gone.
    enum Reason { case ask, recording, background, call }
    private var reasons: Set<Reason> = []

    /// Lets go of the microphone, for Ask, a recording or when MiniPod leaves the screen.
    func rest(_ reason: Reason) {
        reasons.insert(reason)
        letGo()
    }

    private func letGo() {
        guard phase == .waiting || phase == .awake else { return }
        sleepAgain()
        endRound()
        stopMic()
        phase = .resting
    }

    /// The reason is gone: takes the microphone again if nothing else needs it.
    func wake(_ gone: Reason...) {
        reasons.subtract(gone)
        guard phase == .resting, reasons.isEmpty else { return }
        do {
            try startMic()
            phase = .waiting
            startRound()
        } catch {
            stopMic()
            phase = .off
            onProblem?("Hands-free stopped: the microphone couldn't start.")
        }
    }

    // MARK: Microphone

    private func startMic() throws {
        AudioSession.shared.listensWhilePlaying = true
        try AudioSession.shared.activateForHandsFree()
        let engine = AVAudioEngine()
        let input = engine.inputNode
        if AudioSession.shared.playsThroughSpeaker {
            // Takes the clip's own sound out of what the microphone hears.
            try? input.setVoiceProcessingEnabled(true)
            if #available(iOS 17.0, *) {
                input.voiceProcessingOtherAudioDuckingConfiguration = .init(enableAdvancedDucking: false, duckingLevel: .min)
            }
        }
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate > 0, format.channelCount > 0 else { throw URLError(.cannotDecodeRawData) }
        Self.listen(to: input, format: format, ear: ear)
        engine.prepare()
        try engine.start()
        self.engine = engine
        // Headphones in or out: iOS stops the engine, so start again for the new route.
        engineWatch = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main) { _ in
            Self.onMain { me in
                guard me.phase == .waiting || me.phase == .awake, me.engine?.isRunning == false else { return }
                me.letGo()
                me.wake()
            }
        }
    }

    /// Runs on the audio thread, so it's kept outside the main actor.
    nonisolated private static func listen(to input: AVAudioInputNode, format: AVAudioFormat, ear: Ear) {
        input.installTap(onBus: 0, bufferSize: 2048, format: format) { buffer, _ in ear.hear(buffer) }
    }

    private func stopMic() {
        if let engineWatch { NotificationCenter.default.removeObserver(engineWatch) }
        engineWatch = nil
        engine?.inputNode.removeTap(onBus: 0)
        engine?.stop()
        engine = nil
        AudioSession.shared.listensWhilePlaying = false
        try? AudioSession.shared.configure()
    }

    // MARK: Words

    private func startRound() {
        endRound()
        #if DEBUG
        if typedTest { return }
        #endif
        guard let words else { return }
        let request = SFSpeechAudioBufferRecognitionRequest()
        request.requiresOnDeviceRecognition = true   // never leaves the phone
        request.shouldReportPartialResults = true
        request.taskHint = .search
        request.contextualStrings = ["Hey MiniPod", "MiniPod", "Hey MiniPod next", "Hey MiniPod stop", "Hey MiniPod go back", "Hey MiniPod play my messages"]
        ear.set(request)
        let mine = round
        let started = Date()
        task = words.recognitionTask(with: request) { result, error in
            let text = result?.bestTranscription.formattedString
            let ended = error != nil || result?.isFinal == true
            Task { @MainActor in HandsFree.shared.heard(text, ended: ended, failed: error != nil && Date().timeIntervalSince(started) < 1, round: mine) }
        }
        // A fresh start now and then, so what was heard never piles up.
        schedule(50) { $0.startRound() }
    }

    private func endRound() {
        round += 1
        timer?.cancel()
        ear.set(nil)
        task?.cancel()
        task = nil
        said = ""
    }

    private func heard(_ text: String?, ended: Bool, failed: Bool, round: Int) {
        guard round == self.round, phase == .waiting || phase == .awake else { return }
        if let text, let rest = HandsFreeWords.afterName(text), phase == .waiting || rest != said {
            failures = 0
            said = rest
            if phase == .waiting {
                phase = .awake
                Haptics.trigger(.light)
                onAwake?(true)
            }
            // Wait for the end of the sentence: short for a known command, longer while it's still open.
            schedule(HandsFreeWords.command(rest) != nil ? 0.8 : rest.isEmpty ? 6 : 2) { $0.decide() }
        }
        guard ended else { return }
        if phase == .awake, !said.isEmpty { decide(); return }
        failures = failed ? failures + 1 : 0
        if failures >= 5 {
            turnOff()
            onProblem?("Hands-free stopped: this phone can't understand speech right now.")
            return
        }
        let awake = phase == .awake
        endRound()
        schedule(failed ? 1 : 0.1) { me in
            if awake { me.sleepAgain() }
            me.startRound()
        }
    }

    private func decide() {
        let rest = said
        sleepAgain()
        startRound()
        if !rest.isEmpty { onCommand?(HandsFreeWords.command(rest)) }
    }

    private func sleepAgain() {
        guard phase == .awake else { return }
        phase = .waiting
        onAwake?(false)
    }

    private func schedule(_ seconds: Double, _ work: @escaping @MainActor (HandsFree) -> Void) {
        timer?.cancel()
        timer = Task {
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled else { return }
            work(self)
        }
    }

    /// Hands the microphone's sound to speech recognition. Nothing is kept.
    private final class Ear: @unchecked Sendable {
        private let lock = NSLock()
        private var request: SFSpeechAudioBufferRecognitionRequest?
        func set(_ new: SFSpeechAudioBufferRecognitionRequest?) {
            lock.lock(); defer { lock.unlock() }
            request?.endAudio()
            request = new
        }
        func hear(_ buffer: AVAudioPCMBuffer) {
            lock.lock(); defer { lock.unlock() }
            request?.append(buffer)
        }
    }

    #if DEBUG
    private var typedTest = false
    /// Development only: acts on these sentences as if they had been heard, one every few seconds.
    /// The simulator has no on-phone speech recognition.
    func hearText(_ sentences: [String]) async {
        typedTest = true
        phase = .waiting
        startRound()
        for sentence in sentences {
            print("[hands-free test] \(sentence)")
            heard(sentence, ended: false, failed: false, round: round)
            try? await Task.sleep(nanoseconds: 6_000_000_000)
        }
    }
    #endif
}
