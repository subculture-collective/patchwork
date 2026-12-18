#!/usr/bin/env bash
# Run on the backup host. Never accept an existing target or expose a port.
set -Eeuo pipefail
archive=$(realpath "${1:?Pass the path to a Patchwork dump}")
[[ -s "$archive" && -s "$archive.sha256" ]]
restore="$(dirname "$0")/restore-postgres.sh"
[[ -r "$restore" ]]
start=$SECONDS
container=$(docker run --rm --detach --pull=never --network none --memory=2g \
    --tmpfs /var/lib/postgresql/data:size=1600m \
    -e POSTGRES_HOST_AUTH_METHOD=trust postgres:16-alpine)
trap 'docker rm -f "$container" >/dev/null' EXIT
for _ in {1..45}; do
    docker exec "$container" pg_isready -U postgres -h 127.0.0.1 >/dev/null && break
    sleep 1
done
docker cp "$archive" "$container:/tmp/"
docker cp "$archive.sha256" "$container:/tmp/"
docker exec -i -e PGHOST=127.0.0.1 -e PGUSER=postgres -e PGDATABASE=postgres \
    -e SKIP_CONFIRM=yes "$container" bash -s -- "/tmp/$(basename "$archive")" < "$restore"
docker exec -i "$container" psql -X -U postgres -v ON_ERROR_STOP=1 <<'SQL'
SET search_path TO public;
SELECT count(*) AS workflows FROM request_workflows;
SELECT count(*) AS projections FROM indexer_aid_post_projections;
SELECT count(*) AS listings FROM public_resource_listings;
SELECT count(*) AS attachments FROM private_attachments WHERE deleted_at IS NULL;
SELECT status, count(*) FROM source_refresh_candidates GROUP BY status;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_index WHERE NOT indisvalid)
        OR EXISTS (SELECT FROM request_workflows WHERE helper_capacity < 1)
        OR EXISTS (SELECT FROM indexer_aid_post_projections p
            WHERE NOT EXISTS (SELECT FROM indexer_projection_events e WHERE e.event_id=p.source_event_id))
        OR EXISTS (SELECT FROM public_resource_listings WHERE source_snapshot IS NULL OR source_url IS NULL)
        OR NOT EXISTS (SELECT FROM schema_migrations)
        OR NOT EXISTS (SELECT FROM moderation_schema_migrations)
        OR NOT EXISTS (SELECT FROM indexer_schema_migrations)
    THEN RAISE EXCEPTION 'Recovery integrity check failed'; END IF;
END $$;
SQL
echo "Isolated recovery and validation took $((SECONDS-start)) seconds."
