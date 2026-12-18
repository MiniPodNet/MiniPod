import Foundation

// MARK: - TimeFormatters
// Shared formatting utilities used across the MiniPod app.

enum TimeFormatters {

    // MARK: - Duration formatting

    /// Formats a TimeInterval in seconds as "M:SS", e.g. 125.0 → "2:05"
    static func formattedDuration(_ seconds: TimeInterval) -> String {
        guard seconds >= 0, !seconds.isNaN, !seconds.isInfinite else { return "0:00" }
        let total = Int(seconds)
        let m = total / 60
        let s = total % 60
        return String(format: "%d:%02d", m, s)
    }

    /// Formats an integer second count identically to `formattedDuration(_:)`.
    static func formattedDuration(_ seconds: Int) -> String {
        formattedDuration(TimeInterval(seconds))
    }

    // MARK: - Relative time (Unix timestamp → "2m", "3h", "5d")

    /// Returns a short relative string for a Unix timestamp integer (seconds since epoch).
    static func relativeTime(timestamp: Int) -> String {
        relativeTime(date: Date(timeIntervalSince1970: TimeInterval(timestamp)))
    }

    /// Returns a short relative string for a Date.
    static func relativeTime(date: Date) -> String {
        let diff = Date().timeIntervalSince(date)
        switch diff {
        case ..<60:            return "now"
        case ..<3_600:         return "\(Int(diff / 60))m"
        case ..<86_400:        return "\(Int(diff / 3_600))h"
        case ..<604_800:       return "\(Int(diff / 86_400))d"
        case ..<2_592_000:     return "\(Int(diff / 604_800))w"
        default:
            let formatter = DateFormatter()
            formatter.dateStyle = .medium
            formatter.timeStyle = .none
            return formatter.string(from: date)
        }
    }

    // MARK: - Relative date (for DraftsTab)

    // MARK: - Clock time

    // MARK: - Sats / zap amount formatting

}
