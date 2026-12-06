# ---------------------------------------------------------------------------
# Immutable image versioning (#109)
# Build args are injected by CI to produce deterministic, traceable images.
# ---------------------------------------------------------------------------
ARG GIT_SHA=unknown
ARG GIT_BRANCH=unknown
ARG BUILD_VERSION=0.0.0
ARG CI_RUN_ID=local

FROM node:22.23.5-alpine@sha256:1314fb30ec37592d5845e5a160d522c0e680972aa534549940b8d73bde88481a AS base

WORKDIR /app

ARG ALPINE_SECURITY_REFRESH=2026-10-11
RUN test -n "$ALPINE_SECURITY_REFRESH" \
    && apk upgrade --no-cache \
    && wget -qO /tmp/npm.tgz https://registry.npmjs.org/npm/-/npm-12.0.1.tgz \
    && echo '5e02bea4c784df1c3bbea9e55c7d2232329e1d1920c254789833ed9e8b0a5f16  /tmp/npm.tgz' \
        | sha256sum -c - \
    && mkdir /tmp/npm \
    && tar -xzf /tmp/npm.tgz -C /tmp/npm \
    && rm -rf /usr/local/lib/node_modules/npm \
    && mv /tmp/npm/package /usr/local/lib/node_modules/npm \
    && rm -rf /tmp/npm /tmp/npm.tgz \
    && wget -qO /tmp/brace-expansion.tgz \
        https://registry.npmjs.org/brace-expansion/-/brace-expansion-5.0.12.tgz \
    && echo 'ef8448ec78f20b692f04fa6d01f39b5ab34c66404bea3429f5a39c6c9e0be8b4  /tmp/brace-expansion.tgz' \
        | sha256sum -c - \
    && mkdir /tmp/brace-expansion \
    && tar -xzf /tmp/brace-expansion.tgz -C /tmp/brace-expansion \
    && rm -rf /usr/local/lib/node_modules/npm/node_modules/brace-expansion \
    && mv /tmp/brace-expansion/package \
        /usr/local/lib/node_modules/npm/node_modules/brace-expansion \
    && rm -rf /tmp/brace-expansion /tmp/brace-expansion.tgz \
    && wget -qO /tmp/undici.tgz \
        https://registry.npmjs.org/undici/-/undici-6.29.1.tgz \
    && echo '29c4b8e0b2d86cb8795571c1959012ce057a14ecfd34858335f47c31e770a04f  /tmp/undici.tgz' \
        | sha256sum -c - \
    && mkdir /tmp/undici \
    && tar -xzf /tmp/undici.tgz -C /tmp/undici \
    && rm -rf /usr/local/lib/node_modules/npm/node_modules/undici \
    && mv /tmp/undici/package /usr/local/lib/node_modules/npm/node_modules/undici \
    && rm -rf /tmp/undici /tmp/undici.tgz \
    && wget -qO /tmp/ip-address.tgz \
        https://registry.npmjs.org/ip-address/-/ip-address-10.4.0.tgz \
    && echo 'e1faffa2aa19b4382664fd78ab9e5bf06a6ddcc525bd9c82bd74522487be2932  /tmp/ip-address.tgz' \
        | sha256sum -c - \
    && mkdir /tmp/ip-address \
    && tar -xzf /tmp/ip-address.tgz -C /tmp/ip-address \
    && rm -rf /usr/local/lib/node_modules/npm/node_modules/ip-address \
    && mv /tmp/ip-address/package \
        /usr/local/lib/node_modules/npm/node_modules/ip-address \
    && rm -rf /tmp/ip-address /tmp/ip-address.tgz \
    && wget -qO /tmp/tar.tgz \
        https://registry.npmjs.org/tar/-/tar-7.5.21.tgz \
    && echo 'bcedf25a21daecd1a18fb5e19ab855b7d79ec8ef1da175e8ba85cfc0ed0069d1  /tmp/tar.tgz' \
        | sha256sum -c - \
    && mkdir /tmp/tar \
    && tar -xzf /tmp/tar.tgz -C /tmp/tar \
    && rm -rf /usr/local/lib/node_modules/npm/node_modules/tar \
    && mv /tmp/tar/package \
        /usr/local/lib/node_modules/npm/node_modules/tar \
    && rm -rf /tmp/tar /tmp/tar.tgz \
    && npm --version

FROM base AS deps

COPY package.json package-lock.json ./
COPY vendor/decode-uri-component ./vendor/decode-uri-component
COPY vendor/stream-json ./vendor/stream-json
COPY apps/mobile/package.json ./apps/mobile/package.json
COPY apps/web/package.json ./apps/web/package.json
COPY services/api/package.json ./services/api/package.json
COPY services/indexer/package.json ./services/indexer/package.json
COPY services/moderation-worker/package.json ./services/moderation-worker/package.json
COPY packages/at-lexicons/package.json ./packages/at-lexicons/package.json
COPY packages/at-client/package.json ./packages/at-client/package.json
COPY packages/shared/package.json ./packages/shared/package.json

RUN npm ci --no-audit --no-fund

FROM deps AS source

WORKDIR /app
COPY . .

FROM source AS runtime-files

RUN npm prune --omit=dev --no-audit --no-fund \
    && mv node_modules /runtime-node-modules

# Copy the pruned filesystem without inheriting dependency-install/cache layers.
FROM base AS runtime-base

