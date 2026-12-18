import SwiftUI
import WebKit

// MARK: - Talk
// The Talk tab: MiniPod's voice assistant. Two eyes float over a slowly drifting halftone dot
// field (design "talk eyes"). Talk to it or type; it can also find public clips and play them.

/// Eye pose and blink timing, kept between frames.
final class MPEyesMotion {
    var lookX: Double = 0, lookY: Double = 0
    var wantX: Double = 0, wantY: Double = 0
    var happy: Double = 0
    var blinkStart: Double = -1
    var nextBlink: Double = 1.5
    var nextGlance: Double = 2
    var last: Double = 0
    /// How much the dots show each mood, eased so changes flow (0...1 each).
    var listen = 0.0, think = 0.0, speak = 0.0
    var fieldLast: Double = 0
}

/// What Ask is doing, for the eyes and the dots.
enum MPTalkMood { case idle, listening, thinking, speaking }

struct MPTalkView: View {
    @Environment(\.mpPalette) private var palette
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var relayPool: RelayPool
    @ObservedObject private var memory = TalkMemory.shared
    @State private var eyes = MPEyesMotion()
    @State private var happyUntil = Date.distantPast
    private static let greeting = "Ask me anything"
    @State private var answer = MPTalkView.greeting
    @State private var said = ""
    /// The live assistant: Gemini Live through the MiniPod Talk bridge.
    @StateObject private var session = TalkSession()
    /// The clips Ask found, to tap or to hear about.
    @StateObject private var clips = TalkClips()
    @EnvironmentObject private var contactList: ContactListManager
    @EnvironmentObject private var blockList: BlockList
    /// Typed before the person allowed Ask, or before signing in.
    @State private var waitingText: String?
    @State private var showConsent = false
    @State private var showTyping = false
    @State private var typed = ""
    @State private var showBridge = false
    @State private var bridgeText = TalkSession.bridgeURL
    // v3: the consent now also covers web research, so everyone sees it once more.
    @AppStorage("minipod.talk.consent.v3") private var consented = false
    /// Pauses anything else playing before the assistant listens.
    var onStartTalking: () -> Void = {}
    /// When the conversation ends: whatever was playing before carries on.
    var onFinishedTalking: () -> Void = {}
    /// Talk needs the person's npub: their minutes, instructions and memory are theirs.
    var onSignIn: () -> Void = {}
    /// Plays a clip Ask found, on Home.
    var onPlayClip: (AudioPost) -> Void = { _ in }
    private let start = Date()

    /// Only Debug builds may point Talk at another bridge (e.g. one running on the Mac).
    private var canChangeBridge: Bool {
        #if DEBUG
        return true
        #else
        return false
        #endif
    }

    private var statusText: String {
        switch session.phase {
        case .idle: return ""
        case .connecting: return "CONNECTING"
        case .listening: return session.isTyped ? (session.isThinking ? "THINKING" : "") : "LISTENING"
        case .speaking: return "SPEAKING"
        case .failed: return "NOT CONNECTED"
        }
    }

    private var mood: MPTalkMood {
        switch session.phase {
        case .connecting: return .thinking
        case .speaking: return .speaking
        case .listening: return session.isThinking ? .thinking : (session.isTyped ? .idle : .listening)
        case .idle, .failed: return .idle
        }
    }

    private var statusColor: Color {
        switch session.phase {
        case .listening: return Color(hex: 0x3DDC84)
        case .speaking: return palette.signal
        case .connecting: return Color(hex: 0xF2C46B)
        case .failed: return Color(hex: 0xFF5A52)
        case .idle: return Color(hex: 0x4A4A4E)
        }
    }

    private var shownSaid: String { session.isActive ? session.heard : said }
    private var shownAnswer: String {
        if case .failed(let message) = session.phase { return message }
        if session.isActive {
            if !session.reply.isEmpty { return session.reply }
            if session.isTyped { return session.isThinking ? "One moment…" : "What else?" }
            return session.phase == .connecting ? "Connecting…" : "I’m listening."
        }
        return answer
    }

