import SwiftUI

// MARK: - Cassette
// The playing clip shown as a cassette. Two reels turn like real tape:
// the left one empties and the right one fills as the clip plays, and the emptier a reel is the
// faster it spins. The tape runs off the bottom of each reel, round two guide rollers and along
// the bottom. The clip's dot waveform sits between the reels, lit orange as it plays, with a
// white column for the playhead. Tap or drag across the window to jump.

/// Reel angles and speed, kept between frames (a reference type, so drawing can update it).
final class MPReelMotion {
    var angleL: Double = 0
    var angleR: Double = 40
    var speed: Double = 0
    var burst: Double = 0
    var lastDate: Date?
    var lastProgress: Double = -1
}

struct MPCassetteScreen: View {
    @Environment(\.mpPalette) private var palette
    let seed: Int
    let progress: Double
    let isPlaying: Bool
    let elapsed: Int
    let length: Int
    var rate: Double = 1
    /// The audio is still loading (shows LOADING rather than PAUSED).
    var isLoading = false
    /// A video with no sound: the status says so instead of PAUSED.
    var isSilent = false
    /// Shown at the top, e.g. "01 / 20".
    var counter: String? = nil
    /// Fixed reel angles, for drawing single frames (the shared video); nil turns them live.
    var reelAngles: (Double, Double)? = nil
    /// Replaces the status line ("PLAYING • 00:12 / 01:00"), e.g. for the link picture.
    var statusOverride: String? = nil
    var onSeek: ((Double) -> Void)?

    @State private var motion = MPReelMotion()

    static let height: CGFloat = 116
    private static let cy: CGFloat = 54, inset: CGFloat = 40
    private static let rMin: CGFloat = 22.5, rMax: CGFloat = 52, rHub: CGFloat = 20
    private static let dotsInset: CGFloat = 98, dotsTop: CGFloat = 22, dotsHeight: CGFloat = 42, rows = 6

