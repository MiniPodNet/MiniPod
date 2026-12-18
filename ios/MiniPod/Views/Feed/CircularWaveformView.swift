import SwiftUI

// MARK: - CircularWaveformView
// Exact translation of RadialWave SVG from NeonPlayerWithFeed.tsx
// 36 bars, r0 = size.width * 0.42, baseHeight = 10 + sin(i*0.4)*5 + (i%6==0 ? 6 : 0)
// Active bars: accentColor at 0.85 opacity; Inactive: white at 0.3 opacity
// 30 FPS animation via TimelineView

struct CircularWaveformView: View {
    let progress: Double        // 0.0 – 1.0
    let isPlaying: Bool
    let accentColor: Color
    let onTogglePlay: () -> Void

    private let barCount = 36

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30.0, paused: !isPlaying)) { timeline in
            Canvas { context, size in
                drawWaveform(context: context, size: size, date: timeline.date)
            }
        }
        .overlay {
            GeometryReader { proxy in
                PlayButtonOverlay(
                    isPlaying: isPlaying,
                    accentColor: accentColor,
                    containerDiameter: min(proxy.size.width, proxy.size.height),
                    onTap: onTogglePlay
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
    }

    private func drawWaveform(context: GraphicsContext, size: CGSize, date: Date) {
        let center = CGPoint(x: size.width / 2, y: size.height / 2)
        let r0 = size.width * 0.42        // ~110pt at 260 canvas

        // Outer ring border
        var outerRingPath = Path()
        let outerR = r0 + 1
        outerRingPath.addEllipse(in: CGRect(
            x: center.x - outerR, y: center.y - outerR,
            width: outerR * 2, height: outerR * 2
        ))
        context.stroke(
            outerRingPath,
            with: .color(.white.opacity(0.06)),
            style: StrokeStyle(lineWidth: 1)
        )

        // Outer background circle
        var bgPath = Path()
        let bgR = r0 - 2
        bgPath.addEllipse(in: CGRect(
            x: center.x - bgR, y: center.y - bgR,
            width: bgR * 2, height: bgR * 2
        ))
        context.fill(bgPath, with: .color(.black.opacity(0.62)))

        // Outer glow ring when playing
        if isPlaying {
            var glowPath = Path()
            let glowR = r0 + 6
            glowPath.addEllipse(in: CGRect(
                x: center.x - glowR, y: center.y - glowR,
                width: glowR * 2, height: glowR * 2
            ))
            context.stroke(
                glowPath,
                with: .color(accentColor.opacity(0.18)),
                style: StrokeStyle(lineWidth: 3)
            )
        }

        // Dashed inner ring
        var dashPath = Path()
        let dashR = r0 - 12
        dashPath.addEllipse(in: CGRect(
            x: center.x - dashR, y: center.y - dashR,
            width: dashR * 2, height: dashR * 2
        ))
        context.stroke(
            dashPath,
            with: .color(.white.opacity(0.06)),
            style: StrokeStyle(lineWidth: 1, dash: [4, 6])
        )

        // Animation offset: increments at 30 FPS
        let animOffset = isPlaying ? Int(date.timeIntervalSince1970 * 30) % barCount : 0
        let activeCount = Int(progress * Double(barCount))

        for i in 0..<barCount {
            let angle = (Double(i) / Double(barCount)) * .pi * 2 - .pi / 2
            let baseH = 10.0 + sin(Double(i) * 0.4) * 5.0 + (i % 6 == 0 ? 6.0 : 0.0)
            let waveH = isPlaying ? sin(Double((i + animOffset) % barCount) * 0.4) * 3.0 : 0.0
            let barLen = CGFloat(baseH + waveH)

            let x1 = center.x + CGFloat(cos(angle)) * r0
            let y1 = center.y + CGFloat(sin(angle)) * r0
            let x2 = center.x + CGFloat(cos(angle)) * (r0 + barLen)
            let y2 = center.y + CGFloat(sin(angle)) * (r0 + barLen)

            var path = Path()
            path.move(to: CGPoint(x: x1, y: y1))
            path.addLine(to: CGPoint(x: x2, y: y2))

            let isActive = i <= activeCount
            let opacity: Double = isActive ? 0.85 : 0.3
            let color: Color = isActive ? accentColor : .white

            context.stroke(
                path,
                with: .color(color.opacity(opacity)),
                style: StrokeStyle(lineWidth: 3.0, lineCap: .round)
            )
        }
    }
}

// MARK: - Play Button Overlay

private struct PlayButtonOverlay: View {
    let isPlaying: Bool
    let accentColor: Color
    let containerDiameter: CGFloat
    let onTap: () -> Void

    @State private var pingScale: CGFloat = 1.0
    @State private var pingOpacity: Double = 0.18

    private var buttonSize: CGFloat {
        min(max(containerDiameter * 0.58, 96), 128)
    }

    private var iconSize: CGFloat {
        min(max(buttonSize * 0.34, 28), 40)
    }

    var body: some View {
        ZStack {
            // Ping ring when playing
            if isPlaying {
                Circle()
                    .stroke(accentColor, lineWidth: 1.5)
                    .frame(width: buttonSize + 8, height: buttonSize + 8)
                    .scaleEffect(pingScale)
                    .opacity(pingOpacity)
                    .onAppear { startPing() }
                    .onDisappear { pingScale = 1; pingOpacity = 0.18 }
            }

            // Play button
            Button(action: onTap) {
                ZStack {
                    Circle()
                        .fill(
                            LinearGradient(
                                colors: [Color(hex: 0x1a1a1a), Color(hex: 0x0f0f0f)],
                                startPoint: .topLeading,
                                endPoint: .bottomTrailing
                            )
                        )
                        .overlay(
                            Circle()
                                .stroke(accentColor.opacity(0.28), lineWidth: 1)
                        )
                        .shadow(color: .black.opacity(0.45), radius: 12, y: 4)
                        .shadow(color: .white.opacity(0.05), radius: 0, x: 0, y: 1)

                    Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: iconSize, weight: .bold))
                        .foregroundColor(.white)
                        .offset(x: isPlaying ? 0 : 2)  // visual centering of play icon
                }
                .frame(width: buttonSize, height: buttonSize)
            }
            .buttonStyle(ScaleButtonStyle())
            .accessibilityLabel(isPlaying ? "Pause" : "Play")
        }
    }

    private func startPing() {
        withAnimation(.easeOut(duration: 2.0).repeatForever(autoreverses: false)) {
            pingScale = 1.5
            pingOpacity = 0
        }
    }
}

// MARK: - Scale Button Style

struct ScaleButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.9 : 1.0)
            .animation(.easeInOut(duration: 0.12), value: configuration.isPressed)
    }
}