    var body: some View {
        ZStack(alignment: .top) {
            TimelineView(.animation(minimumInterval: 1.0 / 20)) { timeline in
                Canvas { context, size in
                    drawField(&context, size: size, t: timeline.date.timeIntervalSince(start), mood: mood)
                }
            }
            .blur(radius: 0.4)
            // In the centred iPad column the dots fade out at the sides instead of ending in a line.
            // Phones are narrower than this and keep the full field.
            .mask {
                GeometryReader { proxy in
                    let fade = proxy.size.width > 500 ? 0.12 : 0
                    LinearGradient(stops: [.init(color: .clear, location: 0),
                                           .init(color: .black, location: fade),
                                           .init(color: .black, location: 1 - fade),
                                           .init(color: .clear, location: 1)],
                                   startPoint: .leading, endPoint: .trailing)
                }
            }
            .ignoresSafeArea()
            .accessibilityHidden(true)

            VStack(spacing: 0) {
                ZStack {
                    // Only while something is happening: the eyes and dots say the rest.
                    if !statusText.isEmpty {
                        HStack(spacing: 8) {
                            Circle().fill(statusColor).frame(width: 7, height: 7)
                            Text(statusText).font(.system(size: 11, weight: .semibold, design: .monospaced)).tracking(2)
                        }
                        .foregroundColor(palette.secondaryText)
                        .transition(.opacity)
                        .accessibilityAddTraits(.updatesFrequently)
                    }
                    HStack {
                        Spacer()
                        if session.isActive || shownAnswer != Self.greeting || !clips.shown.isEmpty {
                            MPCircleButton(systemImage: "plus", accessibilityLabel: "New conversation", size: 40) {
                                session.stop(); clips.clear(); said = ""; answer = Self.greeting
                            }
                        }
                    }
                }
                .frame(minHeight: 48)
                .padding(.horizontal, 16)
                .padding(.top, 4)

                TimelineView(.animation(minimumInterval: 1.0 / 30)) { timeline in
                    Canvas { context, size in
                        drawEyes(&context, size: size, now: timeline.date, mood: mood)
                    }
                }
                .frame(width: 240, height: 200)
                .padding(.top, 14)
                .contentShape(Rectangle())
                // Debug: press and hold the eyes to change the Talk bridge address (e.g. the Mac's IP for a real phone).
                .onLongPressGesture { if canChangeBridge { bridgeText = TalkSession.bridgeURL; showBridge = true } }
                .accessibilityHidden(true)

                VStack(spacing: 8) {
                    if !shownSaid.isEmpty {
                        Text(shownSaid).font(.system(size: 14.5)).foregroundColor(Color(hex: 0xA9A9AE))
                            .lineLimit(3)
                    }
                    Text(shownAnswer)
                        .font(.system(size: 18, weight: .medium))
                        .lineSpacing(3)
                        .foregroundColor(palette.hiText)
                        .multilineTextAlignment(.center)
                        .shadow(color: palette.background, radius: 8)
                }
                .padding(.horizontal, 30)
                .padding(.vertical, 14)
                .background(RadialGradient(colors: [palette.background.opacity(0.82), palette.background.opacity(0)],
                                           center: .center, startRadius: 10, endRadius: 190))
                .animation(.easeOut(duration: 0.25), value: shownAnswer)

                if !clips.shown.isEmpty { foundClips } else if let web = session.web { sources(web) }

                Spacer(minLength: 10)

                HStack(spacing: 34) {
                    sideButton("keyboard", "Type instead") {
                        guard keyManager.isLoggedIn else { onSignIn(); return }
                        typed = ""
                        showTyping = true
                    }
                    Button(action: talk) {
                        Image(systemName: session.isActive ? "stop.fill" : "mic")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundColor(.white)
                            .frame(width: 78, height: 78)
                            .background(Circle().fill(RadialGradient(colors: [Color(hex: 0x2E2E32), Color(hex: 0x141416)],
                                                                      center: UnitPoint(x: 0.5, y: 0.35), startRadius: 0, endRadius: 46)))
                            .overlay(Circle().strokeBorder(palette.signal, lineWidth: 3))
                            .shadow(color: palette.signal.opacity(0.45), radius: 11)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(session.isActive ? "Stop talking" : "Talk")
                    sideButton(session.muted ? "speaker.slash" : "speaker.wave.2", session.muted ? "Unmute replies" : "Mute replies") {
                        session.muted.toggle()
                    }
                }
            }
            .padding(.bottom, 116)
        }
        .animation(.easeOut(duration: 0.2), value: statusText)
        .onChange(of: session.phase) { phase in
            if phase == .speaking { happyUntil = Date().addingTimeInterval(1.2) }
        }
        .onDisappear { session.stop() }
        .task(id: keyManager.publicKeyHex) {
            guard keyManager.isLoggedIn else { return }
            memory.load(for: keyManager.publicKeyHex)
            await memory.sync(signer: try? keyManager.makePrivateSigner(), pool: relayPool)
        }
        .onChange(of: session.isActive) { active in if !active { onFinishedTalking() } }
        // A typed conversation left open would use up the day's minutes while nobody is asking.
        .task(id: session.isTyped && session.phase == .listening && !session.isThinking) {
            guard session.isTyped, session.phase == .listening, !session.isThinking else { return }
            try? await Task.sleep(nanoseconds: 90_000_000_000)
            guard !Task.isCancelled else { return }
            said = session.heard
            if !session.reply.isEmpty { answer = session.reply }
            session.stop()
        }
        .onAppear {
            clips.onPlay = { post in
                session.stop()
                onPlayClip(post)
            }
            session.onTool = { [relayPool, contactList, blockList, clips, keyManager, session] name, args in
                switch name {
                case "find_clips", "play_clip":
                    return await clips.run(name, args, relayPool: relayPool, follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys)
                case "research", "hacker_news":
                    return await session.research(name, args)
                default:
                    let result = TalkMemory.shared.run(name, args, signer: try? keyManager.makePrivateSigner(), pool: relayPool)
                    if result.newVoice, let signer = try? keyManager.makeSigner() {
                        // After this answer is handed back, since connecting again ends this request.
                        Task { session.changeVoice(signer: signer, setup: TalkSetup(data: TalkMemory.shared.data)) }
                    }
                    return result.answer
                }
            }
        }
        .alert("Ask uses Google Gemini", isPresented: $showConsent) {
            Button("Not now", role: .cancel) { waitingText = nil }
            Button("Allow") { consented = true; begin(typed: waitingText); waitingText = nil }
        } message: {
            Text("What you say or type goes straight from your phone to Google Gemini to understand you and answer, with your instructions, what Ask remembers and the titles of public clips it finds for you. Web questions also go through MiniPod's server, which doesn't keep them. Ask remembers useful things you tell it, like your interests. You can see, change or delete that in Settings → Ask. Nothing is sent until you ask.")
        }
        .alert("Type your question", isPresented: $showTyping) {
            TextField("Ask anything", text: $typed)
            Button("Cancel", role: .cancel) {}
            Button("Send") { sendTyped() }
        }
        .alert("Talk bridge address", isPresented: $showBridge) {
            TextField(TalkSession.defaultBridge, text: $bridgeText).autocorrectionDisabled().textInputAutocapitalization(.never)
            Button("Cancel", role: .cancel) {}
            Button("Save") { TalkSession.bridgeURL = bridgeText.isEmpty ? TalkSession.defaultBridge : bridgeText }
        } message: {
            Text("Leave empty for the MiniPod bridge. Mac: ws://127.0.0.1:8787")
        }
    }

    private func sideButton(_ icon: String, _ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 17, weight: .medium))
                .foregroundColor(palette.text)
                .frame(width: 46, height: 46)
                .background(Circle().fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
                .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    /// Up to three of the clips Ask found; the same numbers it says out loud.
    private var foundClips: some View {
        VStack(spacing: 8) {
            ForEach(Array(clips.shown.prefix(3).enumerated()), id: \.element.id) { index, post in
                Button { clips.onPlay(post) } label: {
                    HStack(spacing: 12) {
                        Text("\(index + 1)").font(.system(size: 13, weight: .bold)).foregroundColor(palette.secondaryText).frame(width: 14)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(TalkClips.title(post)).font(.system(size: 15, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                            Text("\(post.username) · \(post.formattedDuration)").font(.system(size: 12.5)).foregroundColor(palette.secondaryText).lineLimit(1)
                        }
                        Spacer(minLength: 4)
                        Image(systemName: "play.fill").font(.system(size: 14)).foregroundColor(palette.signal)
                    }
                    .padding(.horizontal, 14)
                    .frame(minHeight: 50)
                    .background(MPCardBackground())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Play \(TalkClips.title(post)) by \(post.username)")
            }
        }
        .padding(.horizontal, 16)
        .transition(.opacity)
    }

    /// The pages behind the answer, and Google's search suggestions as Google asks for them.
    private func sources(_ web: TalkWeb) -> some View {
        VStack(spacing: 8) {
            if !web.pages.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(web.pages) { page in
                            Link(destination: page.url) {
                                Text(page.title).font(.system(size: 13)).foregroundColor(palette.text)
                                    .padding(.horizontal, 14).frame(minHeight: 44)
                                    .background(Capsule().fill(palette.glassFill))
                                    .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
                            }
                            .accessibilityLabel("Source: \(page.title)")
                        }
                    }
                    .padding(.horizontal, 16)
                }
            }
            if let suggestions = web.suggestions {
                MPSearchSuggestions(html: suggestions).frame(height: 60).padding(.horizontal, 8)
            }
        }
        .transition(.opacity)
    }

