import Foundation
import CryptoKit

// MARK: - NIP-17: Private Direct Messages
// Kind 14 = text message, kind 15 = file message (MiniPod sends voice notes as kind 15 and
// shows kind 14 text that other apps send). Both travel gift-wrapped (NIP-59). A "room" is the
// set of the sender and every `p` tag; changing who is in it makes a new room.
// Spec: https://github.com/nostr-protocol/nips/blob/master/17.md

enum NIP17 {
    static let chatMessageKind = 14
    static let fileMessageKind = 15
    /// Kind 10050: the relays where a user wants to receive private messages.
    static let inboxRelaysKind = 10050
    /// NIP-17 says groups bigger than this should use another scheme. Counts everyone, you included.
    /// A quiet limit on group size, never shown as a number: past it people see "This group is full".
    static let maxParticipants = 50
    /// MiniPod's own tag inside the encrypted note: the same id across member changes, so a group
    /// stays one chat when people are added (NIP-17 itself starts a new room). Other apps ignore it.
    static let groupTag = "minipod-group"
    /// MiniPod's tag on a zap inside a chat: a kind 14 note ("⚡ Zapped 100 sats") that also
    /// carries the amount and the paid invoice. MiniPod shows it on the note it points to;
    /// other apps show the text. Nothing about the payment is published outside the room.
    static let zapTag = "minipod-zap"

    /// MiniPod's tag on a clip for Friends: one id shared by every friend's copy. Each friend gets
    /// their own note addressed only to them, so nobody sees who else got it. Other apps show it as
    /// a normal private voice note. In the sender's own copy a second value counts the friends.
    static let clipTag = "minipod-clip"
    /// In your own copy of a clip for Friends or only you: the one-time key its file was stored with, which can delete it.
    static let fileKeyTag = "minipod-file-key"
    /// Deletes your own clip, by its clip id, on every device of yours (sealed like the rest).
    static let deleteKind = 5
    /// On an answer, heart or zap: the Friends clip it's about. The sender's copy of the clip has
    /// another note id than the friend's, so the `e` tag alone would point to nothing there.
    static let aboutClipTag = "minipod-about-clip"

    /// A finished MiniPicks clip sent to the MiniPicks account to be approved before it's public.
    /// The value is the audio's own hash, so the same clip sent twice is still one clip.
    static let pickTag = "minipod-pick"
    /// On an earlier note re-sent to someone added to a group: who first recorded it.
    static let sharedFromTag = "minipod-shared-from"
    /// On the group notice that earlier notes were shared: how many.
    static let sharedNotesTag = "minipod-shared-notes"

    /// What a waiting MiniPicks clip is published with (its title is the note's title).
    struct Pick: Equatable {
        let id: String
        let summary: String?
        let hashtags: [String]
        let language: String?
    }

    // MARK: Encrypted files (voice notes)

    /// A voice note encrypted on the phone before it is uploaded. Each file gets its own key;
    /// the key travels only inside the gift-wrapped message.
    struct EncryptedFile {
        let data: Data
        let keyHex: String
        let nonceHex: String
        /// SHA-256 of the encrypted bytes (the Blossom address).
        let sha256: String
        /// SHA-256 of the original audio.
        let originalSha256: String
    }

    enum FileError: LocalizedError {
        case badKey, decryptionFailed, hashMismatch
        var errorDescription: String? {
            switch self {
            case .badKey:           return "The voice note's key is missing or broken"
            case .decryptionFailed: return "The voice note could not be decrypted"
            case .hashMismatch:     return "The downloaded voice note doesn't match the message"
            }
        }
    }

    /// AES-256-GCM with a 12-byte nonce; the output is ciphertext followed by the 16-byte tag.
    static func encryptFile(_ plain: Data) throws -> EncryptedFile {
        let key = SymmetricKey(size: .bits256)
        let nonce = AES.GCM.Nonce()
        let sealed = try AES.GCM.seal(plain, using: key, nonce: nonce)
        // Fresh Data so indices start at 0 (CryptoKit returns slices of its combined buffer).
        let data = Data(Array(sealed.ciphertext) + Array(sealed.tag))
        return EncryptedFile(
            data: data,
            keyHex: key.withUnsafeBytes { NIP19.bytesToHex(Array($0)) },
            nonceHex: NIP19.bytesToHex(Array(nonce)),
            sha256: sha256Hex(data),
            originalSha256: sha256Hex(plain)
        )
    }

