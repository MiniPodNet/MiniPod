# Ask server

Connects the apps' **Ask** assistant to Google Gemini, so the API key never goes to a phone. It also
takes notification sign-ups for `push-watcher`. Requests are signed with the person's Nostr key
([NIP-98](https://github.com/nostr-protocol/nips/blob/master/98.md)). Its logs hold only counts and errors: no IP addresses, keys or what anyone said.

```bash
cp .env.example .env    # then add your GEMINI_API_KEY
npm install
npm start               # listens on 127.0.0.1:8787
```

Settings are environment variables; see the top of `server.js` and `.env.example`.
