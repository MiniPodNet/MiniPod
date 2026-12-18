import Foundation
#if canImport(UIKit)
import UIKit
#endif
import AVFoundation
import CryptoKit

// MARK: - Talk (Gemini Live, straight from this phone)
// The Talk tab streams the microphone straight to Gemini Live. MiniPod's server (talk-bridge/ in this
// repo) only gives a signed-in person (NIP-98) a pass that works once, for a few minutes: what is said,
// the instructions and the memory never go through it. Gemini's spoken answer comes back as 24 kHz
// audio and both sides arrive as text too. Debug builds can get their pass from a Mac.
//
// Audio in: 16-bit little-endian PCM, 16 kHz, mono. Audio out: the same at 24 kHz.

/// Keeps the microphone quiet while Gemini's answer plays through the speaker, so Gemini doesn't
/// hear itself and stop mid-sentence. Read on the audio thread, so it has its own lock.
final class TalkMicGate: @unchecked Sendable {
    private let lock = NSLock()
    private var playing = 0
    private var quietUntil = Date.distantPast
    /// With headphones there's no echo, so the person can talk over the answer.
    var allowBargeIn = false

    func started() { lock.lock(); playing += 1; lock.unlock() }
    func finished() {
        lock.lock()
        playing = max(0, playing - 1)
        if playing == 0 { quietUntil = Date().addingTimeInterval(0.4) }   // the room's echo dies down
        lock.unlock()
    }
    func reset() { lock.lock(); playing = 0; quietUntil = .distantPast; delivered = 0; lock.unlock() }
    /// How many microphone buffers arrived since the mic started (for the start-up check).
    private var delivered = 0
    func markDelivered() { lock.lock(); delivered += 1; lock.unlock() }
    var deliveredCount: Int { lock.lock(); defer { lock.unlock() }; return delivered }
    var micOpen: Bool {
        lock.lock(); defer { lock.unlock() }
        return allowBargeIn || (playing == 0 && Date() >= quietUntil)
    }
}

/// The mic converter, swapped on the audio thread when the mic's format changes.
private final class ConverterBox: @unchecked Sendable {
    var converter: AVAudioConverter
    init(_ converter: AVAudioConverter) { self.converter = converter }
}

@MainActor
final class TalkSession: ObservableObject {
    enum Phase: Equatable {
        case idle, connecting, listening, speaking
        case failed(String)
    }

    @Published private(set) var phase: Phase = .idle
    /// What the person said, as Gemini heard it (this turn).
    @Published private(set) var heard = ""
    /// What Gemini is saying (this turn).
    @Published private(set) var reply = ""
    @Published var muted = false

    static let bridgeKey = "minipod.talk.bridgeURL"
    static let defaultBridge = "wss://minipod-talk-119382910365.us-central1.run.app"
    static var bridgeURL: String {
        get { UserDefaults.standard.string(forKey: bridgeKey) ?? defaultBridge }
        set { UserDefaults.standard.set(newValue, forKey: bridgeKey) }
    }
    /// A page on MiniPod's server: passes and web research.
    static func serverURL(_ path: String) -> URL? {
        guard var c = URLComponents(string: bridgeURL) else { return nil }
        c.scheme = c.scheme == "ws" ? "http" : "https"
        c.query = nil
        c.path = path
        return c.url
    }

    /// This conversation, turn by turn, so a change of voice can carry on from it. Kept only on this
    /// phone and only until the conversation ends.
    private var transcript: [(person: Bool, text: String)] = []
    private var pass: TalkPass?
    /// Counts conversations, so a pass that arrives after "stop" isn't used.
    private var attempt = 0
    /// Counts microphone questions, so an answer that comes after Stop is ignored.
    private var asking = 0
    private var limit: Task<Void, Never>?
    /// Said to Gemini but not shown: the app's own words, like "carry on" after a change of voice.
    private var hiddenMessage: String?
    /// The web pages behind the last answer, and Google's search suggestions for it.
    @Published private(set) var web: TalkWeb?

