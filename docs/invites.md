# Invite links

One link format, made and read the same way by the iPhone, Android and web apps.

```
https://minipod.net/i/<inviter npub>#<secret>
```

- The **path** names who sent it, so link previews (WhatsApp, Telegram) can show "Sam invited you".
  An npub is public anyway.
- The **part after `#`** never leaves the phone or browser: browsers don't send it to any server,
  and the website doesn't log it. It holds the invite id, the group (if any) and the key to the
  voice note (if any). Only people who have the link can hear the note.

## The secret

`base64url` (no padding) of these bytes, in order:

| bytes | what |
|---|---|
| 1 | version, `1` |
| 8 | invite id, random |
| 1 | flags: `1` = to a group, `2` = has a voice note |
| 16 | group reference (a random UUID made for the link, not the group's own id), only with flag 1 |
| 1 + n | group name, UTF-8, at most 60 bytes, only with flag 1 |
| 32 | encrypted file's SHA-256, only with flag 2 |
| 32 | AES-256-GCM key, only with flag 2 |
| 12 | AES-GCM nonce, only with flag 2 |
| 2 | note length in seconds, big-endian, only with flag 2 |
| 1 + n | file server origin, UTF-8 (`https://…`), only with flag 2 |

The voice note is encrypted exactly like a private note (AES-256-GCM, ciphertext then tag) and
stored on a file server at `<origin>/<sha256>`. The downloaded bytes must match the SHA-256.

The file is also looked for on the other usual private-note servers, under the same SHA-256, if the
one in the link doesn't answer.

Links last 7 days: the inviter's app keeps its own invites (id, group, group reference, time, note)
and ignores answers to one that is older, unknown or switched off. The group reference stays the same
when a group moves to Marmot.

## Answering an invite

Opening the link shows who sent it, the group's name and the voice note.

- **One-to-one:** the note is put in the person's chat with the inviter (kept on their device only,
  never sent again), and the inviter counts as someone they chose. Their first voice note back carries
  `["minipod-invite", "<id hex>"]`. When the inviter's app sees it, the person counts as someone the
  inviter chose (Chats, not Requests), and the inviter's copy of the note joins that chat too.
- **Group:** **Ask to join** sends the inviter one empty private message (NIP-17, kind 14) with
  `["minipod-invite", "<id hex>"]` and `["minipod-join", "<group reference>"]`. Neither side shows it
  as a chat.
  The inviter's app shows "Sam wants to join Book club" with **Add** and **Not now**.
  Only someone already in a private group can add a person, which is what keeps groups private.
  Adding uses the normal way of adding people (with "Share earlier notes?").

## Without the app

The page `minipod.net/i/…` plays the voice note in the browser, says who sent it, and offers the
App Store or Google Play (or "Use in this browser" on a computer).

- **Android:** the Play Store link carries the invite (`referrer=invite=<link>`); the app reads it
  once, right after install.
- **iPhone:** Apple passes nothing through an install, so the page copies the link before opening
  the App Store and MiniPod offers a Paste button on first open. iPhone's paste button reads only
  when it's tapped.
- After the new account is made (name and photo), the invite opens straight away.
