import Foundation

// Audio files picked from the device can carry tags: a title, artist, artwork, the recorder app,
// sometimes where and when it was made. Those are blanked before a file is shared. The sound itself
// isn't touched (nothing is re-encoded), and the file keeps its exact length, so nothing that points
// into it breaks. Same rules as web audioTags.ts and Android AudioTags.kt.
//
// - MP3 and AAC: ID3v2 at the start, ID3v1 and APE tags at the end, are cut off.
// - MP4 / M4A: "udta", "meta" and "uuid" boxes are turned into empty "free" boxes.
// - WAV: "LIST", "id3 " and "bext" chunks are turned into empty "JUNK" chunks.
enum AudioTags {
    static func strip(_ data: Data) -> Data {
        var b = [UInt8](data)
        guard b.count >= 12 else { return data }
        if ascii(b, 4, 4) == "ftyp" { stripMP4(&b, 0, b.count); return Data(b) }
        if ascii(b, 0, 4) == "RIFF", ascii(b, 8, 4) == "WAVE" { stripWAV(&b); return Data(b) }
        return Data(stripID3(b))
    }

    private static func ascii(_ b: [UInt8], _ at: Int, _ n: Int) -> String {
        guard at >= 0, at + n <= b.count else { return "" }
        return String(decoding: b[at..<at + n], as: UTF8.self)
    }
    private static func be32(_ b: [UInt8], _ at: Int) -> Int {
        Int(b[at]) << 24 | Int(b[at + 1]) << 16 | Int(b[at + 2]) << 8 | Int(b[at + 3])
    }
    private static func le32(_ b: [UInt8], _ at: Int) -> Int {
        Int(b[at]) | Int(b[at + 1]) << 8 | Int(b[at + 2]) << 16 | Int(b[at + 3]) << 24
    }

    private static func stripID3(_ b: [UInt8]) -> [UInt8] {
        var start = 0
        while start + 10 <= b.count, ascii(b, start, 3) == "ID3" {
            let size = Int(b[start + 6] & 0x7f) << 21 | Int(b[start + 7] & 0x7f) << 14 | Int(b[start + 8] & 0x7f) << 7 | Int(b[start + 9] & 0x7f)
            let footer = b[start + 5] & 0x10 != 0 ? 10 : 0
            let next = start + 10 + size + footer
            if next > b.count { break }
            start = next
        }
        var end = b.count
        var again = true
        while again {
            again = false
            if end - start >= 128, ascii(b, end - 128, 3) == "TAG" { end -= 128; again = true }
            if end - start >= 32, ascii(b, end - 32, 8) == "APETAGEX" {
                let size = le32(b, end - 32 + 12)
                let hasHeader = le32(b, end - 32 + 20) & 0x8000_0000 != 0
                let total = size + (hasHeader ? 32 : 0)
                if total <= end - start { end -= total; again = true }
            }
        }
        return start == 0 && end == b.count ? b : Array(b[start..<end])
    }

    private static let containers: Set<String> = ["moov", "trak", "mdia", "minf", "stbl", "edts", "dinf"]
    private static let mp4Tags: Set<String> = ["udta", "meta", "uuid"]

    private static func stripMP4(_ b: inout [UInt8], _ from: Int, _ to: Int) {
        var at = from
        while at + 8 <= to {
            var size = be32(b, at)
            var header = 8
            if size == 1 {
                guard at + 16 <= to else { break }
                let big = UInt64(be32(b, at + 8)) << 32 | UInt64(be32(b, at + 12))
                guard big <= UInt64(to - at) else { break }
                size = Int(big); header = 16
            } else if size == 0 { size = to - at }
            guard size >= header, at + size <= to else { break }
            let type = ascii(b, at + 4, 4)
            if mp4Tags.contains(type) {
                b.replaceSubrange(at + 4..<at + 8, with: Array("free".utf8))
                for i in at + header..<at + size { b[i] = 0 }
            } else if containers.contains(type) {
                stripMP4(&b, at + header, at + size)
            }
            at += size
        }
    }

    private static let wavTags: Set<String> = ["LIST", "id3 ", "ID3 ", "bext"]

    private static func stripWAV(_ b: inout [UInt8]) {
        var at = 12
        while at + 8 <= b.count {
            let size = le32(b, at + 4)
            let end = at + 8 + size
            if size < 0 || end > b.count { break }
            if wavTags.contains(ascii(b, at, 4)) {
                b.replaceSubrange(at..<at + 4, with: Array("JUNK".utf8))
                for i in at + 8..<end { b[i] = 0 }
            }
            at = end + (size & 1)
        }
    }
}
