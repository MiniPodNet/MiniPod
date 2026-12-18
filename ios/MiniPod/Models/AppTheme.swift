import SwiftUI

// MARK: - App Theme

enum AppTheme: String, CaseIterable, Codable {
    case cyan
    case purple
    case green
    case pink
    case orange
    case yellow

    var displayName: String { rawValue.capitalized }

    var accentHex: UInt64 {
        switch self {
        case .cyan:   return 0x06b6d4
        case .purple: return 0xa855f7
        case .green:  return 0x22c55e
        case .pink:   return 0xec4899
        case .orange: return 0xf97316
        case .yellow: return 0xeab308
        }
    }

    var accentColor: Color { Color(hex: accentHex) }

    var accentRGB: (Double, Double, Double) {
        let r = Double((accentHex >> 16) & 0xFF) / 255.0
        let g = Double((accentHex >> 8) & 0xFF) / 255.0
        let b = Double(accentHex & 0xFF) / 255.0
        return (r, g, b)
    }

    func colors(mode: ColorMode) -> ThemeColors {
        let accent = accentColor
        let rgb = accentRGB

        switch mode {
        case .dark:
            return ThemeColors(
                accent: accent,
                accentBorder: accent.opacity(0.35),
                accentSurface: accent.opacity(0.12),
                textPrimary: Color(hex: 0xf8fafc),
                textSecondary: Color(hex: 0xf8fafc).opacity(0.7),
                borderBase: Color.white.opacity(0.12),
                cardBg: Color(red: 8/255, green: 13/255, blue: 22/255).opacity(0.92),
                appBg: Color(red: 4/255, green: 7/255, blue: 12/255),
                dockBg: Color(red: 10/255, green: 15/255, blue: 28/255),
                micButtonBg: Color(hex: 0xf8fafc),
                micButtonText: Color(hex: 0x020617),
                progressFill: accent,
                rgb: rgb
            )
        case .light:
            return ThemeColors(
                accent: accent,
                accentBorder: accent.opacity(0.4),
                accentSurface: accent.opacity(0.1),
                textPrimary: Color(hex: 0x0f172a),
                textSecondary: Color(hex: 0x0f172a).opacity(0.68),
                borderBase: Color.black.opacity(0.12),
                cardBg: Color.white.opacity(0.96),
                appBg: Color(hex: 0xf1f5f9),
                dockBg: Color.white.opacity(0.92),
                micButtonBg: Color(hex: 0x0f172a),
                micButtonText: Color(hex: 0xf8fafc),
                progressFill: accent,
                rgb: rgb
            )
        }
    }
}

// MARK: - Color Mode

enum ColorMode: String, CaseIterable, Codable {
    case dark
    case light

    var colorScheme: ColorScheme {
        self == .dark ? .dark : .light
    }
}

// MARK: - Theme Colors

struct ThemeColors {
    let accent: Color
    let accentBorder: Color
    let accentSurface: Color
    let textPrimary: Color
    let textSecondary: Color
    let borderBase: Color
    let cardBg: Color
    let appBg: Color
    let dockBg: Color
    let micButtonBg: Color
    let micButtonText: Color
    let progressFill: Color
    let rgb: (Double, Double, Double)

    /// Gradient for the app background
    var appBgGradient: LinearGradient {
        LinearGradient(
            colors: [appBg, appBg.opacity(0.85)],
            startPoint: .top,
            endPoint: .bottom
        )
    }
}

// MARK: - FeedFilter

enum FeedFilter: String, CaseIterable {
    case miniPicks = "MiniPicks"
    case following = "Following"
    case global = "Global"
    case custom = "Custom"
}

// MARK: - FeedSelection
//
// Represents the user's current feed configuration: which filters are active
// and which have the "& Replies" sub-toggle enabled.

struct FeedSelection: Equatable {
    // MiniPicks is the launch feed: the curator npub's audio posts, newest first.
    var activeFilters: Set<FeedFilter> = [.miniPicks]
    var repliesEnabled: Set<FeedFilter> = []

    var hasActiveFilter: Bool { !activeFilters.isEmpty }

    mutating func toggle(_ filter: FeedFilter) {
        // Exclusive selection: tapping a filter switches to it as the only active feed.
        // If it's already the only active filter, keep it (don't deactivate to empty state).
        guard activeFilters != [filter] else { return }
        activeFilters = [filter]
        repliesEnabled = repliesEnabled.intersection([filter])
    }

    /// design: feeds can be combined. Tapping adds or removes one; at least one stays on.
    mutating func toggleCombined(_ filter: FeedFilter) {
        if activeFilters.contains(filter) {
            guard activeFilters.count > 1 else { return }
            activeFilters.remove(filter)
            repliesEnabled.remove(filter)
        } else {
            activeFilters.insert(filter)
        }
    }

    /// design: one "Include replies" switch for every feed that's on.
    mutating func setRepliesForAll(_ on: Bool) {
        repliesEnabled = on ? activeFilters : []
    }

    mutating func toggleReplies(for filter: FeedFilter) {
        guard activeFilters.contains(filter) else { return }
        if repliesEnabled.contains(filter) {
            repliesEnabled.remove(filter)
        } else {
            repliesEnabled.insert(filter)
        }
    }

    func isActive(_ filter: FeedFilter) -> Bool { activeFilters.contains(filter) }
    func repliesOn(_ filter: FeedFilter) -> Bool { repliesEnabled.contains(filter) }

    /// Stable cache key for the current active-filters set (ignores replies — cached separately).
    var cacheKey: String {
        activeFilters.map { $0.rawValue }.sorted().joined(separator: "+")
    }
}
