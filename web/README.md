# MiniPod for the web

React and TypeScript, built with Vite. Installable as a PWA. Requires Node 22 or later.

```bash
npm install
npm run dev     # development server
npm run build   # production build in dist/
```

`server/server.mjs` serves the built app and adds link previews for shared clips.
`Dockerfile` builds both into one small image.