    var body: some View {
        GeometryReader { geo in
            let w = geo.size.width
            ZStack {
                // 30 frames a second while the reels move; still otherwise.
                TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !isPlaying && motion.speed < 0.01 && motion.burst == 0)) { timeline in
                    Canvas { context, size in
                        if let reelAngles {
                            motion.angleL = reelAngles.0
                            motion.angleR = reelAngles.1
                        } else {
                            advance(to: timeline.date)
                        }
                        drawDeck(&context, size: size)
                        drawDots(&context, size: size)
                        drawGlass(&context, size: size)
                    }
                }
                // Counter at the top, status line under the dots.
                VStack(spacing: 0) {
                    if let counter {
                        Text(counter)
                            .font(.system(size: 9, weight: .semibold, design: .monospaced))
                            .tracking(1.6)
                            .foregroundColor(Color(hex: 0x6F6F6A))
                            .padding(.top, 4)
                    }
                    Spacer()
                    HStack(spacing: 7) {
                        Circle()
                            .fill(isPlaying ? palette.signal : palette.signal.opacity(0.3))
                            .frame(width: 7, height: 7)
                            .shadow(color: isPlaying ? palette.signal : .clear, radius: 4)
                        Text(statusOverride ?? (isSilent ? "NO AUDIO" : "\(isPlaying ? "PLAYING" : isLoading ? "LOADING" : (progress >= 0.995 ? "NEXT" : "PAUSED")) • \(MPDotScreen.clock2(elapsed))"
                             + (length > 0 ? " / \(MPDotScreen.clock2(length))" : "")))
                            .font(.system(size: 11.5, weight: .medium))
                            .monospacedDigit()
                            .tracking(1.2)
                            .foregroundColor(Color(hex: 0xBDBDB8))
                    }
                    .padding(.bottom, 29)
                }
                .frame(maxWidth: .infinity)
                .allowsHitTesting(false)
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onEnded { value in
                let t = value.translation
                guard abs(t.height) < 24 || abs(t.width) > abs(t.height) else { return }
                let span = max(1, w - 2 * Self.dotsInset)
                onSeek?(min(max((value.location.x - Self.dotsInset) / span, 0), 0.99))
            })
        }
        .frame(height: Self.height)
        .clipShape(RoundedRectangle(cornerRadius: 15, style: .continuous))
        .accessibilityElement()
        .accessibilityLabel(isPlaying ? "Playing" : "Paused")
        .accessibilityValue("\(Int(progress * 100)) percent played")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: onSeek?(min(progress + 0.1, 0.99))
            case .decrement: onSeek?(max(progress - 0.1, 0))
            @unknown default: break
            }
        }
    }

    // MARK: Motion

    private func radii() -> (CGFloat, CGFloat) { Self.reelRadii(progress: progress) }

    /// Tape left on each reel at this point in the clip: the left empties as the right fills.
    static func reelRadii(progress: Double) -> (CGFloat, CGFloat) {
        let f = CGFloat(min(max(progress, 0), 1))
        let a = Self.rMin * Self.rMin, b = Self.rMax * Self.rMax - a
        return (sqrt(a + b * (1 - f)), sqrt(a + b * f))
    }

    /// Tape moves at a steady speed, so each reel turns at speed ÷ its radius. Speed eases up on
    /// play and coasts down on pause; a jump makes the reels whirr for a moment.
    private func advance(to date: Date) {
        let dt = min(0.05, max(0, date.timeIntervalSince(motion.lastDate ?? date)))
        motion.lastDate = date
        if motion.lastProgress >= 0 {
            let jump = progress - motion.lastProgress
            if abs(jump) > 0.02 { motion.burst += jump * 3.4 * Double(max(length, 30)) }
        }
        motion.lastProgress = progress
        let target = isPlaying ? max(rate, 0.5) : 0
        motion.speed += (target - motion.speed) * min(1, dt * (isPlaying ? 5 : 2.4))
        let v = motion.speed * 60 + motion.burst
        motion.burst *= pow(0.02, dt)
        if abs(motion.burst) < 0.5 { motion.burst = 0 }
        let (rL, rR) = radii()
        motion.angleL += v / Double(rL) * dt * 57.3
        motion.angleR += v / Double(rR) * dt * 57.3
    }

    // MARK: Drawing

    private func drawDeck(_ c: inout GraphicsContext, size: CGSize) {
        let w = size.width, h = size.height
        // window: dark, a little lighter at the top
        c.fill(Path(CGRect(origin: .zero, size: size)),
               with: .linearGradient(Gradient(colors: [Color(hex: 0x1E1E22), Color(hex: 0x07070A), Color(hex: 0x030303)]),
                                     startPoint: .zero, endPoint: CGPoint(x: 0, y: h)))
        let (rL, rR) = radii()
        drawReel(&c, center: CGPoint(x: Self.inset, y: Self.cy), radius: rL, angle: motion.angleL)
        drawReel(&c, center: CGPoint(x: w - Self.inset, y: Self.cy), radius: rR, angle: motion.angleR)

        // tape: off the bottom of each pack, round the rollers, along the bottom
        let rollY = h - 12, roll: CGFloat = 4.2
        let lRoll = CGPoint(x: w * 0.29, y: rollY - roll), rRoll = CGPoint(x: w * 0.71, y: rollY - roll)
        let tl = Self.tangent(center: CGPoint(x: Self.inset, y: Self.cy), radius: rL, to: lRoll, side: 1)
        let tr = Self.tangent(center: CGPoint(x: w - Self.inset, y: Self.cy), radius: rR, to: rRoll, side: -1)
        var tape = Path()
        tape.move(to: tl); tape.addLine(to: lRoll); tape.addLine(to: rRoll); tape.addLine(to: tr)
        c.stroke(tape, with: .linearGradient(Gradient(colors: [Color(hex: 0x8B5733), Color(hex: 0x3D2314)]),
                                             startPoint: CGPoint(x: 0, y: rollY - 8), endPoint: CGPoint(x: 0, y: rollY)),
                 style: StrokeStyle(lineWidth: 2.6, lineCap: .round, lineJoin: .round))
        c.stroke(tape, with: .color(Color(red: 1, green: 0.8, blue: 0.63).opacity(0.28)), style: StrokeStyle(lineWidth: 0.7, lineJoin: .round))
        for x in [w * 0.29, w * 0.71] {
            let p = CGPoint(x: x, y: rollY)
            c.fill(Path(ellipseIn: CGRect(x: p.x - roll - 1.6, y: p.y - roll - 1.6, width: (roll + 1.6) * 2, height: (roll + 1.6) * 2)), with: .color(Color(hex: 0x0D0D0E)))
            c.fill(Path(ellipseIn: CGRect(x: p.x - roll, y: p.y - roll, width: roll * 2, height: roll * 2)),
                   with: .radialGradient(Gradient(colors: [Color(hex: 0xF4F4F6), Color(hex: 0x77777D)]),
                                         center: CGPoint(x: p.x - 1.3, y: p.y - 1.4), startRadius: 0, endRadius: roll * 1.4))
            c.fill(Path(ellipseIn: CGRect(x: p.x - 1.3, y: p.y - 1.3, width: 2.6, height: 2.6)), with: .color(Color(hex: 0x2A2A2C)))
        }
        // smoked glass tint over the reels and tape
        c.fill(Path(CGRect(origin: .zero, size: size)),
               with: .linearGradient(Gradient(colors: [Color(red: 0.15, green: 0.15, blue: 0.17).opacity(0.22), Color.black.opacity(0.3)]),
                                     startPoint: .zero, endPoint: CGPoint(x: 0, y: h)))
        // shade at the side walls
        c.fill(Path(CGRect(x: 0, y: 0, width: 26, height: h)),
               with: .linearGradient(Gradient(colors: [Color.black.opacity(0.75), .clear]), startPoint: .zero, endPoint: CGPoint(x: 26, y: 0)))
        c.fill(Path(CGRect(x: w - 26, y: 0, width: 26, height: h)),
               with: .linearGradient(Gradient(colors: [.clear, Color.black.opacity(0.75)]), startPoint: CGPoint(x: w - 26, y: 0), endPoint: CGPoint(x: w, y: 0)))
    }

    private func drawReel(_ c: inout GraphicsContext, center: CGPoint, radius: CGFloat, angle: Double) {
        var g = c
        g.translateBy(x: center.x, y: center.y)
        let rMax = Self.rMax, rHub = Self.rHub
        // clear flange with three spokes (seen as the tape runs out)
        var spin = g
        spin.rotate(by: .degrees(angle))
        spin.fill(Path(ellipseIn: CGRect(x: -rMax - 2, y: -rMax - 2, width: (rMax + 2) * 2, height: (rMax + 2) * 2)), with: .color(.white.opacity(0.018)))
        spin.stroke(Path(ellipseIn: CGRect(x: -rMax - 2, y: -rMax - 2, width: (rMax + 2) * 2, height: (rMax + 2) * 2)), with: .color(.white.opacity(0.09)), lineWidth: 0.8)
        for k in 0..<3 {
            var s = spin
            s.rotate(by: .degrees(Double(k) * 120))
            let spoke = Path(roundedRect: CGRect(x: -3, y: -rMax, width: 6, height: rMax - rHub), cornerRadius: 2)
            s.fill(spoke, with: .color(.white.opacity(0.035)))
            s.stroke(spoke, with: .color(.white.opacity(0.07)), lineWidth: 0.6)
        }
        // wound tape: brown pack with winding grooves and a fixed soft sheen
        let pack = Path(ellipseIn: CGRect(x: -radius, y: -radius, width: radius * 2, height: radius * 2))
        g.fill(pack, with: .radialGradient(Gradient(stops: [.init(color: Color(hex: 0x3A2216), location: 0),
                                                            .init(color: Color(hex: 0x5B3622), location: 0.55),
                                                            .init(color: Color(hex: 0x4A2B1A), location: 0.9),
                                                            .init(color: Color(hex: 0x2A170D), location: 1)]),
                                           center: .zero, startRadius: 0, endRadius: rMax))
        var q = Self.rMin + 1
        var i = 0
        while q < radius {
            g.stroke(Path(ellipseIn: CGRect(x: -q, y: -q, width: q * 2, height: q * 2)),
                     with: .color(.black.opacity(i % 3 == 0 ? 0.32 : 0.14)), lineWidth: 0.55)
            q += 1.7; i += 1
        }
        g.fill(pack, with: .linearGradient(Gradient(stops: [.init(color: Color(red: 1, green: 0.84, blue: 0.7).opacity(0.26), location: 0),
                                                            .init(color: Color(red: 1, green: 0.84, blue: 0.7).opacity(0.05), location: 0.35),
                                                            .init(color: .clear, location: 0.6),
                                                            .init(color: .black.opacity(0.35), location: 1)]),
                                           startPoint: CGPoint(x: -radius, y: -radius), endPoint: CGPoint(x: radius, y: radius)))
        g.stroke(pack, with: .color(.black.opacity(0.55)), lineWidth: 1.2)
        // hub: white with six drive teeth and a clamp notch, so it's clear it turns
        var hub = g
        hub.rotate(by: .degrees(angle))
        let hubPath = Path(ellipseIn: CGRect(x: -rHub, y: -rHub, width: rHub * 2, height: rHub * 2))
        hub.fill(hubPath, with: .linearGradient(Gradient(colors: [Color(hex: 0xF0F0F3), Color(hex: 0x7D7D84), Color(hex: 0xF0F0F3)]),
                                                startPoint: CGPoint(x: -rHub, y: -rHub), endPoint: CGPoint(x: rHub, y: rHub)))
        hub.stroke(hubPath, with: .color(.black.opacity(0.5)), lineWidth: 0.8)
        hub.stroke(Path(ellipseIn: CGRect(x: -(rHub - 3.2), y: -(rHub - 3.2), width: (rHub - 3.2) * 2, height: (rHub - 3.2) * 2)),
                   with: .color(.black.opacity(0.18)), lineWidth: 1)
        hub.fill(Path(roundedRect: CGRect(x: -2, y: -rHub - 0.2, width: 4, height: 5), cornerRadius: 1), with: .color(Color(hex: 0x1A1A1C)))
        hub.fill(Path(ellipseIn: CGRect(x: -11.6, y: -11.6, width: 23.2, height: 23.2)), with: .color(Color(hex: 0x0B0B0C)))
        for k in 0..<6 {
            var t = hub
            t.rotate(by: .degrees(Double(k) * 60))
            var tooth = Path()
            tooth.move(to: CGPoint(x: -2.4, y: -11.6)); tooth.addLine(to: CGPoint(x: 0, y: -7.6)); tooth.addLine(to: CGPoint(x: 2.4, y: -11.6)); tooth.closeSubpath()
            t.fill(tooth, with: .color(Color(hex: 0xC9C9CE)))
        }
        // a small fixed shine on the hub
        var shine = g
        shine.rotate(by: .degrees(-35))
        shine.fill(Path(ellipseIn: CGRect(x: -14, y: -13.6, width: 14, height: 5.2)), with: .color(.white.opacity(0.22)))
    }

    private func drawDots(_ c: inout GraphicsContext, size: CGSize) {
        let x0 = Self.dotsInset, width = size.width - 2 * Self.dotsInset
        guard width > 40 else { return }
        let columns = max(10, Int(width / 4.7))
        let rows = Self.rows
        let cw = width / CGFloat(columns), ch = Self.dotsHeight / CGFloat(rows)
        let r = min(cw, ch) * 0.36
        let head = min(columns - 1, Int(progress * Double(columns)))
        for col in 0..<columns {
            let lit = MPDotScreen.litRows(column: col, seed: seed, rows: rows)
            for row in 0..<rows {
                let x = x0 + (CGFloat(col) + 0.5) * cw
                let y = Self.dotsTop + Self.dotsHeight - (CGFloat(row) + 0.5) * ch
                let rect = CGRect(x: x - r, y: y - r, width: r * 2, height: r * 2)
                let on = row < lit
                // Glow is a soft larger dot behind (cheap), not a shadow filter per dot.
                if on && progress > 0 && col == head {
                    c.fill(Path(ellipseIn: rect.insetBy(dx: -r * 0.8, dy: -r * 0.8)), with: .color(.white.opacity(0.22)))
                    c.fill(Path(ellipseIn: rect), with: .color(.white))
                } else if on && Double(col) / Double(columns) < progress {
                    c.fill(Path(ellipseIn: rect.insetBy(dx: -r * 0.6, dy: -r * 0.6)), with: .color(palette.signal.opacity(0.22)))
                    c.fill(Path(ellipseIn: rect), with: .color(palette.signal))
                } else {
                    c.fill(Path(ellipseIn: rect), with: .color(on ? Color(hex: 0x5C5C58) : Color(hex: 0x1B1B1B)))
                }
            }
        }
    }

    private func drawGlass(_ c: inout GraphicsContext, size: CGSize) {
        let w = size.width, h = size.height
        c.fill(Path(CGRect(origin: .zero, size: size)),
               with: .linearGradient(Gradient(stops: [.init(color: .clear, location: 0.04),
                                                      .init(color: .white.opacity(0.08), location: 0.10),
                                                      .init(color: .white.opacity(0.025), location: 0.22),
                                                      .init(color: .clear, location: 0.30),
                                                      .init(color: .clear, location: 0.62),
                                                      .init(color: .white.opacity(0.04), location: 0.68),
                                                      .init(color: .clear, location: 0.74)]),
                                     startPoint: .zero, endPoint: CGPoint(x: w, y: h * 0.45)))
        c.fill(Path(CGRect(x: 0, y: 0, width: w, height: h * 0.22)),
               with: .linearGradient(Gradient(colors: [.white.opacity(0.07), .clear]), startPoint: .zero, endPoint: CGPoint(x: 0, y: h * 0.22)))
        let rim = Path(roundedRect: CGRect(origin: .zero, size: size).insetBy(dx: 0.5, dy: 0.5), cornerRadius: 15, style: .continuous)
        c.stroke(rim, with: .color(.white.opacity(0.08)), lineWidth: 1)
        c.stroke(Path(CGRect(x: 10, y: 0.5, width: w - 20, height: 0.01)), with: .color(.white.opacity(0.22)), lineWidth: 1)
    }

    /// Where the tape leaves a pack on its way to a roller.
    private static func tangent(center: CGPoint, radius: CGFloat, to p: CGPoint, side: CGFloat) -> CGPoint {
        let dx = p.x - center.x, dy = p.y - center.y
        let d = max(radius + 0.1, hypot(dx, dy))
        let th = atan2(dy, dx), a = acos(min(1, radius / d))
        let ang = th + side * a
        return CGPoint(x: center.x + radius * cos(ang), y: center.y + radius * sin(ang))
    }
}

