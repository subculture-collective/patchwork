# Jetstream v2 migration

Patchwork keeps the current v1 projection live while v2 rebuilds an isolated
copy. Do not point the live worker at v2 or reuse its checkpoint.

## Cursor and storage boundary

- v1 checkpoints use `jetstream-v1-time-us` and contain Unix-microsecond
  `time_us` values.
- v2 checkpoints use `jetstream-v2-time-us` and contain the time, in Unix
  microseconds, at which Jetstream saw the event. Until 2026-12-23 they used
  `jetstream-v2-seq` and contained event numbers. Each Jetstream server numbers
  events separately, so a saved number is only valid on the server that sent it.
  Migration `0018` carries the old position over and leaves the old row alone.
- v2 records, tombstones, identity state, account state, sync work, and
  projection freshness live in the `jetstream_v2_shadow` schema.
- Before cutover, v2 writes only in `v2-shadow` mode. After the atomic
  promotion, `v2-live` writes the public projection. The indexer rejects every
  other source/projection pairing.

The first v2 run snapshots only Patchwork commits from sequence zero, then
snapshots identity/account/sync history only for DIDs discovered in those
commits. It saves its checkpoint only after both bounded phases complete, set six
hours back because the archive can end more than an hour behind live. The normal
worker then calls `live()` from that time. A start with a checkpoint more than 35
hours old runs the same rebuild again. This avoids downloading
network-wide control history while preserving account deletion, repository sync,
and identity semantics for Patchwork participants. Commit records still pass
through Patchwork's `@patchwork/at-lexicons` and Zod normalization boundary.

Bluesky-hosted v2 replay combines an unauthenticated live WebSocket with
metered HTTP archive requests. Create an API key at
`https://bsky.network/account#api-keys-section-heading` and inject it only as
the `JETSTREAM_API_KEY` deployment secret. Patchwork refuses to start a v2
replay without it; the v1 worker neither requires nor receives this key.

## Start a rebuild

Apply the API and indexer migrations, run the bounded backfill, then explicitly
enable the shadow profile:

```sh
docker compose --profile jetstream-v2-shadow up -d \
  patchwork-api-migrations patchwork-indexer-migrations
docker compose --profile jetstream-v2-shadow run --rm patchwork-v2-backfill
docker compose --profile jetstream-v2-shadow up -d patchwork-v2-shadow
```

The profile is opt-in and does not replace `patchwork-spool`. Set
`JETSTREAM_API_KEY` before starting it. The SDK service origin defaults to
`https://jetstream.us-east.bsky.network` and may be overridden with
`INDEXER_V2_URL`.

## Compare projections

Query the shadow worker's internal comparison endpoint:

```sh
docker compose exec patchwork-v2-shadow \
  wget -qO- http://127.0.0.1:4101/migration/v2/compare
```

For each Patchwork collection, the response reports live and shadow counts,
URIs missing from either side, and current-CID mismatches. Investigate every
difference; do not treat equal counts alone as equivalence.

Also inspect `jetstream_v2_shadow.indexer_repo_reconciliation_queue`. A sync
event is a durable reconciliation trigger, not proof that repository
reconciliation has completed.

## Cutover gate

Before running `scripts/cutover-jetstream-v2.sql`, require all of the following:

1. The v2 replay has reached the live tail and the worker remains ready.
2. URI and current-CID comparisons are clean or every exception is explained.
3. Pending/failed repository reconciliation work is zero.
4. Account deletion and identity-cache behavior has been exercised locally or
   in an isolated environment.
5. The v1 worker and v2 shadow worker are both stopped at their durable
   checkpoints.

The SQL cutover copies the current public projection into the
`jetstream_v1_rollback` schema, replaces the public projection and control
tables from `jetstream_v2_shadow` in one transaction, and leaves
`jetstream-v1-time-us` untouched. Start only `patchwork-spool` afterward with
`INDEXER_JETSTREAM_VERSION=v2` and `INDEXER_PROJECTION_MODE=v2-live`; leave the
shadow worker stopped. Because Patchwork is not currently serving public
traffic, no time-based soak period is required.

## Roll back to event numbers

An image from before migration `0018` resumes from the `jetstream-v2-seq` row,
which still holds the position from the day of the upgrade. It also ignores later
changes to any record stored since then, because times are larger than event
numbers. Prefer a fix forward. If you must go back, stop the indexer and run this
first:

```sql
UPDATE indexer_aid_post_projections SET source_cursor = 0 WHERE source_cursor > 1e15;
UPDATE indexer_directory_resource_projections SET source_cursor = 0 WHERE source_cursor > 1e15;
UPDATE indexer_volunteer_profile_projections SET source_cursor = 0 WHERE source_cursor > 1e15;
UPDATE indexer_projection_tombstones SET source_cursor = 0 WHERE source_cursor > 1e15;
UPDATE indexer_network_accounts SET source_cursor = 0 WHERE source_cursor > 1e15;
UPDATE indexer_identity_cache SET source_cursor = 0 WHERE source_cursor > 1e15;
UPDATE indexer_repo_reconciliation_queue SET source_cursor = 0 WHERE source_cursor > 1e15;
```
