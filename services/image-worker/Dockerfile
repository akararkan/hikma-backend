# Nibras image worker — libvips via sharp. One small, separate deployable (spec §2): a hostile image can
# crash THIS process, never the API.
FROM node:22-bookworm-slim AS deps
WORKDIR /app
COPY package.json package-lock.json* ./
RUN npm ci --omit=dev

FROM node:22-bookworm-slim
ENV NODE_ENV=production \
    TMP_DIR=/tmp/image-worker \
    VIPS_CONCURRENCY=1 \
    SHARP_CACHE_MB=50
WORKDIR /app
COPY --from=deps /app/node_modules ./node_modules
COPY package.json ./
COPY src ./src
# Non-root. Run read-only with a tmpfs (see docker-compose.yml, profile `image-worker`): --read-only --tmpfs /tmp:size=256m
# --cap-drop ALL, plus an egress policy that allows only RabbitMQ, the API and object storage.
USER node
HEALTHCHECK --interval=20s --timeout=5s --start-period=30s --retries=3 CMD ["node", "src/healthcheck.js"]
CMD ["node", "src/main.js"]
