# syntax=docker/dockerfile:1
FROM node:22-bookworm-slim AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build && npm prune --omit=dev && mkdir -p /app/client/app/build/outputs/apk/debug

FROM node:22-bookworm-slim
ARG APP_VERSION=""
ENV NODE_ENV=production \
    PHONELINK_CONFIG=/config/config.yaml \
    PHONELINK_VERSION="${APP_VERSION}"
WORKDIR /app
COPY --from=build --chown=node:node /app/node_modules ./node_modules
COPY --from=build --chown=node:node /app/dist ./dist
COPY --chown=node:node package.json ./
COPY --chown=node:node server ./server
# .dockerignore 只放行 build.gradle 与已构建的 APK；未构建 APK 时也能打包
COPY --chown=node:node client/app ./client/app
USER node
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD node -e "const c=require('yaml').parse(require('fs').readFileSync(process.env.PHONELINK_CONFIG,'utf8'));fetch('http://127.0.0.1:'+c.server.port+'/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"
CMD ["node", "--experimental-sqlite", "server/index.js"]
