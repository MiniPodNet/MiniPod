// The legal pages, shared by Settings and /terms, /privacy and /community.
export type LegalPage = 'terms' | 'privacy' | 'community'
export const LEGAL: Record<LegalPage, { title: string; sections: [string, string][] }> = {
  terms: {
    title: 'Terms of Service', sections: [
      ['MiniPod is a Nostr Client', 'MiniPod is a client for the Nostr protocol — a decentralised, censorship-resistant network. MiniPod does not own, operate, or control any Nostr relay, and does not host, store, or moderate any content. All audio posts are broadcast directly by you to public Nostr relays of your choosing.'],
      ['Your Keys, Your Identity', 'Your Nostr keypair is generated on your device and belongs entirely to you. MiniPod has no access to your private key and cannot reset or recover it. You are solely responsible for keeping your private key safe.'],
      ['Your Content, Your Responsibility', 'Because Nostr is a permissionless protocol, MiniPod cannot prevent anyone from publishing to the network, nor can we remove content that has already been broadcast to relays. You are responsible for the audio you choose to publish.'],
      ['Removing Your Account', 'Deleting your account in Settings removes your keys and all local data from this browser. Because Nostr is a public protocol, audio already broadcast to relays may continue to be accessible on the network. MiniPod cannot delete content from relays it does not operate.'],
      ['Changes', 'These terms may be updated from time to time. Continued use of MiniPod after changes constitutes acceptance of the revised terms.'],
    ],
  },
  privacy: {
    title: 'Privacy Policy', sections: [
      ["What MiniPod Collects", "MiniPod has no ads, no analytics and no tracking, and never asks for your name, email or phone number. We keep no record of what you listen to. Two features send something to MiniPod's server, and only if you choose to use them: notifications and Ask. Both are explained below."],
      ["Your Private Key", "Your Nostr private key (nsec) is kept only in this browser's storage and is never sent to MiniPod. Someone who can use this browser may be able to get to it. If you sign in with a signer app or a browser extension, MiniPod never keeps the key at all."],
      ['Audio You Publish', 'When you publish a clip, it goes directly from your device to a media server and to your Nostr relays. These are independent services not run by MiniPod. Published clips are public, and copies may stay on the network even if you delete them.'],
      ["Private Notes", "Private and group notes are encrypted on your device. Only the people in the chat can open them. Voice notes are stored on media servers as scrambled files, uploaded under a one-time key so the server isn't told whose they are (if no server takes the note and one refuses that key, your own key is used with that server only). Relays can see that an encrypted note is waiting for someone, but not what it says. Relays aren't told who sent it."],
      ["Notifications", "Off until you turn them on. While they are on, MiniPod's server keeps your public key (npub) and this browser's notification token, and sees when an encrypted note arrives for you. It can't see who sent it or what it says. Your browser's notification service (run by Google, Apple, Mozilla or Microsoft) delivers the alert, which carries nothing about the note. Turning notifications off or signing out removes your details (if you're offline, as soon as MiniPod can reach its server). They are also removed if you don't open MiniPod for 30 days."],
      ["Ask", "Ask is an AI assistant that uses Google Gemini. When you use it, your voice, what you type, your instructions and what Ask remembers about you go through MiniPod's server to Google, which handles them under its own terms. MiniPod's server doesn't keep your conversations. It counts the minutes you use, under your public key, to keep use fair. What Ask remembers is kept on your device and, encrypted so only you can read it, on your relays. You can change or delete it in Settings."],
      ['What Stays With You', 'Your block list, drafts, listening history and preferences are stored only on this device, in this browser. None of this is sent to MiniPod.'],
      ["Your Connection", "Like any app or website, the relays, media servers and picture hosts MiniPod connects to can see your IP address. To hide it, use Tor Browser or a VPN. MiniPod's website and server run on Google Cloud with request logs turned off, so MiniPod doesn't keep your IP address."],
      ['Microphone', 'The microphone is on only while you record or talk to Ask. Recordings stay on your device until you publish or send them. What you say to Ask is sent as you speak, as explained above.'],
      ['Contact', 'Questions about privacy? Reach us at info@minipod.net.'],
    ],
  },
  community: {
    title: 'Community Guidelines', sections: [
      ['A Decentralised Network', 'MiniPod is a client for Nostr — an open, decentralised protocol. MiniPod does not control the network and cannot censor or remove content that has been broadcast to public relays. The Nostr protocol is permissionless by design.'],
      ['Blocking Users', "You can block any user from their profile. Blocking is local to your device — it immediately removes that user's posts from your feed. MiniPod does not have the ability to remove a user's content from the broader Nostr network."],
      ['Reporting', "If you encounter content you find objectionable, use Report on the clip or on its creator's profile. You can publish a report on Nostr, which is public and signed by your account, or email the MiniPod team privately at info@minipod.net. Reporting a clip hides it for you straight away. While we cannot remove content from the Nostr network, we read every report and take it seriously."],
      ['Audio Content', 'Clips on MiniPod are audio. Your profile can have a picture, and you can share a clip as a short video. You are responsible for making sure you have the right to share any audio or pictures you publish.'],
      ['User Empowerment', 'Because Nostr is censorship-resistant, your primary tools for managing your experience are blocking and muting. These give you direct control over what appears in your feed without relying on a central authority.'],
    ],
  },
}
