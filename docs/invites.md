# Sharing links

Every link MiniPod makes is short, and made and read the same way by the iPhone, Android and web apps.

| link | opens | ends |
|---|---|---|
| `minipod.net/c/<code>` | a public clip | never |
| `minipod.net/p/<code>` | a chat with the person whose link it is (their own invite) | never |
| `minipod.net/p/<code>?profile` | that person's page, shared by anyone. Nobody is told | never |
| `minipod.net/n/<code>#<key>` | a private voice note, for one person | when they reply, after 7 days, or when switched off |
| `minipod.net/g/<code>#<key>` | a private group (you still have to be let in) | when switched off |

A link invites. Someone without MiniPod sees who sent it, and joins to listen: a private note doesn't
play on the page at all, and a public clip plays its first 10 seconds (never more than half).

## What the website knows

- `<code>` is 11 letters and digits (65 bits), worked out from the contents with SHA-256. It can't be
  guessed or counted through, and a code can't be pointed at something else later.
- For `/n/` and `/g/` the website keeps a **locked** copy. `<key>` (16 random bytes, base64url) is
  after the `#`, which browsers never send to a server. The website can't read who is in a group, a
  group's name or a note. It can see who made the link, because they sign it.
- There are no analytics, no third-party scripts and no cookies on these pages.

## Making one

`POST /api/links` with JSON. The answer is `201 {"code": "…"}`.

- Clip: `{"kind":"c","id":…,"author":…,"eventKind":1222,"relays":[…]}`
- Person: `{"kind":"p","pubkey":…}`
- Note or group: `{"kind":"n"|"g","body":…,"off":…,"auth":…}`
  - `body`: base64url of nonce (12) + AES-128-GCM ciphertext + tag (16). Additional data:
    `minipod-link:<kind>:<maker's public key, hex>`. The plaintext is described below.
  - `off`: SHA-256 (hex) of a secret, itself 64 hex characters, hashed as text. Only the maker has it.
  - `auth`: a signed Nostr event, kind 27235, empty content, tags `u` =
    `https://minipod.net/api/links`, `method` = `POST`, `payload` = SHA-256 (hex) of
    `<kind>.<body>.<off>`. It is never sent to a relay.

`GET /api/links/<code>` gives it back: 404 when there's none, 410 when it ended.
`DELETE /api/links/<code>` with `{"key":"<the secret>"}` ends it: the locked copy is deleted and the
code can't be used again. A wrong secret gets the same 404 as an unknown code.

## Opening one safely

The app checks everything itself and doesn't take the website's word for it:

1. `auth` is signed, has exactly one `u` and one `payload`, and they match. So nobody, the website
   included, can make a link that seems to come from someone else.
2. The body unlocks with the key, the kind and that public key.
3. `/n/` holds a note and no group; `/g/` holds a group.
4. Invisible and direction-changing characters are dropped from names.
5. The note is only fetched from the usual private-note servers. A link that names another address
   can't make the app call it, which would show its owner where you are.

## The plaintext of a note or group link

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

The voice note is encrypted exactly like a private note (AES-256-GCM, ciphertext then tag) and stored
at `<server>/<sha256>`. The downloaded bytes must match the SHA-256. The file is stored with a one-time
key that the maker keeps until the link ends.

The group reference isn't the group's own id, and stays the same when the group moves to Marmot.

## When a link ends

The maker's app ends it on the website, and tries again next time if the website can't be reached. It
ignores answers to a link that ended either way. If nobody answered, it also deletes the note's file.
If someone did, the file stays, like any private note's, so both can hear it again.

A group has one link. Asking for it again gives the same one; switching it off makes the next one new.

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

## Joining from a link

A new account made from a link follows the person who made it (shown as a switch, on, before joining;
follows are public on Nostr) and lands on the note, the group, the clip or the chat.

Their app also sends the maker one empty private message (NIP-17, kind 14) with
`["minipod-joined", "1"]`, and `["minipod-invite", "<id hex>"]` when it was a note's link. The join
screen says so. The maker sees "Joined from your link" with **Say hello** and **Add to Friends**, at most
3 at a time. It's never shown as a chat. A group's link doesn't send it: asking to join says the same.

- **Android:** the Play Store link carries the invite (`referrer=invite=<link>`); the app reads it once,
  right after install. Google Play sees that link, key included: the price of landing straight on it.
- **iPhone:** Apple passes nothing through an install, so the page copies the link before opening the App
  Store and MiniPod offers a Paste button on first open. The clipboard is cleared once it's read.
- On Android, "I have MiniPod" names the app's package, so another app can't claim the link.

## Running the server

`web/server/links.mjs` keeps links in memory, or in Firestore when `LINKS_PROJECT` is set.

- Firestore: a collection `links`, with a time-to-live rule on `expireAt`. Expiry is also checked on
  every read, because that rule can run a day late.
- `TRUSTED_HOPS`: how many proxies in front add to `X-Forwarded-For` (default 1). Limits per address
  depend on it.
- Turn off request logs for `/c/`, `/p/`, `/n/`, `/g/` and `/api/links`: hosts often log addresses and
  paths by default. (Keys are never in them.)