    private var socket: URLSessionWebSocketTask?
    // New for each conversation: a typed one never touches the microphone.
    private var engine = AVAudioEngine()
    private var player = AVAudioPlayerNode()
    private let inFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16_000, channels: 1, interleaved: true)!
    private let outFormat = AVAudioFormat(standardFormatWithSampleRate: 24_000, channels: 1)!
    /// The sound is on: the microphone and the speaker, or only the speaker when typing.
    private var micRunning = false
    private var configObserver: NSObjectProtocol?
    private let gate = TalkMicGate()
    private var turnDone = false
    /// Typing instead of talking: the microphone stays off.
    @Published private(set) var isTyped = false
    private var firstMessage: String?
    /// Something was typed and the answer hasn't started yet.
    @Published private(set) var isThinking = false
    /// What Ask may do in the app (find and play clips); gives the answer for Gemini.
    var onTool: ((String, [String: Any]) async -> [String: Any])?
    private var tools: [String: Task<Void, Never>] = [:]

    var isActive: Bool { phase != .idle && !isFailed }
    private var isFailed: Bool { if case .failed = phase { return true } else { return false } }

    // MARK: Start / stop

    /// - Parameters:
    ///   - signer: proves to MiniPod's server whose minutes these are. It never signs what is said.
    ///   - setup: the voice, instructions and memory. They go to Gemini only.
    ///   - typed: the first message when typing; the microphone isn't used then.
    func start(signer: EventSigner, setup: TalkSetup, typed: String? = nil) {
        guard !isActive else { return }
        #if canImport(UIKit)
        // Ask for the microphone first. Without it the mic is silent while iOS's question is on
        // screen, so the first "hello" went nowhere.
        if typed == nil { switch Self.micPermission() {
        case false:
            phase = .failed("MiniPod can't use the microphone. Turn it on in Settings › MiniPod.")
            return
        case nil:
            phase = .connecting
            asking += 1
            let mine = asking
            Self.askForMic { granted in
                Task { @MainActor in
                    // Stop was pressed, Ask was left or the app went away while iOS asked: nothing starts.
                    guard mine == self.asking, self.phase == .connecting,
                          UIApplication.shared.applicationState == .active else { return }
                    self.phase = .idle
                    if granted { self.start(signer: signer, setup: setup) }
                    else { self.phase = .failed("MiniPod can't use the microphone. Turn it on in Settings › MiniPod.") }
                }
            }
            return
        case true:
            break
        } }
        #endif
        heard = ""
        reply = ""
        web = nil
        transcript = []
        turnDone = false
        isTyped = typed != nil
        firstMessage = typed
        hiddenMessage = nil
        isThinking = typed != nil
        if let typed { heard = typed }
        connect(signer: signer, setup: setup)
    }

    /// The voice is fixed when a conversation connects, so a new one means connecting again. What was
    /// said so far goes along, from this phone to Gemini.
    func changeVoice(signer: EventSigner, setup: TalkSetup) {
        guard isActive else { return }
        recordTurn()
        heard = ""
        reply = ""
        closeConnection()
        var setup = setup
        setup.earlier = transcript.suffix(20).map { "\($0.person ? "Person" : "You"): \($0.text)" }.joined(separator: "\n")
        turnDone = false
        firstMessage = nil
        hiddenMessage = "Your voice or style has just been changed as I asked. Say so in a few words, in the new style."
        connect(signer: signer, setup: setup)
    }

    private func connect(signer: EventSigner, setup: TalkSetup) {
        HandsFree.shared.rest(.ask)   // one microphone, one listener
        phase = .connecting
        attempt += 1
        let mine = attempt
        Task {
            do {
                let pass = try await TalkPass.get(signer: signer)
                guard mine == attempt, isActive else { pass.done(); return }
                guard let url = pass.url else { throw TalkPass.Failure(message: "Can't reach Ask right now. Try again in a minute.") }
                self.pass = pass
                let task = URLSession.shared.webSocketTask(with: url)
                // Sound arrives in pieces that can be bigger than the usual limit.
                task.maximumMessageSize = 8 * 1024 * 1024
                socket = task
                task.resume()
                send(["setup": setup.message(for: pass)])
                receive(on: task)
                // Nothing else is sent until Gemini says it's ready (setupComplete).
                limit = Task { [weak self] in
                    try? await Task.sleep(nanoseconds: UInt64(max(5, pass.seconds - 2)) * 1_000_000_000)
                    guard !Task.isCancelled else { return }
                    self?.fail("That's the time for this conversation. Tap the mic to start again.")
                }
            } catch {
                guard mine == attempt, isActive else { return }
                fail((error as? TalkPass.Failure)?.message ?? "Can't reach Ask right now. Check your connection and try again.")
            }
        }
    }

    /// Ends the connection and gives back the minutes that weren't used.
    private func closeConnection() {
        attempt += 1
        limit?.cancel()
        limit = nil
        tools.values.forEach { $0.cancel() }
        tools = [:]
        stopAudio()
        socket?.cancel(with: .normalClosure, reason: nil)
        socket = nil
        pass?.done()
        pass = nil
    }

    private func fail(_ message: String) {
        closeConnection()
        phase = .failed(message)
        finishConversation()
    }

    #if canImport(UIKit)
    /// true: allowed, false: refused, nil: not asked yet.
    private static func micPermission() -> Bool? {
        if #available(iOS 17, *) {
            switch AVAudioApplication.shared.recordPermission {
            case .granted: return true
            case .denied: return false
            default: return nil
            }
        }
        switch AVAudioSession.sharedInstance().recordPermission {
        case .granted: return true
        case .denied: return false
        default: return nil
        }
    }

    private static func askForMic(_ done: @escaping @Sendable (Bool) -> Void) {
        if #available(iOS 17, *) { AVAudioApplication.requestRecordPermission(completionHandler: done) }
        else { AVAudioSession.sharedInstance().requestRecordPermission(done) }
    }
    #endif

    func stop() {
        asking += 1
        if micRunning, !isTyped { send(["realtimeInput": ["audioStreamEnd": true]]) }
        closeConnection()
        phase = .idle
        finishConversation()
    }

    /// Forgets what was said.
    private func finishConversation() {
        isThinking = false
        transcript = []
        HandsFree.shared.wake(.ask)
    }

    /// Web research for Gemini: only the question goes to MiniPod's server, with the pass and no name.
    func research(_ name: String, _ args: [String: Any]) async -> [String: Any] {
        guard let pass else { return ["error": "cancelled"] }
        var answer = await pass.research(name, args)
        if let screen = answer.removeValue(forKey: "screen") as? [String: Any], !Task.isCancelled { web = TalkWeb(screen) }
        return answer
    }

    private func recordTurn() {
        let h = heard.trimmingCharacters(in: .whitespacesAndNewlines)
        let r = reply.trimmingCharacters(in: .whitespacesAndNewlines)
        if !h.isEmpty, transcript.last?.text != h || transcript.last?.person != true { transcript.append((true, h)) }
        if !r.isEmpty, transcript.last?.text != r { transcript.append((false, r)) }
    }

    /// "Type instead": a typed message instead of speech.
    func sendText(_ text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, socket != nil else { return }
        recordTurn()
        turnDone = false
        isThinking = true
        heard = trimmed
        reply = ""
        web = nil
        sendTurn(trimmed)
    }

    private func sendTurn(_ text: String) {
        send(["clientContent": ["turns": [["role": "user", "parts": [["text": text]]]], "turnComplete": true]])
    }

    // MARK: Socket

    private func send(_ object: [String: Any]) {
        guard let socket, let data = try? JSONSerialization.data(withJSONObject: object),
              let text = String(data: data, encoding: .utf8) else { return }
        socket.send(.string(text)) { _ in }
    }

    private func receive(on task: URLSessionWebSocketTask) {
        task.receive { [weak self] result in
            Task { @MainActor in
                guard let self, self.socket === task else { return }
                switch result {
                case .success(let message):
                    switch message {
                    case .string(let text): self.handle(Data(text.utf8))
                    case .data(let data): self.handle(data)
                    @unknown default: break
                    }
                    self.receive(on: task)
                case .failure:
                    if self.isActive { self.fail("The conversation stopped. Tap the mic to start again.") }
                }
            }
        }
    }

    private func handle(_ data: Data) {
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        if let error = json["error"] as? [String: Any] {
            fail((error["message"] as? String) ?? "Gemini stopped the conversation.")
            return
        }
        if json["setupComplete"] != nil {
            do {
                try startAudio()
                phase = .listening
                if let firstMessage {
                    self.firstMessage = nil
                    heard = ""
                    sendText(firstMessage)
                } else if let hiddenMessage {
                    self.hiddenMessage = nil
                    isThinking = true
                    sendTurn(hiddenMessage)
                }
            } catch {
                fail(isTyped ? "The sound couldn't start. Try again." : "The microphone couldn't start.")
            }
            return
        }
        if let call = json["toolCall"] as? [String: Any], let calls = call["functionCalls"] as? [[String: Any]] {
            calls.forEach(runTool)
            return
        }
        if let cancelled = (json["toolCallCancellation"] as? [String: Any])?["ids"] as? [String] {
            for id in cancelled { tools.removeValue(forKey: id)?.cancel() }
            return
        }
        guard let content = json["serverContent"] as? [String: Any] else { return }

        if turnDone, content["inputTranscription"] != nil || content["modelTurn"] != nil {
            // A new turn starts: keep last turn's words, then clear them.
            recordTurn()
            turnDone = false
            heard = ""
            reply = ""
        }
        if let input = content["inputTranscription"] as? [String: Any], let text = input["text"] as? String {
            if heard.isEmpty { web = nil }
            heard += text
        }
        if let output = content["outputTranscription"] as? [String: Any], let text = output["text"] as? String {
            reply += text
            isThinking = false
        }
        if let turn = content["modelTurn"] as? [String: Any], let parts = turn["parts"] as? [[String: Any]] {
            for part in parts {
                if let inline = part["inlineData"] as? [String: Any], let b64 = inline["data"] as? String,
                   let audio = Data(base64Encoded: b64) {
                    play(audio)
                    phase = .speaking
                }
            }
        }
        if (content["interrupted"] as? Bool) == true {
            // The person spoke over the answer: drop what's still queued.
            player.stop()
            player.play()
            phase = .listening
        }
        if (content["turnComplete"] as? Bool) == true {
            turnDone = true
            isThinking = false
            if phase == .speaking { phase = .listening }
        }
    }

    /// Gemini asked the app to do something; the answer goes back when it's ready.
    private func runTool(_ call: [String: Any]) {
        guard let id = call["id"] as? String, let name = call["name"] as? String else { return }
        let args = call["args"] as? [String: Any] ?? [:]
        let asked = socket
        tools[id] = Task { [weak self] in
            let answer = await self?.onTool?(name, args) ?? ["error": "Not available"]
            guard let self, !Task.isCancelled, self.socket === asked, asked != nil else { return }
            self.tools[id] = nil
            self.send(["toolResponse": ["functionResponses": [["id": id, "name": name, "response": answer] as [String: Any]]]])
        }
    }

    // MARK: Audio

    private func startAudio() throws {
        engine = AVAudioEngine()
        player = AVAudioPlayerNode()
        #if canImport(UIKit)
        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        // .voiceChat turns on echo cancellation, so Gemini doesn't hear itself.
        if isTyped { try session.setCategory(.playback, mode: .spokenAudio) }
        else { try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.defaultToSpeaker]) }
        try session.setActive(true)
        let headphones: Set<AVAudioSession.Port> = [.headphones, .bluetoothA2DP, .bluetoothHFP, .bluetoothLE, .usbAudio]
        gate.allowBargeIn = session.currentRoute.outputs.contains { headphones.contains($0.portType) }
        #endif
        gate.reset()
        if !isTyped { try? engine.inputNode.setVoiceProcessingEnabled(true) }
        engine.attach(player)
        try startEngine()
        micRunning = true
        if !isTyped { checkMicStarted(attempt: 1) }
        // The first time in a run of the app, switching to voice chat changes the audio hardware a
        // moment later. iOS then stops the engine without saying so, and the mic goes silent for the
        // whole conversation. Start it again whenever that happens.
        configObserver = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.restartAfterChange() }
        }
    }

    /// Connects the player, puts the tap on the mic in its current format and starts.
    private func startEngine() throws {
        if isTyped {
            engine.connect(player, to: engine.mainMixerNode, format: outFormat)
            engine.prepare()
            try engine.start()
            player.play()
            return
        }
        let input = engine.inputNode
        let micFormat = input.outputFormat(forBus: 0)
        guard micFormat.sampleRate > 0, micFormat.channelCount > 0,
              let converter = AVAudioConverter(from: micFormat, to: inFormat) else { throw URLError(.cannotDecodeRawData) }
        let target = inFormat
        engine.connect(player, to: engine.mainMixerNode, format: outFormat)

        input.removeTap(onBus: 0)
        let gate = self.gate
        let box = ConverterBox(converter)
        input.installTap(onBus: 0, bufferSize: 2048, format: micFormat) { [weak self] buffer, _ in
            gate.markDelivered()
            // The mic's real format can differ from what it reported a moment before; follow it.
            if buffer.format != box.converter.inputFormat, let fresh = AVAudioConverter(from: buffer.format, to: target) {
                box.converter = fresh
            }
            guard gate.micOpen, let pcm = Self.convertToPCM16(buffer, with: box.converter, to: target) else { return }
            let b64 = pcm.base64EncodedString()
            Task { @MainActor in
                self?.send(["realtimeInput": ["audio": ["data": b64, "mimeType": "audio/pcm;rate=16000"]]])
            }
        }
        engine.prepare()
        try engine.start()
        player.play()
    }

    /// Sometimes iOS starts the engine but the mic delivers nothing, so the person talks to silence.
    /// If nothing has arrived shortly after starting, start the mic again (twice at most).
    private func checkMicStarted(attempt: Int) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { [weak self] in
            guard let self, self.micRunning, self.gate.deliveredCount == 0 else { return }
            if attempt > 2 {
                self.fail("The microphone didn't start. Tap to talk again.")
                return
            }
            self.engine.stop()
            self.engine.inputNode.removeTap(onBus: 0)
            self.engine.reset()
            try? self.startEngine()
            self.checkMicStarted(attempt: attempt + 1)
        }
    }

    private func restartAfterChange() {
        guard micRunning, !engine.isRunning else { return }
        do {
            try startEngine()
        } catch {
            fail("The microphone stopped. Tap to talk again.")
        }
    }

    private func stopAudio() {
        guard micRunning else { return }
        micRunning = false
        if let configObserver { NotificationCenter.default.removeObserver(configObserver) }
        configObserver = nil
        if !isTyped { engine.inputNode.removeTap(onBus: 0) }
        player.stop()
        engine.stop()
        #if canImport(UIKit)
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        try? AudioSession.shared.configure()
        #endif
    }

    /// Microphone buffer → 16 kHz mono 16-bit PCM bytes.
    /// Runs on the audio thread, so it uses only what it's handed.
    nonisolated private static func convertToPCM16(_ buffer: AVAudioPCMBuffer, with converter: AVAudioConverter,
                                                   to target: AVAudioFormat) -> Data? {
        let ratio = target.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: capacity) else { return nil }
        var fed = false
        var error: NSError?
        converter.convert(to: out, error: &error) { _, status in
            if fed { status.pointee = .noDataNow; return nil }
            fed = true
            status.pointee = .haveData
            return buffer
        }
        guard error == nil, out.frameLength > 0, let samples = out.int16ChannelData else { return nil }
        return Data(bytes: samples[0], count: Int(out.frameLength) * 2)
    }

    /// 24 kHz 16-bit PCM from Gemini → the speaker (skipped while replies are muted).
    private func play(_ pcm: Data) {
        guard micRunning, !muted else { return }
        let frames = pcm.count / 2
        guard frames > 0, let buffer = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: AVAudioFrameCount(frames)),
              let channel = buffer.floatChannelData?[0] else { return }
        buffer.frameLength = AVAudioFrameCount(frames)
        pcm.withUnsafeBytes { raw in
            let samples = raw.bindMemory(to: Int16.self)
            for i in 0..<frames { channel[i] = Float(Int16(littleEndian: samples[i])) / 32768 }
        }
        gate.started()
        let gate = self.gate
        player.scheduleBuffer(buffer) { gate.finished() }
    }
}


