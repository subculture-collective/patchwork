#!/usr/bin/env bash
set -euo pipefail

manifest=${1:?Usage: deploy-staging-digests.sh MANIFEST ENV_FILE [COMPOSE_FILE]}
env_file=${2:?Usage: deploy-staging-digests.sh MANIFEST ENV_FILE [COMPOSE_FILE]}
compose_file=${3:-docker-compose.staging.yml}
state_dir=${PATCHWORK_RELEASE_STATE_DIR:-/var/lib/patchwork/releases}

command -v jq >/dev/null
[[ -r "$manifest" && -r "$env_file" && -r "$compose_file" ]]

git_sha=$(jq -er '.gitSha' "$manifest")
[[ "$git_sha" =~ ^[0-9a-f]{40}$ ]] || {
    echo 'Refusing manifest without a full Git SHA.' >&2
    exit 1
}
map_tile_url=$(jq -er '.mapTileUrl' "$manifest")
[[ "$map_tile_url" =~ ^/tiles/us\.[0-9a-f]{64}\.pmtiles$ ]] || {
    echo 'Refusing manifest without a content-addressed map tile URL.' >&2
    exit 1
}
export STAGING_VITE_MAP_TILE_URL="$map_tile_url"
export STAGING_PATCHWORK_PM_TILES_FILENAME="${map_tile_url##*/}"
export VITE_MAP_TILE_URL="$map_tile_url"
export PATCHWORK_PM_TILES_FILENAME="${map_tile_url##*/}"

expected_web_api_base_url=${PATCHWORK_EXPECTED_WEB_API_BASE_URL:-}
if [[ -n "$expected_web_api_base_url" &&
      ! "$expected_web_api_base_url" =~ ^(https://|/) ]]; then
    echo 'Refusing a browser API base URL that is not HTTPS or same-origin.' >&2
    exit 1
fi

for service in api indexer moderation web; do
    image=$(jq -er ".images.${service}" "$manifest")
    [[ "$image" =~ @sha256:[0-9a-f]{64}$ ]] || {
        echo "Refusing non-digest image for ${service}." >&2
        exit 1
    }
    case "$service" in
        api) export PATCHWORK_API_IMAGE=$image ;;
        indexer) export PATCHWORK_INDEXER_IMAGE=$image ;;
        moderation) export PATCHWORK_MODERATION_IMAGE=$image ;;
        web) export PATCHWORK_WEB_IMAGE=$image ;;
    esac
done

# Preserve stable structural errors for malformed manifests, then establish
# cryptographic trust before pulling images or changing retained release state.
verify_script=${PATCHWORK_RELEASE_VERIFY_SCRIPT:-$(dirname "$0")/verify-release-trust.sh}
[[ -x "$verify_script" ]]
"$verify_script" "$manifest"

install -d -m 0750 "$state_dir"
if [[ -f "$state_dir/current-artifact-digests.json" ]]; then
    current_checksum="$state_dir/current-artifact-digests.json.sha256"
    [[ -r "$current_checksum" ]] || {
        echo 'Refusing to retain an unverified current rollback manifest.' >&2
        exit 1
    }
    (cd "$state_dir" && sha256sum -c "$(basename "$current_checksum")")
    cp "$state_dir/current-artifact-digests.json" \
        "$state_dir/previous-artifact-digests.json"
    sha256sum "$state_dir/previous-artifact-digests.json" \
        > "$state_dir/previous-artifact-digests.json.sha256"
fi

compose=(docker compose --env-file "$env_file" -f "$compose_file")
if [[ -n "${PATCHWORK_COMPOSE_OVERRIDE_FILE:-}" ]]; then
    [[ -r "$PATCHWORK_COMPOSE_OVERRIDE_FILE" ]]
    compose+=(-f "$PATCHWORK_COMPOSE_OVERRIDE_FILE")
fi
for attempt in 1 2 3; do
    if "${compose[@]}" --parallel 1 pull \
        patchwork-api patchwork-api-migrations \
        patchwork-spool patchwork-v2-backfill patchwork-v2-shadow patchwork-indexer-migrations \
        patchwork-thimble patchwork-moderation-migrations \
        patchwork-web; then
        break
    fi
    if [[ "$attempt" -eq 3 ]]; then
        echo 'Image pulls failed after three attempts; application runtimes were not changed.' >&2
        exit 1
    fi
    sleep 5
