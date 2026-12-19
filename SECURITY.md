# Security

## Reporting a problem

Please report security problems privately to **info@minipod.net**, not in a public issue.

Include what you found, how to reproduce it, and which app it affects (iPhone, Android, web, or one
of the servers). We'll reply as soon as we can, and let you know when a fix is out. Please give us
a reasonable time to fix it before you share details publicly.

## What's in scope

- The iPhone, Android and web apps in this repository
- `talk-bridge` (the Ask server) and `push-watcher` (notifications)

Nostr relays, signer apps, browser extensions and media servers run by others are out of scope;
please report problems in those to their makers.

## Keys in this repository

The Firebase API key in the Android app is a public client identifier, not a secret; access is
limited by Firebase settings, not by keeping it hidden. Real secrets (such as the Ask server's
`.env`) are never committed: see `talk-bridge/.env.example`.