// MARK: - Talk sign-in (NIP-98)

/// Proves who is talking with an event signed by the person's key (NIP-98, kind 27235). The server
/// checks it, so Talk's limits are per person. A proof names the address and works once, for a minute.
enum TalkAuth {
    static func proof(url: String, method: String, body: Data? = nil, signer: EventSigner) async throws -> String {
        var tags = [["u", url], ["method", method]]
        if let body { tags.append(["payload", SHA256.hash(data: body).map { String(format: "%02x", $0) }.joined()]) }
        let unsigned = UnsignedEvent(pubkey: signer.publicKey, created_at: Int(Date().timeIntervalSince1970),
                                     kind: 27235, tags: tags, content: "")
        let event = try await signer.sign(event: unsigned)
        return try JSONEncoder().encode(event).base64EncodedString()
    }
}

// MARK: - Talk pass

/// What MiniPod's server gives a signed-in person: a pass Google accepts once, for a few minutes. The
/// pass fixes the model and what Ask can do. The server sees who asked and for how long, never a word.
@MainActor
struct TalkPass: Decodable {
    let token: String
    let pass: String
    let model: String
    let seconds: Int
    /// Ask's rules, the same for everyone.
    let rules: String

    struct Failure: Error { let message: String }

    /// Google's address is fixed here: the server can't send the conversation anywhere else.
    var url: URL? {
        var c = URLComponents(string: "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained")
        c?.queryItems = [URLQueryItem(name: "access_token", value: token)]
        let query = c?.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        c?.percentEncodedQuery = query
        return c?.url
    }

