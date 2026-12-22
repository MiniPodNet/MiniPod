import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { VitePWA } from 'vite-plugin-pwa'
import path from 'path'

export default defineConfig(({ mode }) => {
  const isDev = mode === 'development'

  return {
  plugins: [
    react(),
    VitePWA({
      injectRegister: null,
      registerType: 'prompt',
      includeAssets: ['favicon.png', 'apple-touch-icon.png', 'pwa-192x192.png', 'pwa-512x512.png'],
      manifest: {
        name: 'MiniPod',
        short_name: 'MiniPod',
        description: 'Short voice clips from people, not algorithms.',
        id: '/',
        start_url: '/app',
        scope: '/',
        theme_color: '#000000',
        background_color: '#000000',
        display: 'standalone',
        orientation: 'any',
        categories: ['music', 'entertainment'],
        // Enable background audio playback
        prefer_related_applications: false,
        icons: [
          {
            src: 'pwa-192x192.png',
            sizes: '192x192',
            type: 'image/png'
          },
          {
            src: 'pwa-512x512.png',
            sizes: '512x512',
            type: 'image/png'
          },
          {
            src: 'pwa-512x512.png',
            sizes: '512x512',
            type: 'image/png',
            purpose: 'any maskable'
          }
        ]
      },
      workbox: {
        mode: isDev ? 'development' : 'production',
        cleanupOutdatedCaches: true,
        // The server adds each clip's own preview to its page, and these stay plain files.
        navigateFallbackDenylist: [/^\/clip\//, /^\/api\//, /\.[a-z]+$/],
        // Notifications for new private notes (see src/mp/core/push.ts).
        importScripts: ['push-sw.js'],
        globPatterns: ['**/*.{js,css,html,ico,png,svg,woff2}']
      }
    })
  ],
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src')
    }
  },
  build: {
    minify: 'esbuild', // esbuild is faster and included by default
    target: 'es2020',
    cssCodeSplit: true,
    rollupOptions: {
      output: {
        manualChunks: {
          react: ['react', 'react-dom', 'zustand'],
          nostr: ['nostr-tools'],
        },
      },
    },
  },
  server: {
    host: '0.0.0.0', // Listen on all network interfaces
    port: 5174,
    strictPort: false,
    // Short links are kept by server/server.mjs: PORT=8080 node server/server.mjs
    proxy: { '/api/links': process.env.LINKS_SERVER || 'http://localhost:8080' }
  }
  }
})
