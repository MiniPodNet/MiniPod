// MiniPod notifications (loaded into the service worker). Pushes carry nothing: each one only
// means a private or group note arrived, so that's all this says.

// The page says when the person sends a note: their own copy comes back as a push too.
let lastSent = 0
self.addEventListener('message', (event) => {
  if (event.data?.type === 'minipod-sent') lastSent = Date.now()
})
const isSafari = /^((?!chrome|chromium|android|crios|fxios|edg).)*safari/i.test(self.navigator.userAgent)

self.addEventListener('push', (event) => {
  event.waitUntil((async () => {
    // Every push shows one: browsers turn off pushes that don't. The exception they allow (not
    // Safari) is while the site is on screen, which is when a person's own copy comes back.
    if (!isSafari && Date.now() - lastSent < 15000) {
      const open = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
      if (open.some((c) => c.visibilityState === 'visible')) return
    }
    await self.registration.showNotification('MiniPod', {
      body: 'New private note', tag: 'private', renotify: true,
      icon: '/pwa-192x192.png', badge: '/pwa-192x192.png', data: { url: '/app' },
    })
  })())
})

self.addEventListener('notificationclick', (event) => {
  event.notification.close()
  event.waitUntil((async () => {
    const open = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
    const app = open.find((c) => new URL(c.url).pathname.startsWith('/app'))
    if (app) return app.focus()
    return self.clients.openWindow(event.notification.data?.url || '/app')
  })())
})