    static func get(signer: EventSigner) async throws -> TalkPass {
        guard let url = TalkSession.serverURL("/pass") else { throw Failure(message: "Ask's address isn't valid.") }
        let body = Data("{}".utf8)
        var request = URLRequest(url: url, timeoutInterval: 20)
        request.httpMethod = "POST"
        request.httpBody = body
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("Nostr \(try await TalkAuth.proof(url: url.absoluteString, method: "POST", body: body, signer: signer))", forHTTPHeaderField: "Authorization")
        let (data, response) = try await URLSession.shared.data(for: request)
        if (response as? HTTPURLResponse)?.statusCode == 200, let pass = try? JSONDecoder().decode(TalkPass.self, from: data) { return pass }
        let said = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String
        throw Failure(message: said ?? "Can't reach Ask right now. Try again in a minute.")
    }

    /// The conversation is over: the minutes that weren't used go back to the person.
    func done() {
        guard let request = request("/pass/done", ["pass": pass]) else { return }
        Task { _ = try? await URLSession.shared.data(for: request) }
    }

    func research(_ name: String, _ args: [String: Any]) async -> [String: Any] {
        guard let request = request("/research", ["pass": pass, "name": name, "args": args]),
              let (data, _) = try? await URLSession.shared.data(for: request),
              let answer = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return ["error": "That could not be read right now."] }
        return answer
    }

    private func request(_ path: String, _ object: [String: Any]) -> URLRequest? {
        guard let url = TalkSession.serverURL(path), let body = try? JSONSerialization.data(withJSONObject: object) else { return nil }
        var request = URLRequest(url: url, timeoutInterval: 60)
        request.httpMethod = "POST"
        request.httpBody = body
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        return request
    }
}