# The self-hosted runners share one build cache, so the base stage's
# `apk upgrade` can be weeks old (2026-12-06: Trivy found busybox and OpenSSL
# fixes missing). Upgrade the runtime packages again for each revision.
ARG GIT_SHA
RUN test -n "$GIT_SHA" && apk upgrade --no-cache

COPY --from=runtime-files /runtime-node-modules /app/node_modules
COPY --from=runtime-files /app /app

# The services run with node directly, so no runtime image ships npm or the
# tar copy bundled inside it (Trivy flagged npm's tar 7.5.x on 2026-12-06).
RUN rm -rf /usr/local/lib/node_modules/npm \
    /usr/local/bin/npm \
    /usr/local/bin/npx

# The services run as this fixed non-root identity. They write no files except the
# API's bind-mounted source-refresh evidence, whose host directory belongs to this group.
RUN addgroup -S -g 10001 patchwork \
    && adduser -S -D -H -u 10001 -G patchwork -s /sbin/nologin patchwork

FROM runtime-base AS api-runtime

ARG GIT_SHA
ARG GIT_BRANCH
ARG BUILD_VERSION
ARG CI_RUN_ID
LABEL org.opencontainers.image.revision="${GIT_SHA}" \
      org.opencontainers.image.version="${BUILD_VERSION}" \
      org.opencontainers.image.ref.name="${GIT_BRANCH}" \
      com.patchwork.ci.run-id="${CI_RUN_ID}" \
      com.patchwork.service="api"
ENV NODE_ENV=production
USER 10001:10001
EXPOSE 4000
CMD ["node", "--import", "tsx", "services/api/src/index.ts"]

FROM runtime-base AS indexer-runtime

ARG GIT_SHA
ARG GIT_BRANCH
ARG BUILD_VERSION
ARG CI_RUN_ID
LABEL org.opencontainers.image.revision="${GIT_SHA}" \
      org.opencontainers.image.version="${BUILD_VERSION}" \
      org.opencontainers.image.ref.name="${GIT_BRANCH}" \
      com.patchwork.ci.run-id="${CI_RUN_ID}" \
      com.patchwork.service="indexer"
ENV NODE_ENV=production
EXPOSE 4100
USER 10001:10001
CMD ["node", "--import", "tsx", "services/indexer/src/index.ts"]

FROM runtime-base AS moderation-runtime

ARG GIT_SHA
ARG GIT_BRANCH
ARG BUILD_VERSION
ARG CI_RUN_ID
LABEL org.opencontainers.image.revision="${GIT_SHA}" \
      org.opencontainers.image.version="${BUILD_VERSION}" \
      org.opencontainers.image.ref.name="${GIT_BRANCH}" \
      com.patchwork.ci.run-id="${CI_RUN_ID}" \
      com.patchwork.service="moderation-worker"
ENV NODE_ENV=production
EXPOSE 4200
USER 10001:10001
CMD ["node", "--import", "tsx", "services/moderation-worker/src/index.ts"]

FROM source AS web-build

ARG VITE_APP_NAME=Patchwork
ARG VITE_API_BASE_URL=https://patchwork.subcult.tv/api
ARG VITE_DATA_MODE=api
ARG VITE_MAP_TILE_URL
ENV VITE_APP_NAME=${VITE_APP_NAME}
ENV VITE_API_BASE_URL=${VITE_API_BASE_URL}
ENV VITE_DATA_MODE=${VITE_DATA_MODE}
ENV VITE_MAP_TILE_URL=${VITE_MAP_TILE_URL}

RUN npm run build -w @patchwork/web

FROM nginx:1.31-alpine@sha256:713fc2ebfd92e8217db451477182ee91944b123d2b1ee9fd5a8c6e91ca6c3a11 AS web-runtime

ARG GIT_SHA
ARG GIT_BRANCH
ARG BUILD_VERSION
ARG CI_RUN_ID
LABEL org.opencontainers.image.revision="${GIT_SHA}" \
      org.opencontainers.image.version="${BUILD_VERSION}" \
      org.opencontainers.image.ref.name="${GIT_BRANCH}" \
      com.patchwork.ci.run-id="${CI_RUN_ID}" \
      com.patchwork.service="web"

ARG ALPINE_SECURITY_REFRESH=2026-10-11
RUN test -n "$ALPINE_SECURITY_REFRESH" \
    && apk upgrade --no-cache

# nginx runs as the image's unprivileged nginx user (uid and gid 101) on port 8080, so no
# process in the container runs as root. The pid file moves to /tmp, and the user owns the
# temp-file cache.
RUN sed -i -e '/^user /d' -e 's,^pid .*,pid        /tmp/nginx.pid;,' /etc/nginx/nginx.conf \
    && grep -q '^pid  *\/tmp\/nginx\.pid;$' /etc/nginx/nginx.conf \
    && ! grep -q '^user ' /etc/nginx/nginx.conf \
    && test "$(id -u nginx):$(id -g nginx)" = 101:101 \
    && chown -R 101:101 /var/cache/nginx

COPY --from=web-build /app/apps/web/dist /usr/share/nginx/html
COPY ./docker/nginx/patchwork-web.conf /etc/nginx/conf.d/default.conf

USER 101:101
EXPOSE 8080
CMD ["nginx", "-g", "daemon off;"]