    private func talk() {
        Haptics.trigger(.medium)
        if session.isActive { session.stop(); return }
        guard keyManager.isLoggedIn else { onSignIn(); return }
        waitingText = nil
        if consented { begin() } else { showConsent = true }
    }

    private func sendTyped() {
        let text = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        if session.isActive { clips.hide(); session.sendText(text); return }
        clips.clear()
        if consented { begin(typed: text) } else {
            waitingText = text
            // After the typing box has closed: two questions can't be on screen at once.
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { showConsent = true }
        }
    }

    private func begin(typed: String? = nil) {
        onStartTalking()
        guard let signer = try? keyManager.makeSigner() else { onSignIn(); return }
        memory.load(for: keyManager.publicKeyHex)
        if typed == nil { clips.clear() }
        session.start(signer: signer, setup: TalkSetup(data: memory.data), typed: typed)
    }

    // MARK: Drawing

    /// The dots drift slowly. Listening: soft rings move in towards the eyes. Thinking: a slow
    /// sweep turns around them. Speaking: rings pulse out from them.
    private func drawField(_ c: inout GraphicsContext, size: CGSize, t: Double, mood: MPTalkMood) {
        let dt = min(0.1, max(0, t - eyes.fieldLast))
        eyes.fieldLast = t
        let ease = min(1, dt * 3)
        eyes.listen += ((mood == .listening ? 1 : 0) - eyes.listen) * ease
        eyes.think += ((mood == .thinking ? 1 : 0) - eyes.think) * ease
        eyes.speak += ((mood == .speaking ? 1 : 0) - eyes.speak) * ease
        let step: CGFloat = 15
        let ex = size.width / 2, ey = size.height * 0.3
        let color = palette.signal
        var y = step / 2
        while y < size.height {
            var x = step / 2
            while x < size.width {
                let nx = Double(x) * 0.0085, ny = Double(y) * 0.0085
                var v = 0.5 + 0.28 * sin(nx * 1.3 + t * 0.08 + sin(ny * 1.7 - t * 0.21) * 1.6)
                    + 0.22 * sin(ny * 1.1 - t * 0.07 + cos(nx * 0.9 + t * 0.17) * 2.1)
                let dx = Double(x - ex), dy = Double(y - ey) * 1.1
                let d = hypot(dx, dy) / Double(size.width)
                v = v * 0.55 + max(0, 1 - d * 1.8) * 0.22
                // Calm when idle: the field sits back.
                v *= 0.9 + 0.1 * max(eyes.listen, eyes.think, eyes.speak)
                if eyes.listen > 0.01 {
                    let ring = pow(max(0, sin(d * 15 + t * 2.4)), 6)
                    v += eyes.listen * ring * 0.32 * max(0, 1 - d * 0.9)
                }
                if eyes.speak > 0.01 {
                    let ring = pow(max(0, sin(d * 12 - t * 2.2)), 4)
                    v += eyes.speak * ring * 0.42 * max(0, 1 - d * 0.8)
                }
                if eyes.think > 0.01 {
                    let angle = atan2(dy, dx) - t * 1.3
                    let sweep = pow(max(0, cos(angle)), 10)
                    v += eyes.think * sweep * 0.38 * max(0, 1 - d * 1.1)
                }
                v = min(1, max(0, v))
                let r = CGFloat(0.4 + 4.2 * pow(v, 1.6))
                c.fill(Path(ellipseIn: CGRect(x: x - r, y: y - r, width: r * 2, height: r * 2)),
                       with: .color(color.opacity(0.12 + 0.48 * v)))
                x += step
            }
            y += step
        }
    }