/// The web pages behind an answer.
struct TalkWeb: Equatable {
    struct Page: Equatable, Identifiable { let title: String; let url: URL; var id: URL { url } }
    var pages: [Page]
    /// Google's own search suggestions, to be shown as they come.
    var suggestions: String?

    init?(_ screen: [String: Any]) {
        pages = (screen["links"] as? [[String: Any]] ?? []).compactMap { link in
            guard let title = link["title"] as? String, let text = link["url"] as? String,
                  let url = URL(string: text), url.scheme == "https" else { return nil }
            return Page(title: String(title.prefix(40)), url: url)
        }
        suggestions = screen["suggestions"] as? String
        if pages.isEmpty, suggestions == nil { return nil }
    }
}

// MARK: - Voice and style

enum TalkVoice: String, Codable, CaseIterable, Identifiable {
    case aoede = "Aoede", kore = "Kore", sulafat = "Sulafat", puck = "Puck", charon = "Charon", enceladus = "Enceladus"
    var id: String { rawValue }
    var label: String {
        switch self {
        case .aoede: return "Woman, relaxed"
        case .kore: return "Woman, firm"
        case .sulafat: return "Woman, warm"
        case .puck: return "Man, upbeat"
        case .charon: return "Man, calm"
        case .enceladus: return "Man, soft"
        }
    }
}

