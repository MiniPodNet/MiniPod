# Stage 1: Build the app
FROM node:22 AS builder
WORKDIR /app
COPY package*.json ./
COPY . .
RUN npm install
RUN npm run build
# The server and the library that checks signatures, as one file: the image needs no node_modules.
RUN npx esbuild server/server.mjs --bundle --platform=node --format=esm --target=node22 --outfile=server-dist/server.mjs

# Stage 2: Serve the SPA + per-clip OG tags (server/server.mjs).
# Node >= 22 required: the OG server uses the global WebSocket client.
FROM node:22-alpine AS runner
WORKDIR /app
COPY --from=builder /app/dist ./dist
COPY --from=builder /app/server-dist ./server
EXPOSE 8080
CMD ["node", "server/server.mjs"]
