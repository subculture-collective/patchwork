# Disposable private-attachment test service. Community MinIO is source-only:
# https://github.com/minio/minio#source-only-distribution
ARG MINIO_SOURCE_REVISION=7aac2a2c5b7c882e68c1ce017d8256be2feea27f
FROM golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
ARG MINIO_SOURCE_REVISION
RUN apk add --no-cache git ca-certificates
WORKDIR /src
RUN git init . \
    && git remote add origin https://github.com/minio/minio.git \
    && git fetch --depth=1 origin "$MINIO_SOURCE_REVISION" \
    && git checkout --detach FETCH_HEAD \
    && test "$(git rev-parse HEAD)" = "$MINIO_SOURCE_REVISION"
RUN CGO_ENABLED=0 go build -p=2 -trimpath -o /out/minio . \
    && go mod verify

FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e
ARG MINIO_SOURCE_REVISION
# CI passes its commit: the self-hosted runners share one build cache, which
# otherwise reuses the package layer below until its RUN text changes. Only
# this stage refreshes; the MinIO build above stays cached.
ARG CI_REVISION=local
LABEL org.opencontainers.image.source="https://github.com/minio/minio" \
      org.opencontainers.image.revision="$MINIO_SOURCE_REVISION" \
      org.opencontainers.image.licenses="AGPL-3.0-only"
RUN apk upgrade --no-cache \
    && apk add --no-cache ca-certificates curl \
    && addgroup -g 10001 minio \
    && adduser -D -H -u 10001 -G minio minio \
    && mkdir /data \
    && chown minio:minio /data
COPY --from=build /out/minio /usr/local/bin/minio
COPY --from=build /src/LICENSE /src/NOTICE /usr/share/licenses/minio/
USER 10001:10001
ENTRYPOINT ["/usr/local/bin/minio"]
CMD ["server", "/data"]