enum TalkStyle: String, Codable, CaseIterable, Identifiable {
    case natural, cosy, hyped, deadpan, latenight, storyteller, commentator
    var id: String { rawValue }
    var label: String {
        switch self {
        case .natural: return "Natural"
        case .cosy: return "Cosy chat"
        case .hyped: return "Hyped"
        case .deadpan: return "Deadpan"
        case .latenight: return "Late night"
        case .storyteller: return "Storyteller"
        case .commentator: return "Football commentator"
        }
    }
    var direction: String {
        switch self {
        case .natural: return "Talk like a real person in an everyday conversation: easy, warm and direct."
        case .cosy: return "Talk relaxed, warm and unhurried, like on the sofa with a friend."
        case .hyped: return "Talk fast and excited, like you can't wait to tell them."
        case .deadpan: return "Talk completely deadpan: flat, dry and serious, even when it's funny."
        case .latenight: return "Talk soft, slow and reflective, like late at night."
        case .storyteller: return "Talk low and slow, building suspense, like telling a story."
        case .commentator: return "Talk like a live football commentator: fast, with rising excitement at the big moments."
        }
    }
}

/// Everything personal in a conversation. It's put together here and sent to Gemini only.
struct TalkSetup {
    var data: TalkMemoryData
    /// What was said before the voice changed.
    var earlier = ""

