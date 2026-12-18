import Foundation

/// Constant-time byte-array equality.
///
/// Plain `==` on `[UInt8]` short-circuits on the first differing byte, which leaks timing
/// information about how many leading bytes matched. For MAC / authentication-tag
/// comparisons this can become a side-channel, so always use this for secrets.
@inline(never)
func constantTimeEquals(_ lhs: [UInt8], _ rhs: [UInt8]) -> Bool {
    guard lhs.count == rhs.count else { return false }
    var diff: UInt8 = 0
    for i in 0..<lhs.count {
        diff |= lhs[i] ^ rhs[i]
    }
    return diff == 0
}
