import Foundation

// Audio files picked from the device can carry hidden details: a title, artist, artwork, the
// recorder app, a project name, sometimes where and when it was made. Before a file is shared, only
// what's needed to play the sound is kept; everything else is blanked or removed. The sound itself
// isn't touched (nothing is re-encoded). Same rules as web audioTags.ts and Android AudioTags.kt.
//
// - MP4 / M4A / 3GP: tag boxes ("udta", "meta", "uuid", and any unknown top-level box) become empty
//   "free" boxes, padding ("free", "skip", "wide", FLAC padding) is zeroed in case it hides text,
//   and the creation and change dates are zeroed.
// - WAV: only "fmt ", "fact" and "data" stay; every other chunk becomes an empty "JUNK" chunk.
// - AIFF: only "COMM", "SSND" and "FVER" stay; every other chunk becomes an empty "FLLR" chunk.
// - CAF: only the chunks that describe and hold the sound stay; others become empty "free" chunks.
// - FLAC: only STREAMINFO and SEEKTABLE stay; other blocks (tags, pictures) become empty padding.
// - Ogg (Opus, Vorbis): the comment header is replaced by an empty one.
// - MP3 and AAC: ID3 tags at the start and ID3, APE and ID3v1 tags at the end are cut off.
// - AMR has no tags, so it's kept as it is.
// Anything else is refused (`AudioTagsError`), so a file is never shared with details still in it.
// Every loop moves forward on every step and nesting is capped, so a damaged file can't hang it.
struct AudioTagsError: LocalizedError {
    var errorDescription: String? {
        "MiniPod can't remove hidden details from this kind of file. Use MP3, M4A, WAV, AIFF, FLAC, CAF, Ogg or AMR."
    }
}