    func message(for pass: TalkPass) -> [String: Any] {
        var parts = [pass.rules,
                     "How this version of the app works. Use it for every question about MiniPod, in a sentence or two; don't guess beyond it:\n\(TalkGuide.text)",
                     "Your speaking style: \(data.style.direction) Never force a laugh, never sign off, and for serious or sad subjects drop the act and be kind."]
        let instructions = data.instructions.trimmingCharacters(in: .whitespacesAndNewlines)
        if !instructions.isEmpty { parts.append("The person's own instructions for you (follow them unless they ask for something unsafe):\n\(instructions.prefix(2000))") }
        if !data.remember {
            parts.append("The person switched remembering off. Don't use remember or forget; if asked to, say it can be switched on in Settings, under Ask.")
        } else if !data.memory.isEmpty {
            parts.append("What you remember about the person from earlier conversations (use it naturally, don't recite it):\n\(data.memory.prefix(3000))")
        }
        if !earlier.isEmpty { parts.append("This conversation so far. Carry on from here:\n\(earlier.suffix(8000))") }
        return [
            "model": pass.model,
            "generationConfig": [
                "responseModalities": ["AUDIO"],
                "speechConfig": ["voiceConfig": ["prebuiltVoiceConfig": ["voiceName": data.voice.rawValue]]],
            ] as [String: Any],
            "systemInstruction": ["parts": [["text": parts.joined(separator: "\n\n")]]],
            "inputAudioTranscription": [String: Any](),
            "outputAudioTranscription": [String: Any](),
        ]
    }
}

// MARK: - Talk memory and instructions

/// What Talk knows about the person: their own instructions, how Ask sounds, and a short memory.
struct TalkMemoryData: Codable, Equatable {
    var instructions = ""
    var memory = ""
    var remember = true
    var updated = 0
    var voice = TalkVoice.aoede
    var style = TalkStyle.natural

    static let maxMemory = 3000

    init() {}

    /// Copies saved by earlier versions have no voice or style.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        instructions = try c.decodeIfPresent(String.self, forKey: .instructions) ?? ""
        memory = try c.decodeIfPresent(String.self, forKey: .memory) ?? ""
        remember = try c.decodeIfPresent(Bool.self, forKey: .remember) ?? true
        updated = try c.decodeIfPresent(Int.self, forKey: .updated) ?? 0
        voice = (try? c.decode(TalkVoice.self, forKey: .voice)) ?? .aoede
        style = (try? c.decode(TalkStyle.self, forKey: .style)) ?? .natural
    }

    private var lines: [String] {
        memory.split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
    }
    private static func plain(_ line: String) -> String {
        line.trimmingCharacters(in: CharacterSet(charactersIn: "-•* .").union(.whitespacesAndNewlines)).lowercased()
    }

    /// Adds one line. Gives Gemini the answer, and true when something changed.
    mutating func add(_ fact: String) -> (answer: [String: Any], changed: Bool) {
        guard remember else { return (["error": "Remembering is switched off in Settings, under Ask."], false) }
        let line = fact.split(whereSeparator: \.isNewline).joined(separator: " ").trimmingCharacters(in: .whitespaces)
        guard !Self.plain(line).isEmpty else { return (["error": "Nothing to remember."], false) }
        if lines.contains(where: { Self.plain($0) == Self.plain(line) }) { return (["ok": true, "note": "Already remembered."], false) }
        let updated = (lines + ["- " + line.prefix(300)]).joined(separator: "\n")
        guard updated.count <= Self.maxMemory else { return (["error": "The memory is full. Ask the person what to forget first."], false) }
        memory = updated
        return (["ok": true], true)
    }

    mutating func drop(_ fact: String) -> (answer: [String: Any], changed: Bool) {
        let wanted = Self.plain(fact)
        guard !wanted.isEmpty else { return (["error": "Nothing to forget."], false) }
        let kept = lines.filter { Self.plain($0) != wanted }
        guard kept.count < lines.count else { return (["error": "No such line. Copy one exactly.", "remembered": lines], false) }
        memory = kept.joined(separator: "\n")
        return (["ok": true], true)
    }
}

