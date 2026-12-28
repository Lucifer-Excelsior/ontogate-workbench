ARG NODE_IMAGE=node:22-slim@sha256:bb1bfa8eeb0ecbb463fc52f1b689d147b73f53cc57ab6cf0d22eb27504e27070

FROM ${NODE_IMAGE} AS build
WORKDIR /workspace
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build && npm prune --omit=dev

FROM ${NODE_IMAGE} AS runtime
ENV NODE_ENV=production PORT=3100 WRANGLER_LOG_PATH=/tmp/wrangler.log
WORKDIR /app

COPY --from=build --chown=node:node /workspace/package.json /workspace/package-lock.json ./
COPY --from=build --chown=node:node /workspace/node_modules ./node_modules
COPY --from=build --chown=node:node /workspace/dist ./dist
COPY --from=build --chown=node:node /workspace/public ./public
COPY --from=build --chown=node:node /workspace/scripts/register-node-loader.mjs ./scripts/register-node-loader.mjs
COPY --from=build --chown=node:node /workspace/scripts/start-prod-server.mjs ./scripts/start-prod-server.mjs

USER node
EXPOSE 3100
HEALTHCHECK --interval=10s --timeout=3s --start-period=15s --retries=6 \
  CMD ["node", "-e", "fetch('http://127.0.0.1:3100/').then(r=>{if(!r.ok)process.exit(1)}).catch(()=>process.exit(1))"]

CMD ["node", "--import", "./scripts/register-node-loader.mjs", "./scripts/start-prod-server.mjs", "--port", "3100", "--hostname", "0.0.0.0"]