enum AudioTags {
    static func strip(_ data: Data) throws -> Data {
        var b = [UInt8](data)
        guard b.count >= 12 else { throw AudioTagsError() }
        if ascii(b, 4, 4) == "ftyp" { try stripMP4(&b, 0, b.count, 0); return Data(b) }
        if ascii(b, 0, 4) == "RIFF", ascii(b, 8, 4) == "WAVE" { try stripChunks(&b, bigEndian: false, keep: riffKeep, filler: "JUNK", sound: "data"); return Data(b) }
        if ascii(b, 0, 4) == "FORM", ["AIFF", "AIFC"].contains(ascii(b, 8, 4)) { try stripChunks(&b, bigEndian: true, keep: aiffKeep, filler: "FLLR", sound: "SSND"); return Data(b) }
        if ascii(b, 0, 4) == "caff" { try stripCAF(&b); return Data(b) }
        if ascii(b, 0, 4) == "OggS" { return Data(try stripOgg(b)) }
        if ascii(b, 0, 5) == "#!AMR" { return data }
        let start = try afterID3(b)
        if ascii(b, start, 4) == "fLaC" {
            var flac = Array(b[start...])
            return Data(try stripFLAC(&flac))
        }
        var sound = start
        while sound < b.count, sound - start < 65536, b[sound] == 0 { sound += 1 } // padding some encoders leave
        if sound + 1 < b.count, b[sound] == 0xff, b[sound + 1] & 0xe0 == 0xe0 {
            return Data(b[start..<(try endWithoutTags(b, sound))])
        }
        throw AudioTagsError()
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
    private static func synchsafe(_ b: [UInt8], _ at: Int) -> Int {
        Int(b[at] & 0x7f) << 21 | Int(b[at + 1] & 0x7f) << 14 | Int(b[at + 2] & 0x7f) << 7 | Int(b[at + 3] & 0x7f)
    }
    private static func set(_ b: inout [UInt8], _ at: Int, _ s: String) { b.replaceSubrange(at..<at + 4, with: Array(s.utf8)) }
    private static func zero(_ b: inout [UInt8], _ from: Int, _ to: Int) { if from < to { b.replaceSubrange(from..<to, with: repeatElement(0, count: to - from)) } }

    // MARK: MP3 and AAC

    /// Where the sound starts after any ID3v2 tags.
    private static func afterID3(_ b: [UInt8]) throws -> Int {
        var start = 0
        while start + 10 <= b.count, ascii(b, start, 3) == "ID3" {
            let next = start + 10 + synchsafe(b, start + 6) + (b[start + 5] & 0x10 != 0 ? 10 : 0)
            guard next <= b.count else { throw AudioTagsError() }
            start = next
        }
        return start
    }

    /// Where the sound ends, before any ID3v1, APE or ID3v2 tags at the end. Every step cuts at least 20 bytes.
    private static func endWithoutTags(_ b: [UInt8], _ start: Int) throws -> Int {
        var end = b.count
        while true {
            if end - start >= 128, ascii(b, end - 128, 3) == "TAG" { end -= 128; continue }
            if end - start >= 32, ascii(b, end - 32, 8) == "APETAGEX" {
                let size = le32(b, end - 32 + 12) // the items and this footer
                let total = size + (b[end - 32 + 23] & 0x80 != 0 ? 32 : 0)
                guard size >= 32, total <= end - start else { throw AudioTagsError() }
                end -= total; continue
            }
            if end - start >= 10, ascii(b, end - 10, 3) == "3DI" {
                let total = synchsafe(b, end - 4) + 20
                guard total <= end - start else { throw AudioTagsError() }
                end -= total; continue
            }
            return end
        }
    }

    // MARK: MP4

    private static let mp4KeepTop: Set<String> = ["ftyp", "moov", "mdat", "free", "skip", "wide", "moof", "mfra", "sidx", "styp", "pdin"]
    private static let mp4Containers: Set<String> = ["moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex", "moof", "traf", "mfra"]
    private static let mp4Tags: Set<String> = ["udta", "meta", "uuid", "Xtra", "ilst", "free", "skip", "wide"]
    private static let mp4Dated: Set<String> = ["mvhd", "tkhd", "mdhd"]

    private static func stripMP4(_ b: inout [UInt8], _ from: Int, _ to: Int, _ depth: Int) throws {
        guard depth <= 8 else { throw AudioTagsError() }
        var at = from
        while at + 8 <= to {
            var size = be32(b, at)
            var header = 8
            if size == 1 {
                guard at + 16 <= to, be32(b, at + 8) == 0 else { throw AudioTagsError() }
                size = be32(b, at + 12); header = 16
            } else if size == 0 { size = to - at }
            guard size >= header, at + size <= to else { throw AudioTagsError() }
            let type = ascii(b, at + 4, 4)
            if mp4Tags.contains(type) || (depth == 0 && !mp4KeepTop.contains(type)) {
                set(&b, at + 4, "free")
                zero(&b, at + header, at + size)
            } else if mp4Containers.contains(type) {
                try stripMP4(&b, at + header, at + size, depth + 1)
            } else if mp4Dated.contains(type) {
                // Version 0 keeps the creation and change dates in 4 bytes each, version 1 in 8.
                let n = b[at + header] == 1 ? 16 : 8
                if size >= header + 4 + n { zero(&b, at + header + 4, at + header + 4 + n) }
            }
            at += size
        }
    }

    // MARK: WAV, AIFF and CAF

    private static let riffKeep: Set<String> = ["fmt ", "fact", "data"]
    private static let aiffKeep: Set<String> = ["COMM", "SSND", "FVER"]

    private static func stripChunks(_ b: inout [UInt8], bigEndian: Bool, keep: Set<String>, filler: String, sound: String) throws {
        var at = 12
        while at + 8 <= b.count {
            let size = bigEndian ? be32(b, at + 4) : le32(b, at + 4)
            let end = at + 8 + size
            if end > b.count {
                // Recorders often leave a wrong size on the sound itself, which runs to the end.
                if ascii(b, at, 4) == sound { break }
                throw AudioTagsError()
            }
            if !keep.contains(ascii(b, at, 4)) { set(&b, at, filler); zero(&b, at + 8, end) }
            at = end + (size & 1)
        }
    }

    private static let cafKeep: Set<String> = ["desc", "data", "pakt", "kuki", "chan"]

    private static func stripCAF(_ b: inout [UInt8]) throws {
        var at = 8
        while at + 12 <= b.count {
            let type = ascii(b, at, 4)
            let high = be32(b, at + 4), low = be32(b, at + 8)
            // A "data" chunk of unknown size (all ones) runs to the end of the file.
            if type == "data", high == 0xffff_ffff, low == 0xffff_ffff { break }
            let end = at + 12 + low
            guard high == 0, end <= b.count else { throw AudioTagsError() }
            if !cafKeep.contains(type) { set(&b, at, "free"); zero(&b, at + 12, end) }
            at = end
        }
    }

    // MARK: FLAC

    private static func stripFLAC(_ b: inout [UInt8]) throws -> [UInt8] {
        var at = 4
        while true {
            guard at + 4 <= b.count else { throw AudioTagsError() }
            let last = b[at] & 0x80, type = b[at] & 0x7f
            let end = at + 4 + (Int(b[at + 1]) << 16 | Int(b[at + 2]) << 8 | Int(b[at + 3]))
            guard end <= b.count else { throw AudioTagsError() }
            if type != 0, type != 3 { b[at] = last | 1; zero(&b, at + 4, end) }
            at = end
            if last != 0 { break }
        }
        return Array(b[0..<(try endWithoutTags(b, at))])
    }

    // MARK: Ogg

    private struct OggPage { let flags: UInt8; let granule: ArraySlice<UInt8>; let serial: Int; let lacing: ArraySlice<UInt8>; let body: ArraySlice<UInt8>; let end: Int }

    private static func oggPage(_ b: [UInt8], _ at: Int) throws -> OggPage {
        guard ascii(b, at, 4) == "OggS", at + 27 <= b.count, b[at + 4] == 0 else { throw AudioTagsError() }
        let start = at + 27 + Int(b[at + 26])
        guard start <= b.count else { throw AudioTagsError() }
        let lacing = b[at + 27..<start]
        let length = lacing.reduce(0) { $0 + Int($1) }
        guard start + length <= b.count else { throw AudioTagsError() }
        return OggPage(flags: b[at + 5], granule: b[at + 6..<at + 14], serial: le32(b, at + 14), lacing: lacing, body: b[start..<start + length], end: start + length)
    }

    private static let crcTable: [UInt32] = (0..<256).map { i in
        var r = UInt32(i) << 24
        for _ in 0..<8 { r = r & 0x8000_0000 != 0 ? (r << 1) ^ 0x04c1_1db7 : r << 1 }
        return r
    }

    private static func oggBytes(_ flags: UInt8, _ granule: some Collection<UInt8>, _ serial: Int, _ seq: Int, _ lacing: some Collection<UInt8>, _ body: some Collection<UInt8>) -> [UInt8] {
        var out: [UInt8] = Array("OggS".utf8) + [0, flags] + granule
        for i in 0..<4 { out.append(UInt8(truncatingIfNeeded: serial >> (8 * i))) }
        for i in 0..<4 { out.append(UInt8(truncatingIfNeeded: seq >> (8 * i))) }
        out += [0, 0, 0, 0, UInt8(lacing.count)]
        out += lacing
        out += body
        var crc: UInt32 = 0
        for x in out { crc = (crc << 8) ^ crcTable[Int(((crc >> 24) ^ UInt32(x)) & 0xff)] }
        for i in 0..<4 { out[22 + i] = UInt8(truncatingIfNeeded: crc >> (8 * UInt32(i))) }
        return out
    }

    private static func stripOgg(_ b: [UInt8]) throws -> [UInt8] {
        // The first page holds only the identification header. The comment header (and, for Vorbis,
        // the setup header) follow and end a page, and the sound starts on a fresh page.
        let first = try oggPage(b, 0)
        guard first.lacing.count == 1, first.lacing.first! < 255 else { throw AudioTagsError() }
        let id = Array(first.body)
        let opus = ascii(id, 0, 8) == "OpusHead"
        let vorbis = id.first == 1 && ascii(id, 1, 6) == "vorbis"
        guard opus || vorbis else { throw AudioTagsError() }
        let wanted = opus ? 1 : 2
        var packets: [[UInt8]] = []
        var part: [UInt8] = []
        var at = first.end
        while packets.count < wanted {
            let p = try oggPage(b, at)
            guard p.serial == first.serial else { throw AudioTagsError() }
            var o = p.body.startIndex
            for l in p.lacing {
                let n = Int(l)
                part += p.body[o..<o + n]
                o += n
                if n < 255 { packets.append(part); part = [] }
            }
            at = p.end
            if packets.count > wanted || (packets.count == wanted && !part.isEmpty) { throw AudioTagsError() }
        }
        let comment = packets[0]
        guard opus ? ascii(comment, 0, 8) == "OpusTags" : (comment.first == 3 && ascii(comment, 1, 6) == "vorbis") else { throw AudioTagsError() }
        let empty: [UInt8] = opus ? Array("OpusTags".utf8) + [UInt8](repeating: 0, count: 8)
                                  : [3] + Array("vorbis".utf8) + [UInt8](repeating: 0, count: 8) + [1]
        var out = Array(b[0..<first.end])
        out.reserveCapacity(b.count)
        var seq = 1
        let zeroGranule = [UInt8](repeating: 0, count: 8)
        // New header pages: at most 255 lacing values each, a packet carrying on to the next page if needed.
        var lacing: [UInt8] = [], body: [UInt8] = [], continued = false
        func flush(_ next: Bool) {
            out += oggBytes(continued ? 1 : 0, zeroGranule, first.serial, seq, lacing, body)
            seq += 1; lacing = []; body = []; continued = next
        }
        for packet in [empty] + packets.dropFirst() {
            var o = 0
            while true {
                let n = min(255, packet.count - o)
                lacing.append(UInt8(n))
                body += packet[o..<o + n]
                o += n
                if lacing.count == 255 { flush(n == 255) }
                if n < 255 { break }
            }
        }
        if !lacing.isEmpty { flush(false) }
        // The sound is copied page by page, numbered on from the new header pages.
        while at < b.count {
            let p = try oggPage(b, at)
            guard p.serial == first.serial else { throw AudioTagsError() }
            out += oggBytes(p.flags, p.granule, p.serial, seq, p.lacing, p.body)
            seq += 1
            at = p.end
        }
        return out
    }
}