    /// Decrypts a downloaded file. When the message names the encrypted file's hash (`x`), the
    /// bytes must match it, so a file server can't swap the audio.
    static func decryptFile(_ data: Data, keyHex: String, nonceHex: String, expectedSha256: String? = nil) throws -> Data {
        if let expected = expectedSha256?.lowercased(), !expected.isEmpty, sha256Hex(data) != expected {
            throw FileError.hashMismatch
        }
        guard let keyBytes = try? NIP19.hexToBytes(keyHex), keyBytes.count == 32,
              let nonceBytes = try? NIP19.hexToBytes(nonceHex), nonceBytes.count == 12,
              data.count > 16,
              let nonce = try? AES.GCM.Nonce(data: Data(nonceBytes)) else { throw FileError.badKey }
        do {
            let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: data.dropLast(16), tag: data.suffix(16))
            return try AES.GCM.open(box, using: SymmetricKey(data: Data(keyBytes)))
        } catch {
            throw FileError.decryptionFailed
        }
    }

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    // MARK: Building messages

    /// Kind 15 rumor for a voice note already encrypted and uploaded to `url`.
    static func voiceNoteRumor(
        sender: String,
        recipients: [String],
        url: String,
        fallbackURLs: [String] = [],
        file: EncryptedFile,
        mimeType: String,
        durationSeconds: Int?,
        subject: String? = nil,
        extraTags: [[String]] = [],
        createdAt: Int = Int(Date().timeIntervalSince1970)
    ) -> Rumor {
        var tags: [[String]] = recipients.map { ["p", $0] }
        tags += [
            ["file-type", mimeType],
            ["encryption-algorithm", "aes-gcm"],
            ["decryption-key", file.keyHex],
            ["decryption-nonce", file.nonceHex],
            ["x", file.sha256],
            ["ox", file.originalSha256],
            ["size", String(file.data.count)]
        ]
        // NIP-17: the same encrypted file on other servers, for when the first can't be reached.
        tags += fallbackURLs.map { ["fallback", $0] }
        if let durationSeconds { tags.append(["duration", String(durationSeconds)]) }
        if let subject, !subject.isEmpty { tags.append(["subject", subject]) }
        tags += extraTags
        return Rumor(pubkey: sender, kind: fileMessageKind, tags: tags, content: url, createdAt: createdAt)
    }

    // MARK: Reading messages

    struct FileReference: Equatable {
        let url: String
        let mimeType: String?
        let keyHex: String
        let nonceHex: String
        let sha256: String?
        let durationSeconds: Int?
        var fallbackURLs: [String] = []
        var isAudio: Bool { mimeType?.hasPrefix("audio/") ?? false }
    }

    struct Message: Identifiable, Equatable {
        /// .marmot: an MLS chat (White Noise and other Marmot apps), read through MarmotService.
        enum Transport: Equatable { case nip17, nip04, marmot }

        /// The rumor id (NIP-17) or event id (NIP-04).
        let id: String
        let sender: String
        /// Everyone in the room, the sender included.
        let participants: Set<String>
        let createdAt: Int
        let text: String?
        let file: FileReference?
        let subject: String?
        let replyTo: String?
        let via: Transport
        /// MiniPod's group id, when the note came from a MiniPod group.
        var groupId: String? = nil
        /// Set when the note is a clip for Friends, with its title and (own copy only) how many got it.
        var clipId: String? = nil
        var title: String? = nil
        var friendCount: Int? = nil
        /// Your own copy of a clip: the key its file was stored with, which can delete it.
        var fileKey: String? = nil
        /// The Friends clip this note answers.
        var aboutClip: String? = nil
        /// Set when the note is a MiniPicks clip waiting to be approved.
        var pick: Pick? = nil
        /// An earlier note re-sent by `sender` to someone new in the group: who first recorded it.
        /// It can't be proven, so it always shows as "shared by" the sender.
        var sharedFrom: String? = nil
        /// A notice, not a note: `sender` shared this many earlier notes with the people just added.
        var sharedNotes: Int? = nil
        /// Answers an invite link (docs/invites.md): its id. With `join`, it asks to join that group.
        var invite: String? = nil
        var join: String? = nil
        /// They joined MiniPod from your link: a card in Chats, not a note.
        var joined = false
        /// The voice note an invite link carried: kept only on this phone, never sent, so it can't be hearted.
        var fromInvite = false

        /// Who is speaking in the note.
        var speaker: String { sharedFrom ?? sender }
        /// What hearts and zaps are counted under: the same for the sender and every friend.
        var reactionKey: String { clipId ?? id }

        /// Same people, same room: the key used to group messages into chats.
        var roomKey: String { participants.sorted().joined(separator: ",") }
        var isGroup: Bool { participants.count > 2 }
        var isVoiceNote: Bool { file?.isAudio ?? false }
    }

    /// Reads a kind 14 or 15 rumor. Anything else, or a file without a key, is ignored.
    static func parse(_ rumor: Rumor) -> Message? {
        guard var message = parseNote(rumor) else { return nil }
        // Only between two people: an answer to a link goes to the one who made it.
        if message.participants.count == 2, let invite = rumor.value(InviteLink.inviteTag), invite.count == 16, invite.allSatisfy(\.isHexDigit) {
            message.invite = invite.lowercased()
            if let join = rumor.value(InviteLink.joinTag), join.count == 36 { message.join = join.lowercased() }
        }
        if message.clipId != nil, message.friendCount != nil, let key = rumor.value(fileKeyTag), key.count == 64, key.allSatisfy(\.isHexDigit) {
            message.fileKey = key
        }
        message.joined = message.participants.count == 2 && message.join == nil && rumor.kind == chatMessageKind && rumor.content.isEmpty
            && rumor.value(InviteLink.joinedTag) == "1"
        return message
    }

    /// The clip id in your note that you deleted a clip of yours.
    static func deletedClip(_ rumor: Rumor) -> String? { rumor.kind == deleteKind ? clipId(rumor) : nil }

    private static func parseNote(_ rumor: Rumor) -> Message? {
        let participants = Set(rumor.values("p") + [rumor.pubkey])
        let subject = rumor.value("subject")
        let replyTo = rumor.tags.first { $0.first == "e" && $0.count > 1 }?[1]
        let groupId = rumor.value(groupTag)
        switch rumor.kind {
        case chatMessageKind:
            if rumor.value(zapTag) != nil { return nil }   // a zap, shown on its note instead
            if let shared = rumor.value(sharedNotesTag).flatMap({ Int($0) }), groupId != nil {
                // Shown as a line in the group, never as a note.
                return Message(id: rumor.id, sender: rumor.pubkey, participants: participants, createdAt: rumor.sentAt,
                               text: nil, file: nil, subject: subject, replyTo: nil, via: .nip17, groupId: groupId,
                               sharedNotes: max(0, min(shared, 10_000)))
            }
            return Message(id: rumor.id, sender: rumor.pubkey, participants: participants, createdAt: rumor.sentAt,
                           text: rumor.content, file: nil, subject: subject, replyTo: replyTo, via: .nip17, groupId: groupId)
        case fileMessageKind:
            guard URLSafety.publicHTTPS(rumor.content) != nil,
                  let key = rumor.value("decryption-key"), let nonce = rumor.value("decryption-nonce"),
                  rumor.value("encryption-algorithm")?.lowercased() ?? "aes-gcm" == "aes-gcm" else { return nil }
            let file = FileReference(url: rumor.content, mimeType: rumor.value("file-type"), keyHex: key, nonceHex: nonce,
                                     sha256: rumor.value("x"), durationSeconds: rumor.value("duration").flatMap(AudioLength.seconds),
                                     fallbackURLs: Array(rumor.values("fallback").prefix(4)))
            return Message(id: rumor.id, sender: rumor.pubkey, participants: participants, createdAt: rumor.sentAt,
                           text: nil, file: file, subject: subject, replyTo: replyTo, via: .nip17, groupId: groupId,
                           clipId: clipId(rumor), title: rumor.value("title").map { String($0.prefix(200)) },
                           friendCount: rumor.tags.first { $0.count > 2 && $0[0] == clipTag }.flatMap { Int($0[2]) },
                           aboutClip: rumor.value(aboutClipTag), pick: pick(rumor),
                           sharedFrom: groupId == nil ? nil : rumor.value(sharedFromTag).flatMap { v in
                               v.count == 64 && v.allSatisfy(\.isHexDigit) && v.lowercased() != rumor.pubkey ? v.lowercased() : nil
                           })
        default:
            return nil
        }
    }

    private static func pick(_ rumor: Rumor) -> Pick? {
        guard rumor.value(groupTag) == nil, rumor.values("p").count == 1,
              let id = rumor.value(pickTag), id.count == 64, id == rumor.value("ox") else { return nil }
        var seen = Set<String>()
        let hashtags = rumor.values("t").map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
            .filter { !$0.isEmpty && $0.count <= 50 && seen.insert($0).inserted }
        return Pick(id: id, summary: rumor.value("summary").map { String($0.prefix(2000)) }, hashtags: Array(hashtags.prefix(12)),
                    language: rumor.value("l").flatMap { $0.count == 2 ? $0.lowercased() : nil })
    }

    /// Only a note to one person (or the sender's own copy) can be a Friends clip.
    private static func clipId(_ rumor: Rumor) -> String? {
        guard rumor.value(groupTag) == nil, rumor.values("p").count <= 1,
              let id = rumor.value(clipTag), !id.isEmpty, id.count <= 64 else { return nil }
        return id
    }

    /// A zap inside a chat: who paid, how much, and on which note. The amount must match the
    /// invoice it carries, so a typo in the tag can't show a different number.
    struct ChatZap: Equatable {
        let id: String
        let sender: String
        let target: String
        let sats: Int
    }

    static func parseZap(_ rumor: Rumor) -> ChatZap? {
        guard rumor.kind == chatMessageKind, let satsText = rumor.value(zapTag), let sats = Int(satsText), (1...Bolt11.maxSats).contains(sats),
              let target = rumor.tags.last(where: { $0.count > 1 && $0[0] == "e" })?[1] else { return nil }
        if let invoice = rumor.value("bolt11"), Bolt11.amountMsats(invoice) != sats * 1_000 { return nil }
        return ChatZap(id: rumor.id, sender: rumor.pubkey, target: rumor.value(aboutClipTag) ?? target, sats: sats)
    }

    /// Kind 10050 relay list: `["relay", "wss://…"]` tags.
    static func inboxRelays(from event: NostrEvent) -> [String] {
        guard event.kind == inboxRelaysKind else { return [] }
        var seen = Set<String>()
        return event.tags
            .filter { $0.first == "relay" && $0.count > 1 }
            .map { $0[1].trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { ($0.hasPrefix("wss://") || $0.hasPrefix("ws://")) && seen.insert($0).inserted }
    }
}
