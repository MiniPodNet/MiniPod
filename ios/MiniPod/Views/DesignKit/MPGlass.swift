import SwiftUI

// MARK: - MiniPod design kit: glass
// Floating controls (pills, the search button, dropdowns, the bottom bar) use Apple's Liquid
// Glass on iOS 26. Older iOS versions get a close match: a blurred material, a soft top
// highlight and a thin rim, so the app looks the same family everywhere.

extension View {
    /// Liquid Glass in the given shape, or a matching fallback before iOS 26.
    @ViewBuilder
    func mpGlass<S: InsettableShape>(in shape: S, selected: Bool = false) -> some View {
        if #available(iOS 26.0, *) {
            self.glassEffect(selected ? .regular.interactive() : .regular, in: shape)
        } else {
            self.modifier(MPGlassFallback(shape: shape, selected: selected))
        }
    }

    /// Glass for a capsule-shaped control.
    func mpGlassCapsule(selected: Bool = false) -> some View {
        mpGlass(in: Capsule(), selected: selected)
    }
}

private struct MPGlassFallback<S: InsettableShape>: ViewModifier {
    @Environment(\.mpPalette) private var palette
    let shape: S
    let selected: Bool

    func body(content: Content) -> some View {
        content
            .background(
                ZStack {
                    shape.fill(.ultraThinMaterial)
                    shape.fill(palette.glassFill)
                    if selected { shape.fill(palette.glassSelected) }
                    shape.fill(
                        LinearGradient(
                            colors: [palette.highlight.opacity(0.35), .clear],
                            startPoint: .top,
                            endPoint: .center
                        )
                    )
                }
            )
            .overlay(shape.strokeBorder(palette.rim, lineWidth: 1))
            .shadow(color: .black.opacity(0.35), radius: 14, y: 6)
    }
}
