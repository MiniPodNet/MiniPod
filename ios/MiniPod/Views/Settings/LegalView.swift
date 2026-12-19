import SwiftUI

// MARK: - Legal document type

enum LegalDocument {
    case terms, privacy, community

    var title: String {
        switch self {
        case .terms:      return "Terms of Service"
        case .privacy:    return "Privacy Policy"
        case .community:  return "Community Guidelines"
        }
    }

    var sections: [(icon: String, title: String, body: String)] {
        switch self {
        case .terms:
            return [
                ("network",              "MiniPod is a Nostr Client",
                 "MiniPod is a client for the Nostr protocol — a decentralised, censorship-resistant network. MiniPod does not own, operate, or control any Nostr relay, and does not host, store, or moderate any content. All audio posts are broadcast directly by you to public Nostr relays of your choosing."),
                ("key.fill",             "Your Keys, Your Identity",
                 "Your Nostr keypair is generated on your device and belongs entirely to you. MiniPod has no access to your private key and cannot reset or recover it. You are solely responsible for keeping your private key safe."),
                ("waveform.circle.fill", "Your Content, Your Responsibility",
                 "Because Nostr is a permissionless protocol, MiniPod cannot prevent anyone from publishing to the network, nor can we remove content that has already been broadcast to relays. You are responsible for the audio you choose to publish."),
                ("trash.fill",           "Removing Your Account",
                 "Deleting your account in Settings removes your keys and all local data from this device. Because Nostr is a public protocol, audio already broadcast to relays may continue to be accessible on the network. MiniPod cannot delete content from relays it does not operate."),
                ("arrow.triangle.2.circlepath", "Changes",
                 "These terms may be updated from time to time. Continued use of the app after changes constitutes acceptance of the revised terms.")
            ]

        case .privacy:
            return [
                ("hand.raised.fill", "What MiniPod Collects",
                 "MiniPod has no ads, no analytics and no tracking, and never asks for your name, email or phone number. We keep no record of what you listen to. Two features send something to MiniPod's server, and only if you choose to use them: notifications and Ask. Both are explained below."),
                ("key.fill", "Your Private Key",
                 "Your Nostr private key (nsec) is kept in your device's secure Keychain and is never sent to MiniPod. If you turn on iCloud Keychain backup, a copy is also kept in Apple's end-to-end encrypted iCloud Keychain. If you sign in with a signer app, MiniPod never sees the key at all."),
                ("waveform", "Audio You Publish",
                 "When you publish a clip, it goes directly from your device to a media server and to your Nostr relays. These are independent services not run by MiniPod. Published clips are public, and copies may stay on the network even if you delete them."),
                ("lock.fill", "Private Notes",
                 "Private and group notes are encrypted on your device. Only the people in the chat can open them. Voice notes are stored on media servers as scrambled files, uploaded under a one-time key so the server isn't told whose they are (if no server takes the note and one refuses that key, your own key is used with that server only). Relays can see that an encrypted note is waiting for someone, but not what it says. Relays aren't told who sent it."),
                ("bell.fill", "Notifications",
                 "Off until you turn them on. While they are on, MiniPod's server keeps your public key (npub) and this device's notification token, and sees when an encrypted note arrives for you. It can't see who sent it or what it says. Apple delivers the alert, which carries nothing about the note. Turning notifications off or signing out removes your details (if you're offline, as soon as MiniPod can reach its server). They are also removed if you don't open MiniPod for 30 days."),
                ("sparkles", "Ask",
                 "Ask is an AI assistant that uses Google Gemini. When you use it, your voice, what you type, your instructions, what Ask remembers about you and the titles of public clips it finds for you go straight from your device to Google, which handles them under its own terms. They don't pass through MiniPod's server. The server checks your public key and counts the minutes you use for the day, to keep use fair. When Ask looks something up on the web, only that question goes through MiniPod's server to Google, and the server doesn't keep it. What Ask remembers is kept on your device and, encrypted so only you can read it, on your relays. You can change or delete it in Settings."),
                ("iphone", "What Stays With You",
                 "Your block list, drafts, listening history and preferences are stored only on your device, separately for each account on it. Drafts aren't included in iCloud or computer backups. None of this is sent to MiniPod."),
                ("network", "Your Connection",
                 "Like any app or website, the relays, media servers and picture hosts MiniPod connects to can see your IP address. To hide it, use a VPN or a Tor app such as Orbot. MiniPod's website and server run on Google Cloud with request logs turned off, so MiniPod doesn't keep your IP address."),
                ("mic.fill", "Microphone",
                 "The microphone is on only while you record or talk to Ask, or while hands-free is on. Hands-free is off until you turn it on: the phone itself listens for \"Hey MiniPod\" and a few commands, using on-device speech recognition only, and that sound is never saved or sent. Recordings stay on your device until you publish or send them. What you say to Ask is sent as you speak, as explained above."),
                ("envelope.fill", "Contact",
                 "Questions about privacy? Reach us at info@minipod.net.")
            ]

        case .community:
            return [
                ("network",              "A Decentralised Network",
                 "MiniPod is a client for Nostr — an open, decentralised protocol. MiniPod does not control the network and cannot censor or remove content that has been broadcast to public relays. The Nostr protocol is permissionless by design."),
                ("person.slash.fill",    "Blocking Users",
                 "You can block any user from their profile. Blocking is local to your device — it immediately removes that user's posts from your feed. MiniPod does not have the ability to remove a user's content from the broader Nostr network."),
                ("flag.fill",            "Reporting",
                 "If you encounter content you find objectionable, use Report on the clip or on its creator's profile. You can publish a report on Nostr, which is public and signed by your account, or email the MiniPod team privately at info@minipod.net. Reporting a clip hides it for you straight away. While we cannot remove content from the Nostr network, we read every report and take it seriously."),
                ("music.mic",            "Audio Content",
                 "Clips on MiniPod are audio. Your profile can have a picture, and you can share a clip as a short video. You are responsible for making sure you have the right to share any audio or pictures you publish."),
                ("checkmark.shield.fill", "User Empowerment",
                 "Because Nostr is censorship-resistant, your primary tools for managing your experience are blocking and muting. These give you direct control over what appears in your feed without relying on a central authority.")
            ]
        }
    }
}

// MARK: - LegalView

struct LegalView: View {
    let document: LegalDocument
    @EnvironmentObject private var settings: SettingsViewModel

    var body: some View {
        ZStack {
            settings.colors.appBgGradient.ignoresSafeArea()

            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    ForEach(document.sections, id: \.title) { section in
                        HStack(alignment: .top, spacing: 14) {
                            Image(systemName: section.icon)
                                .font(.system(size: 18, weight: .semibold))
                                .foregroundColor(settings.colors.accent)
                                .frame(width: 30)
                                .padding(.top, 2)

                            VStack(alignment: .leading, spacing: 6) {
                                Text(section.title)
                                    .font(.system(size: 15, weight: .semibold))
                                    .foregroundColor(settings.colors.textPrimary)
                                Text(section.body)
                                    .font(.system(size: 13))
                                    .foregroundColor(settings.colors.textSecondary)
                                    .fixedSize(horizontal: false, vertical: true)
                                    .lineSpacing(3)
                            }
                        }
                        .padding(16)
                        .background(
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .fill(settings.colors.cardBg)
                        )
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
            }
        }
        .navigationTitle(document.title)
        .navigationBarTitleDisplayMode(.inline)
    }
}