// MARK: - Cassette parts: metal frame, panels and keys

/// The playing card's metal frame and shell.
struct MPCassetteFrame: View {
    @Environment(\.mpPalette) private var palette
    var body: some View {
        RoundedRectangle(cornerRadius: 30, style: .continuous)
            .fill(LinearGradient(stops: [.init(color: palette.frameLight, location: 0), .init(color: palette.frameMid, location: 0.3),
                                         .init(color: palette.frameDark, location: 0.7), .init(color: palette.frameMid, location: 1)],
                                 startPoint: .topLeading, endPoint: .bottomTrailing))
            .overlay(
                RoundedRectangle(cornerRadius: 27, style: .continuous)
                    .fill(LinearGradient(colors: [palette.shellTop, palette.shellBottom], startPoint: .top, endPoint: .bottom))
                    .overlay(RoundedRectangle(cornerRadius: 27, style: .continuous).strokeBorder(Color.white.opacity(0.06), lineWidth: 1))
                    .padding(3)
            )
            .shadow(color: .black.opacity(0.55), radius: 18, y: 12)
    }
}

/// An inset panel inside the cassette (header, controls).
struct MPCassettePanel: ViewModifier {
    @Environment(\.mpPalette) private var palette
    var radius: CGFloat = 18
    func body(content: Content) -> some View {
        content
            .background(RoundedRectangle(cornerRadius: radius, style: .continuous)
                .fill(LinearGradient(colors: [palette.panelTop, palette.panelBottom], startPoint: .top, endPoint: .bottom)))
            .overlay(RoundedRectangle(cornerRadius: radius, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
    }
}

/// A raised key that presses down.
struct MPKeyStyle: ButtonStyle {
    @Environment(\.mpPalette) private var palette
    var glow = false
    func makeBody(configuration: Configuration) -> some View {
        let down = configuration.isPressed
        return configuration.label
            .frame(height: 38)
            .background(RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(glow ? palette.signal : palette.rim, lineWidth: glow ? 2 : 1))
            .shadow(color: glow ? palette.signal.opacity(0.45) : .clear, radius: 9)
            .shadow(color: .black.opacity(0.45), radius: 0, y: down ? 1 : 4)
            .offset(y: down ? 3 : 0)
            .animation(.easeOut(duration: 0.08), value: down)
    }
}


// MARK: Cassette case

/// Home's up-next clips: a cassette case seen from the spine, stacked like on a shelf. Clear plastic
/// around the card, which sits inside as the printed label in its own colours, with everything it
/// always has. Hinge caps with a pin at each end, a shine along the top. Only a few points taller.
struct MPCassetteCase: ViewModifier {
    @Environment(\.mpPalette) private var palette
    let on: Bool

    func body(content: Content) -> some View {
        if on {
            content
                .background(label)
                .overlay(shine.allowsHitTesting(false))
                .padding(.vertical, 3)
                .padding(.horizontal, 8)
                .background(plastic)
                .overlay(alignment: .leading) { hinge.padding(.leading, 1) }
                .overlay(alignment: .trailing) { hinge.padding(.trailing, 1) }
        } else {
            content
        }
    }

    private var label: some View {
        let shape = RoundedRectangle(cornerRadius: 1.5)
        return shape.fill(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom))
            .background(shape.fill(palette.background))
            .overlay(shape.strokeBorder(Color.black.opacity(0.5), lineWidth: 1))
            .overlay(shape.inset(by: -1).stroke(Color.white.opacity(0.07), lineWidth: 1))
    }

    /// The plastic over the label: a shine along the top and a faint one at the bottom.
    private var shine: some View {
        LinearGradient(stops: [.init(color: .white.opacity(0.11), location: 0), .init(color: .clear, location: 0.22),
                               .init(color: .clear, location: 0.82), .init(color: .white.opacity(0.05), location: 1)],
                       startPoint: .top, endPoint: .bottom)
            .clipShape(RoundedRectangle(cornerRadius: 1.5))
    }

    private var plastic: some View {
        let shape = RoundedRectangle(cornerRadius: 3)
        return shape.fill(Color(hex: 0x09090A))
            .overlay(shape.fill(LinearGradient(stops: [.init(color: .white.opacity(0.34), location: 0), .init(color: .white.opacity(0.10), location: 0.02),
                                                      .init(color: .white.opacity(0.03), location: 0.05), .init(color: .clear, location: 0.5),
                                                      .init(color: .white.opacity(0.04), location: 0.95), .init(color: .white.opacity(0.20), location: 1)],
                                               startPoint: .top, endPoint: .bottom)))
            .overlay(shape.strokeBorder(Color.white.opacity(0.20), lineWidth: 1))
            .shadow(color: .black.opacity(0.8), radius: 3, y: 3)
    }

    /// The hinge at each end: darker moulded plastic, finely ridged, with a pin in the middle.
    private var hinge: some View {
        Canvas { ctx, size in
            let rect = CGRect(origin: .zero, size: size)
            ctx.fill(Path(roundedRect: rect, cornerRadius: 2), with: .linearGradient(
                Gradient(colors: [Color(hex: 0x161618), Color(hex: 0x2C2C30), Color(hex: 0x1C1C1F), Color(hex: 0x0F0F10)]),
                startPoint: .zero, endPoint: CGPoint(x: size.width, y: 0)))
            var y: CGFloat = 0
            while y < size.height {
                ctx.fill(Path(CGRect(x: 0, y: y, width: size.width, height: 1)), with: .color(.white.opacity(0.07)))
                y += 3
            }
            let pin = CGRect(x: size.width / 2 - 0.8, y: size.height / 2 - 5, width: 1.6, height: 10)
            ctx.fill(Path(ellipseIn: pin), with: .color(.white.opacity(0.45)))
            ctx.stroke(Path(roundedRect: rect.insetBy(dx: 0.5, dy: 0.5), cornerRadius: 2), with: .color(.white.opacity(0.08)), lineWidth: 1)
        }
        .frame(width: 6)
        .padding(.vertical, 2)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}
