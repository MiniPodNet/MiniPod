import Foundation

// Generates deterministic waveform bar heights from a pubkey seed
// Mirrors the AvatarPattern seed logic from AvatarPattern.tsx
enum WaveformGenerator {
    static func generate(from seed: String, count: Int = 36) -> [Double] {
        let seedValue = seed.unicodeScalars.reduce(0) { $0 + Int($1.value) }
        return (0..<count).map { i in
            let x = sin(Double(seedValue + i * 7)) * 10000
            let raw = x - floor(x)               // 0.0 – 1.0
            return 0.3 + raw * 0.7               // clamp to 0.3 – 1.0
        }
    }

}