    private func drawEyes(_ c: inout GraphicsContext, size: CGSize, now: Date, mood: MPTalkMood) {
        let t = now.timeIntervalSince(start)
        let dt = min(0.05, max(0, t - eyes.last))
        eyes.last = t
        // blink now and then
        var blink = 1.0
        if t > eyes.nextBlink && eyes.blinkStart < 0 { eyes.blinkStart = t }
        if eyes.blinkStart >= 0 {
            let p = (t - eyes.blinkStart) / 0.22
            if p < 1 { blink = 1 - 0.9 * sin(p * .pi) } else {
                eyes.blinkStart = -1
                eyes.nextBlink = t + 3.5 + Double.random(in: 0...3)
            }
        }
        // glance around
        if t > eyes.nextGlance {
            switch mood {
            // Listening: looks at you. Thinking: looks up and to the side.
            case .listening: eyes.wantX = Double.random(in: -3...3); eyes.wantY = 0
            case .thinking: eyes.wantX = Double.random(in: 7...12) * (Bool.random() ? 1 : -1); eyes.wantY = -7
            // Speaking: stays with you, with small slow looks. Idle: looks around a little.
            case .speaking: eyes.wantX = Double.random(in: -3...3); eyes.wantY = Double.random(in: -1...1)
            default: eyes.wantX = Double.random(in: -8...8); eyes.wantY = Double.random(in: -3...3)
            }
            eyes.nextGlance = t + 3 + Double.random(in: 0...3)
        }
        let isHappy = now < happyUntil
        eyes.lookX += ((isHappy ? 0 : eyes.wantX) - eyes.lookX) * min(1, dt * 3)
        eyes.lookY += ((isHappy ? 0 : eyes.wantY) - eyes.lookY) * min(1, dt * 3)
        eyes.happy += ((isHappy ? 1 : 0) - eyes.happy) * min(1, dt * 10)

        let cx = size.width / 2 + CGFloat(eyes.lookX), cy = size.height / 2 + CGFloat(eyes.lookY)
        // Speaking: a slow, gentle breath. Listening: a little taller, paying attention.
        let bounce = 1 + 0.03 * eyes.speak * sin(t * 2.2) + 0.06 * eyes.listen
        let w: CGFloat = 22, h = max(5, CGFloat(59 * blink * bounce)), gap: CGFloat = 48
        var g = c
        // The eyes take the theme's strongest text colour, so they still show on Light.
        let eye = palette.hiText
        g.addFilter(.shadow(color: eye.opacity(0.55), radius: 13))
        for s in [-1.0, 1.0] {
            let x = cx + CGFloat(s) * gap / 2
            if eyes.happy > 0.5 {
                var arc = Path()
                arc.addArc(center: CGPoint(x: x, y: cy + 11), radius: 17, startAngle: .degrees(200), endAngle: .degrees(340), clockwise: false)
                g.stroke(arc, with: .color(eye), style: StrokeStyle(lineWidth: 8, lineCap: .round))
            } else {
                g.fill(Path(roundedRect: CGRect(x: x - w / 2, y: cy - h / 2, width: w, height: h), cornerRadius: w / 2),
                       with: .color(eye))
            }
        }
        // Thinking: three small dots under the eyes, lighting up in turn.
        if mood == .thinking {
            for i in 0..<3 {
                let glow = 0.25 + 0.75 * pow(max(0, sin(t * 5 - Double(i) * 0.9)), 2)
                let x = size.width / 2 + CGFloat(i - 1) * 16
                g.fill(Path(ellipseIn: CGRect(x: x - 4, y: size.height / 2 + 52, width: 8, height: 8)),
                       with: .color(Color(hex: 0xF4F4F6).opacity(glow)))
            }
        }
    }
}

/// Google's search suggestions, shown as they arrive. No scripts run, and links open in the browser.
private struct MPSearchSuggestions: UIViewRepresentable {
    let html: String

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> WKWebView {
        let setup = WKWebViewConfiguration()
        setup.websiteDataStore = .nonPersistent()
        setup.defaultWebpagePreferences.allowsContentJavaScript = false
        let view = WKWebView(frame: .zero, configuration: setup)
        view.isOpaque = false
        view.backgroundColor = .clear
        view.scrollView.backgroundColor = .clear
        view.scrollView.isScrollEnabled = false
        view.navigationDelegate = context.coordinator
        return view
    }

    func updateUIView(_ view: WKWebView, context: Context) {
        guard context.coordinator.shown != html else { return }
        context.coordinator.shown = html
        view.loadHTMLString("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" + html, baseURL: nil)
    }

    final class Coordinator: NSObject, WKNavigationDelegate {
        var shown = ""
        func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            guard action.navigationType == .linkActivated else {
                decisionHandler(action.request.url?.scheme == "about" ? .allow : .cancel)
                return
            }
            if let url = action.request.url, url.scheme == "https" { UIApplication.shared.open(url) }
            decisionHandler(.cancel)
        }
    }
}
