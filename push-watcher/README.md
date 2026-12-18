# Push watcher

Sends "new private note" alerts. It watches relays for encrypted private notes (gift wraps) addressed
to people who turned notifications on, and sends Apple, Google or the browser an alert that says
nothing about the note: not its content, its id, or who it's from. It never decrypts anything.

```bash
npm install
node watcher.js
```

It reads sign-ups from Firestore and its keys from Secret Manager (see the top of `watcher.js`).
