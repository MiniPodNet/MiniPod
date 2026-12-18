# MiniPod

MiniPod is a voice-first social app built on [Nostr](https://nostr.com). You listen to short voice
clips, post your own, reply with your voice, and send private voice notes to friends and small groups.

- **No accounts on our side.** Your identity is a Nostr key that stays on your device (or in a signer app you choose).
- **No tracking.** No analytics, no ads, no data collection.
- **Private by design.** Private notes are end-to-end encrypted ([NIP-17](https://github.com/nostr-protocol/nips/blob/master/17.md)); group chats use [Marmot](https://github.com/marmot-protocol). Imported audio has its hidden tags (location, device, name) removed before upload.

## What's in this repository

| Folder | What it is |
|---|---|
| [`ios/`](ios) | iPhone app (Swift, SwiftUI) |
| [`android/`](android) | Android app (Kotlin, Jetpack Compose) |
| [`web/`](web) | Web app (TypeScript, React), installable as a PWA, plus the small server that serves it |
| [`talk-bridge/`](talk-bridge) | Optional server for the Ask assistant and notification sign-up |
| [`push-watcher/`](push-watcher) | Optional server that sends content-free "new private note" alerts |

The three apps talk to public Nostr relays and media servers directly. The two servers are optional:
without them the apps still work, just without Ask and notifications.

## Building

See each folder's README. In short:

```bash
# iPhone (Xcode 26)
cd ios && ./scripts/fetch-marmotkit.sh && open MiniPod.xcodeproj

# Android (JDK 17+)
cd android && ./gradlew assembleDebug

# Web (Node 22+)
cd web && npm install && npm run dev
```

## Privacy

The privacy policy is at [minipod.net/privacy](https://minipod.net/privacy) and in [`web/public/privacy.html`](web/public/privacy.html).

## Reporting a security problem

Please email info@minipod.net rather than opening a public issue.

## License

[MIT](LICENSE)
