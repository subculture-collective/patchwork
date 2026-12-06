#!/usr/bin/env bash
set -Eeuo pipefail
umask 027

container="${PATCHWORK_SOURCE_REFRESH_CONTAINER:-patchwork-staging-api}"
host_dir="${PATCHWORK_SOURCE_REFRESH_HOST_DIR:-/srv/patchwork-public/source-refresh}"
container_dir="${PATCHWORK_SOURCE_REFRESH_CONTAINER_DIR:-/var/lib/patchwork/source-refresh}"
max_bytes="${PATCHWORK_SOURCE_REFRESH_MAX_BYTES:-2147483648}"
source_id="${1:-cpl}"

log() { printf '[%s] %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$*"; }

[[ "$max_bytes" =~ ^[0-9]+$ ]] || { log 'ERROR: evidence limit must be an integer.'; exit 2; }
# Each scheduled source has a reviewed adapter; see docs/source-refresh.md.
case "$source_id" in
    cpl)
        label='Chicago publisher'
        command=(node --import tsx src/source-refresh/chicago-public-library-run.ts "$container_dir") ;;
    hrsa-national)
        label='HRSA health-center'
        command=(node --import tsx src/source-refresh/source-runner-cli.ts --source=hrsa-national "--output=$container_dir" --mode=persist) ;;
    *) log 'ERROR: unknown scheduled source.'; exit 2 ;;
esac
docker inspect "$container" >/dev/null
mkdir -p "$host_dir"
# The API runs as a non-root uid:gid; its group owns the evidence directory, and the
# setgid bit keeps that group on new files. Older evidence needs the one-time grant in
# docs/source-refresh.md.
api_user="$(docker inspect "$container" --format '{{.Config.User}}')"
if [[ "$api_user" =~ ^[0-9]+:([0-9]+)$ ]]; then
    chgrp "${BASH_REMATCH[1]}" "$host_dir"
fi
chmod 2770 "$host_dir"
current_bytes="$(du -sb "$host_dir" | awk '{print $1}')"
if (( current_bytes >= max_bytes )); then
    log "ERROR: retained evidence uses ${current_bytes} bytes, at or above the ${max_bytes}-byte limit."
    exit 1
fi
mount_source="$(docker inspect "$container" --format '{{range .Mounts}}{{if eq .Destination "'"$container_dir"'"}}{{.Source}}{{end}}{{end}}')"
[[ "$mount_source" == "$host_dir" ]] || { log 'ERROR: API evidence bind mount does not match the configured host directory.'; exit 1; }

log "Starting bounded ${label} refresh."
docker exec -w /app/services/api "$container" "${command[@]}"
log "${label} refresh command completed; its result status distinguishes persistence from a skipped run."
