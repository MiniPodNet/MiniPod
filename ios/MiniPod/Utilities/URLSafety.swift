import Foundation

// MARK: - URLSafety
// URLs in Nostr events and profiles are written by strangers. Only public HTTPS addresses are
// fetched, so a post can't make the app probe the user's local network or read local files.

enum URLSafety {
    static func isPublicHTTPS(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "https",
              let host = url.host?.lowercased(),
              !host.isEmpty else { return false }
        return !isPrivateHost(host)
    }

    static func publicHTTPS(_ string: String) -> URL? {
        guard let url = URL(string: string.trimmingCharacters(in: .whitespacesAndNewlines)),
              isPublicHTTPS(url) else { return nil }
        return url
    }

    private static func isPrivateHost(_ rawHost: String) -> Bool {
        let host = rawHost.trimmingCharacters(in: CharacterSet(charactersIn: "[]."))
        if host == "localhost" || host.hasSuffix(".localhost") || host.hasSuffix(".local") { return true }

        if host.contains(":") {
            return host == "::1" || host == "::" || host.hasPrefix("fc") || host.hasPrefix("fd")
                || host.hasPrefix("fe8") || host.hasPrefix("fe9") || host.hasPrefix("fea") || host.hasPrefix("feb")
                || host.hasPrefix("::ffff:")
        }

        let octets = host.split(separator: ".").map { Int($0) }
        guard octets.count == 4, let a = octets[0], let b = octets[1] else {
            // An all-numeric host that isn't a dotted quad (e.g. 2130706433) can still reach
            // a loopback address, so it isn't treated as a public name.
            return host.allSatisfy { $0.isNumber }
        }
        return a == 0 || a == 10 || a == 127
            || (a == 100 && (64...127).contains(b))
            || (a == 169 && b == 254)
            || (a == 172 && (16...31).contains(b))
            || (a == 192 && b == 168)
    }
}

/// Downloads into memory, but never more than `limit` bytes. Addresses in notes and profiles are
/// written by strangers, whose server could otherwise send data until the app runs out of memory.
enum CappedDownload {
    static func data(for request: URLRequest, limit: Int, session: URLSession = .shared, redirects: Bool = true) async throws -> (Data, URLResponse) {
        let receiver = Receiver(limit: limit, redirects: redirects)
        let own = URLSession(configuration: session.configuration, delegate: receiver, delegateQueue: nil)
        defer { own.finishTasksAndInvalidate() }
        let task = own.dataTask(with: request)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                receiver.continuation = continuation
                task.resume()
            }
        } onCancel: { task.cancel() }
    }

    private final class Receiver: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        let limit: Int
        var continuation: CheckedContinuation<(Data, URLResponse), Error>?
        private var data = Data()
        private var tooBig = false

        let redirects: Bool

        init(limit: Int, redirects: Bool) { self.limit = limit; self.redirects = redirects }

        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            // Each hop is checked again: only ever to another public HTTPS address.
            completionHandler(redirects && request.url.map(URLSafety.isPublicHTTPS) == true ? request : nil)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
            tooBig = response.expectedContentLength > Int64(limit)
            completionHandler(tooBig ? .cancel : .allow)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive chunk: Data) {
            guard !tooBig else { return }
            if data.count + chunk.count > limit { tooBig = true; data = Data(); dataTask.cancel() } else { data.append(chunk) }
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            if tooBig { continuation?.resume(throwing: URLError(.dataLengthExceedsMaximum)) }
            else if let error { continuation?.resume(throwing: error) }
            else if let response = task.response { continuation?.resume(returning: (data, response)) }
            else { continuation?.resume(throwing: URLError(.badServerResponse)) }
            continuation = nil
        }
    }
}

/// Checks a "name@domain" address: it counts only when that domain says the name is this person.
enum NIP05 {
    @MainActor private static var known: [String: Bool] = [:]

    @MainActor static func belongs(_ address: String, to pubkey: String) async -> Bool {
        let key = address + " " + pubkey
        if let answer = known[key] { return answer }
        guard let answer = await ask(address, pubkey) else { return false }   // no answer: ask again next time
        known[key] = answer
        return answer
    }

    private static func ask(_ address: String, _ pubkey: String) async -> Bool? {
        let parts = address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().components(separatedBy: "@")
        guard parts.count == 2, !parts[0].isEmpty, parts[1].contains("."),
              parts[0].allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || "._-".contains($0)) }),
              parts[1].allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || ".-".contains($0)) }),
              let url = URLSafety.publicHTTPS("https://\(parts[1])/.well-known/nostr.json?name=\(parts[0])") else { return false }
        let quiet = URLSessionConfiguration.ephemeral
        quiet.timeoutIntervalForResource = 10
        guard let (data, response) = try? await CappedDownload.data(for: URLRequest(url: url), limit: 1_000_000, session: URLSession(configuration: quiet), redirects: false)
        else { return nil }
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              let names = ((try? JSONSerialization.jsonObject(with: data)) as? [String: Any])?["names"] as? [String: Any] else { return false }
        return names.contains { $0.key.lowercased() == parts[0] && ($0.value as? String)?.lowercased() == pubkey }
    }
}
