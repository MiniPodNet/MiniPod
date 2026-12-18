import SwiftUI

// MARK: - AvatarPatternView
// Deterministic generative avatar using SwiftUI Canvas
// Mirrors AvatarPattern.tsx: 5 blurred circles with pubkey-seeded positions

struct AvatarPatternView: View {
    let patternId: String      // First 6 hex chars of pubkey

    private var seed: Int {
        patternId.unicodeScalars.reduce(0) { $0 + Int($1.value) }
    }

    private func rand(_ index: Int) -> Double {
        let x = sin(Double(seed + index * 7)) * 10000
        return x - floor(x)
    }

    var body: some View {
        Canvas { context, size in
            // Background gradient
            let bgColors = [
                Color(red: 0.02, green: 0.05, blue: 0.12),
                Color(red: 0.04, green: 0.08, blue: 0.18)
            ]
            let bgGrad = Gradient(colors: bgColors)
            context.fill(
                Path(CGRect(origin: .zero, size: size)),
                with: .linearGradient(bgGrad, startPoint: .zero, endPoint: CGPoint(x: size.width, y: size.height))
            )

            // 5 blurred accent circles
            for i in 0..<5 {
                let x = rand(i * 3) * size.width
                let y = rand(i * 3 + 1) * size.height
                let r = CGFloat(rand(i * 3 + 2) * 0.5 + 0.2) * size.width

                var circle = Path()
                circle.addEllipse(in: CGRect(x: x - r/2, y: y - r/2, width: r, height: r))

                let hue = rand(i * 5) * 0.2 + 0.5  // blue-purple range
                let circleColor = Color(hue: hue, saturation: 0.7, brightness: 0.8)
                context.fill(circle, with: .color(circleColor.opacity(0.35)))
            }
        }
        // drawingGroup() rasterises the Canvas to a Metal-backed layer, so the
        // pattern is only re-computed when patternId changes, not on every redraw.
        .drawingGroup()
        .clipped()
    }
}

// MARK: - AvatarView

struct AvatarView: View {
    let avatarUrl: String?
    let patternId: String
    let size: CGFloat
    var cornerRadius: CGFloat = 12

    var body: some View {
        Group {
            if let urlString = avatarUrl, let url = URL(string: urlString) {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let img):
                        img.resizable().scaledToFill()
                    default:
                        AvatarPatternView(patternId: patternId)
                    }
                }
            } else {
                AvatarPatternView(patternId: patternId)
            }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: cornerRadius))
    }
}
