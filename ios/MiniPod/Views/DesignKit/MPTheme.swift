import SwiftUI

// MARK: - MiniPod design kit: theme
// Colours and type for the design. Dark is the main look;
// Light, Ember and Forest are alternatives. Ember and Forest only change the accent used for
// the play button and the played part of the waveform, so the design stays calm.

enum MPStyle: String, CaseIterable, Identifiable {
    case dark, light, ember, forest

    var id: String { rawValue }
    var displayName: String { rawValue.capitalized }

    var palette: MPPalette {
        switch self {
        case .dark: return .dark
        case .light: return .light
        // Ember and Forest tint the background, the playing slab, the dot screen and the
        // signal colour, so they look clearly different from Dark (not just the accent).
        // Ember as it was before 28 Nov: Dark with the peach accent and the orange signal.
        case .ember: return .dark.withAccent(Color(hex: 0xF0A36F), on: Color(hex: 0x231208))
        case .forest:
            var p = MPPalette.dark.withAccent(Color(hex: 0x8FD3A8), on: Color(hex: 0x0D2416))
            p.background = Color(hex: 0x050A07)
            p.signal = Color(hex: 0x3DDC84)
            p.frameLight = Color(hex: 0x5E7A68); p.frameMid = Color(hex: 0x1F2E25); p.frameDark = Color(hex: 0x0C140F)
            p.shellTop = Color(hex: 0x1C2C22); p.shellBottom = Color(hex: 0x0B140F)
            p.panelTop = Color(hex: 0x15221A); p.panelBottom = Color(hex: 0x0A110D)
            p.keyTop = Color(hex: 0x18261D); p.keyBottom = Color(hex: 0x0E1712)
            p.onSignal = Color(hex: 0x05170C)
            p.playingSlabTop = Color(hex: 0x14221A)
            p.playingSlabBottom = Color(hex: 0x0B140F)
            p.screen = Color(hex: 0x020503)
            p.dotOff = Color(hex: 0x14201A)
            p.dotQuiet = Color(hex: 0x52665A)
            p.rim = Color(hex: 0x8FD3A8).opacity(0.12)
            p.cardTop = Color(hex: 0x8FD3A8).opacity(0.08)
            p.cardBottom = Color(hex: 0x8FD3A8).opacity(0.03)
            p.secondaryText = Color(hex: 0x86968C)
            p.glassFill = Color(hex: 0x0F1D15).opacity(0.75)
            return p
        }
    }

    var colorScheme: ColorScheme { self == .light ? .light : .dark }
}

/// Every colour the screens use. Views read these instead of hard-coding colours, so a
/// theme change is one switch.
struct MPPalette {
    // Defaults are the Dark palette; other palettes change only what differs.
    var background: Color = .black
    /// Top and bottom of a card's soft gradient.
    var cardTop: Color = Color.white.opacity(0.095)
    var cardBottom: Color = Color.white.opacity(0.035)
    var playingCardTop: Color = Color.white.opacity(0.13)
    var playingCardBottom: Color = Color.white.opacity(0.045)
    /// Thin edge around cards and glass, and the brighter edge on the playing card.
    var rim: Color = Color.white.opacity(0.10)
    var playingRim: Color = Color.white.opacity(0.16)
    /// The light catch along the top edge of glass.
    var highlight: Color = Color.white.opacity(0.22)
    /// Body text a little softer than pure white; titles use `hiText`.
    var text: Color = Color(hex: 0xDCDCE0)
    var hiText: Color = Color(hex: 0xEEEEF1)
    var secondaryText: Color = Color(hex: 0x8E8E93)
    var icon: Color = Color(hex: 0xD1D1D6)
    /// The play button and the played part of the waveform.
    var accent: Color = Color(hex: 0xF2F2F7)
    var onAccent: Color = .black
    var idleButton: Color = Color.white.opacity(0.22)
    var wave: Color = Color.white.opacity(0.26)
    var avatarFill: Color = Color(hex: 0x3A3A3C)
    var avatarText: Color = Color(hex: 0x8E8E93)
    /// Fallback glass fill where Liquid Glass isn't available (before iOS 26).
    var glassFill: Color = Color(hex: 0x1E1E20).opacity(0.72)
    var glassSelected: Color = Color.white.opacity(0.14)
    /// Card shadow: deep on dark backgrounds, faint on light ones (where a heavy shadow reads as a grey band).
    var cardShadow: Color = Color.black.opacity(0.45)
    /// The one signal colour. It only ever means "on" or "playing": the lit dots of the
    /// playing clip, the ring round the play button, and likes, reposts, zaps and saves once tapped.
    var signal: Color = Color(hex: 0xFF6A1A)
    /// Text on a button filled with the signal colour (Post).
    var onSignal: Color = .white
    /// The playing card is a solid graphite slab, so the dot screen and controls read clearly.
    var playingSlabTop: Color = Color(hex: 0x1C1C1F)
    var playingSlabBottom: Color = Color(hex: 0x111113)
    /// The black screen inside the playing card, and its unlit dots.
    var screen: Color = Color(hex: 0x050505)
    var dotOff: Color = Color(hex: 0x1B1B1B)
    var dotQuiet: Color = Color(hex: 0x5C5C58)
    /// The cassette: the metal frame, the shell inside it, the inset panels and the raised keys.
    var frameLight: Color = Color(hex: 0x6A6A6F)
    var frameMid: Color = Color(hex: 0x2A2A2D)
    var frameDark: Color = Color(hex: 0x141416)
    var shellTop: Color = Color(hex: 0x29292C)
    var shellBottom: Color = Color(hex: 0x141416)
    var panelTop: Color = Color(hex: 0x1B1B1E)
    var panelBottom: Color = Color(hex: 0x0F0F11)
    var keyTop: Color = Color(hex: 0x2B2B2F)
    var keyBottom: Color = Color(hex: 0x151517)