/// Kept on this phone and, encrypted to the person (NIP-44), on their relays as app data (NIP-78), so it
/// follows them to a new phone and only their key can read it. MiniPod's server keeps none of it.
@MainActor
final class TalkMemory: ObservableObject {
    static let shared = TalkMemory()
    static let dTag = "minipod/talk"

    @Published private(set) var data = TalkMemoryData()
    private(set) var owner = ""

    private func storageKey(_ pubkey: String) -> String { "minipod.talk.memory.\(pubkey)" }

    func load(for pubkey: String) {
        guard !pubkey.isEmpty, pubkey != owner else { return }
        owner = pubkey
        if let raw = UserDefaults.standard.data(forKey: storageKey(pubkey)),
           let stored = try? JSONDecoder().decode(TalkMemoryData.self, from: raw) {
            data = stored
        } else {
            data = TalkMemoryData()
        }
    }

    /// Drops what's in memory, when everything on this phone is deleted.
    func forget() {
        owner = ""
        data = TalkMemoryData()
    }

    func save(_ new: TalkMemoryData, signer: PrivateSigner?, pool: RelayPool) {
        guard !owner.isEmpty else { return }
        var saved = new
        saved.updated = max(Int(Date().timeIntervalSince1970), data.updated + 1)
        data = saved
        guard let raw = try? JSONEncoder().encode(saved) else { return }
        UserDefaults.standard.set(raw, forKey: storageKey(owner))
        guard let signer, signer.publicKey == owner, let json = String(data: raw, encoding: .utf8) else { return }
        Task {
            guard let content = try? await signer.nip44Encrypt(json, to: signer.publicKey) else { return }
            let unsigned = UnsignedEvent(pubkey: signer.publicKey, created_at: saved.updated, kind: 30078,
                                         tags: [["d", Self.dTag]], content: content)
            let sent: Bool
            if let event = try? await signer.sign(event: unsigned) { sent = await pool.publishConfirmed(event: event) } else { sent = false }
            // Not on the relays yet: sent again at the next sync, so other phones forget too.
            UserDefaults.standard.set(!sent, forKey: Self.pendingKey(signer.publicKey))
        }
    }

    private static func pendingKey(_ pubkey: String) -> String { "minipod.talk.memory.pending.\(pubkey)" }

    /// Picks up a newer copy saved on another phone.
    func sync(signer: PrivateSigner?, pool: RelayPool) async {
        guard let signer, signer.publicKey == owner else { return }
        let account = owner
        if UserDefaults.standard.bool(forKey: Self.pendingKey(account)) { save(data, signer: signer, pool: pool); return }
        let events = await pool.query(filters: [NostrFilter(authors: [account], kinds: [30078], limit: 1, d: [Self.dTag])], timeout: 5)
        guard let latest = events.filter({ $0.pubkey == account }).max(by: { $0.created_at < $1.created_at }),
              let json = try? await signer.nip44Decrypt(latest.content, from: account),
              let remote = try? JSONDecoder().decode(TalkMemoryData.self, from: Data(json.utf8)),
              owner == account,   // another account may have taken over while waiting
              remote.updated > data.updated else { return }
        data = remote
        if let raw = try? JSONEncoder().encode(remote) { UserDefaults.standard.set(raw, forKey: storageKey(account)) }
    }

    /// What Gemini asks for while talking: remember, forget, or sound different. Done on this phone.
    func run(_ name: String, _ args: [String: Any], signer: PrivateSigner?, pool: RelayPool) -> (answer: [String: Any], newVoice: Bool) {
        var new = data
        switch name {
        case "remember", "forget":
            let fact = args["fact"] as? String ?? ""
            let result = name == "remember" ? new.add(fact) : new.drop(fact)
            if result.changed { save(new, signer: signer, pool: pool) }
            return (result.answer, false)
        case "change_voice":
            if let voice = (args["voice"] as? String).flatMap(TalkVoice.init(rawValue:)) { new.voice = voice }
            if let style = (args["style"] as? String).flatMap(TalkStyle.init(rawValue:)) { new.style = style }
            guard new != data else { return (["ok": true, "note": "You already sound like that."], false) }
            save(new, signer: signer, pool: pool)
            return (["ok": true], true)
        default:
            return (["error": "Unknown"], false)
        }
    }
}