done
if [[ "${PATCHWORK_DEPLOY_EXTERNAL_POSTGRES:-false}" != 'true' ]]; then
    "${compose[@]}" up -d --wait postgres
fi
"${compose[@]}" run --rm --no-deps patchwork-api-migrations
"${compose[@]}" run --rm --no-deps patchwork-indexer-migrations
"${compose[@]}" run --rm --no-deps patchwork-moderation-migrations
projection_mode=$("${compose[@]}" config --format json | jq -er \
    '.services["patchwork-spool"].environment.INDEXER_PROJECTION_MODE')
runtime_services=(patchwork-spool patchwork-thimble patchwork-api patchwork-web)
revision_services=(patchwork-spool patchwork-thimble patchwork-api patchwork-web)
health_probes=(
    'patchwork-spool:4100'
    'patchwork-thimble:4200'
    'patchwork-api:4000'
)
if [[ "$projection_mode" == 'v2-shadow' ]]; then
    "${compose[@]}" run --rm --no-deps patchwork-v2-backfill
    runtime_services+=(patchwork-v2-shadow)
    revision_services+=(patchwork-v2-shadow)
    health_probes+=('patchwork-v2-shadow:4101')
fi
if [[ -n "${PATCHWORK_DEPLOY_RUNTIME_CHANGE_MARKER:-}" ]]; then
    : > "$PATCHWORK_DEPLOY_RUNTIME_CHANGE_MARKER"
fi
if [[ "$projection_mode" != 'v2-shadow' ]]; then
    "${compose[@]}" stop patchwork-v2-shadow >/dev/null 2>&1 || true
fi
"${compose[@]}" up -d --no-build --wait "${runtime_services[@]}"

for service in "${revision_services[@]}"; do
    container_id=$("${compose[@]}" ps -q "$service")
    [[ -n "$container_id" ]]
    revision=$(docker inspect --format \
        '{{index .Config.Labels "org.opencontainers.image.revision"}}' \
        "$container_id")
    [[ "$revision" == "$git_sha" ]] || {
        echo "Revision mismatch for ${service}: ${revision} != ${git_sha}." >&2
        exit 1
    }
done

for probe in "${health_probes[@]}"; do
    service=${probe%%:*}
    port=${probe##*:}
    "${compose[@]}" exec -T "$service" \
        wget -qO- "http://127.0.0.1:${port}/health/ready" >/dev/null
done

"${compose[@]}" exec -T patchwork-web sh -ceu \
    'grep -R -F -- "$1" /usr/share/nginx/html/assets >/dev/null' \
    _ "$map_tile_url"
if [[ -n "$expected_web_api_base_url" ]]; then
    "${compose[@]}" exec -T patchwork-web sh -ceu \
        'grep -R -F -- "$1" /usr/share/nginx/html/assets >/dev/null' \
        _ "$expected_web_api_base_url" || {
        echo 'Deployed web bundle does not contain the expected API base URL.' >&2
        exit 1
    }
fi
tile_bytes=$("${compose[@]}" exec -T patchwork-web sh -ceu \
    'curl -fsS --range 0-1023 "http://127.0.0.1:8080$1" | wc -c' \
    _ "$map_tile_url")
[[ "$tile_bytes" -eq 1024 ]] || {
    echo "Map tile range probe returned ${tile_bytes} bytes instead of 1024." >&2
    exit 1
}
if "${compose[@]}" exec -T patchwork-web \
    wget -qO- http://127.0.0.1:8080/tiles/us.pmtiles >/dev/null 2>&1; then
    echo 'Unversioned map tile URL must return 404.' >&2
    exit 1
fi

cp "$manifest" "$state_dir/current-artifact-digests.json"
sha256sum "$state_dir/current-artifact-digests.json" \
    > "$state_dir/current-artifact-digests.json.sha256"
echo "Staging deployment ready at ${git_sha}."