    static let dark = MPPalette()

    static let light: MPPalette = {
        var p = MPPalette()
        p.background = Color(hex: 0xF2F2F4)
        p.cardTop = .white
        p.cardBottom = Color(hex: 0xF7F7F9)
        p.playingCardTop = .white
        p.playingCardBottom = Color(hex: 0xF2F2F5)
        p.rim = Color.black.opacity(0.07)
        p.playingRim = Color.black.opacity(0.12)
        p.highlight = .white
        p.text = Color(hex: 0x2A2A2E)
        p.hiText = Color(hex: 0x16161A)
        p.frameLight = .white
        p.frameMid = Color(hex: 0xC9C9D0)
        p.frameDark = Color(hex: 0xA9A9B2)
        p.shellTop = Color(hex: 0xF6F6F9)
        p.shellBottom = Color(hex: 0xDEDEE4)
        p.panelTop = .white
        p.panelBottom = Color(hex: 0xECECF1)
        p.keyTop = .white
        p.keyBottom = Color(hex: 0xE6E6EB)
        p.secondaryText = Color(hex: 0x6C6C70)
        p.icon = Color(hex: 0x3A3A3C)
        p.accent = Color(hex: 0x111113)
        p.onAccent = .white
        p.idleButton = Color.black.opacity(0.12)
        p.wave = Color.black.opacity(0.22)
        p.avatarFill = Color(hex: 0xE5E5EA)
        p.avatarText = Color(hex: 0x8E8E93)
        p.glassFill = Color.white.opacity(0.78)
        p.glassSelected = Color.black.opacity(0.07)
        p.cardShadow = Color.black.opacity(0.07)
        p.signal = Color(hex: 0xE85A0C)
        p.playingSlabTop = .white
        p.playingSlabBottom = Color(hex: 0xF1F1F4)
        return p
    }()

    func withAccent(_ accent: Color, on onAccent: Color) -> MPPalette {
        var copy = self
        copy.accent = accent
        copy.onAccent = onAccent
        copy.playingRim = accent.opacity(0.45)
        copy.glassSelected = accent.opacity(0.2)
        return copy
    }
}

// MARK: - Environment

private struct MPPaletteKey: EnvironmentKey {
    static let defaultValue = MPPalette.dark
}

extension EnvironmentValues {
    var mpPalette: MPPalette {
        get { self[MPPaletteKey.self] }
        set { self[MPPaletteKey.self] = newValue }
    }
}

extension View {
    /// Applies a style to everything inside, including the system colour scheme.
    func mpStyle(_ style: MPStyle) -> some View {
        environment(\.mpPalette, style.palette)
            .preferredColorScheme(style.colorScheme)
    }
}

// MARK: - Type
// The system font (SF Pro) at medium weights. Titles lead; everything else is quieter.

enum MPFont {
    static let logo = Font.system(size: 31, weight: .bold, design: .rounded)
    static let cardTitle = Font.system(size: 16.5, weight: .medium)
    static let listenTitle = Font.system(size: 14.5, weight: .medium)
    static let meta = Font.system(size: 13.5)
    static let count = Font.system(size: 13)
    static let pill = Font.system(size: 15)
    static let tab = Font.system(size: 13.5, weight: .medium)
    static let sectionHeader = Font.system(size: 12, weight: .semibold)
    /// Numbers and small labels on the dot screen, in mono like a device readout.
    static let readout = Font.system(size: 11.5, weight: .semibold, design: .monospaced)
}
