import Foundation

struct VoiceComment: Identifiable, Equatable {
    let id: String
    let postId: String      // Referenced audio post ID (e tag)
    let pubkey: String
    var username: String
    var avatarUrl: String?
    var avatarPattern: String
    let audioUrl: String
    let duration: Int
    let timestamp: Int
    var waveformData: [Double]

    var relativeTimestamp: String {
        let date = Date(timeIntervalSince1970: TimeInterval(timestamp))
        let diff = Date().timeIntervalSince(date)
        if diff < 60 { return "now" }
        if diff < 3600 { return "\(Int(diff / 60))m" }
        if diff < 86400 { return "\(Int(diff / 3600))h" }
        return "\(Int(diff / 86400))d"
    }
}
