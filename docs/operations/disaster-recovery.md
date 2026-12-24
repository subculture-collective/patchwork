# PostgreSQL disaster recovery

## Objectives and present capability

The alpha targets an RTO below one hour and an RPO below 15 minutes. The
implemented mechanism is a validated PostgreSQL custom-format logical backup.
Point-in-time recovery and WAL archiving are not configured and must not be
claimed as available.

Run `scripts/backup-postgres.sh` at least every six hours and copy its `.dump`,
`.sha256`, and `.json` files to independently durable storage. The job writes a
Prometheus textfile at `PATCHWORK_BACKUP_METRICS_FILE`. The alert threshold of
7.5 hours allows one delayed six-hour run before paging.

On home staging, `patchwork-staging-backup.timer` invokes the installed copy of
`scripts/run-staging-backup.sh`. The wrapper derives `API_DATABASE_URL` from
the running staging API, uses the locally retained `postgres:16-alpine` client image
with `--pull=never`, and then delegates to the validated backup script. This
prevents the timer from silently backing up a development PostgreSQL container.
The archive and sidecars remain `0600`; the non-sensitive Prometheus textfile
is `0644` so the `nobody` node-exporter process can ingest it.

Use backup tooling from the same PostgreSQL major version as the source. The
script intentionally lets `pg_dump` reject a major-version mismatch rather
than producing ambiguous recovery evidence.

The backup is written with a restrictive `077` umask to a private temporary
directory, checked with
`pg_restore --list`, checksummed, and only then atomically published. The
backup script also requires the `pg_dump` major version to match the PostgreSQL
server major so an archive cannot introduce unsupported session settings. A failed
attempt publishes no archive and changes `patchwork_backup_last_attempt_success`
to zero without erasing the last-success timestamp.

## Restore procedure

1. Provision a new, empty PostgreSQL database with the same major version.
2. Stop application writes and record the incident and restore start times.
3. Select a backup and verify that its checksum sidecar is present.
4. Set `PGHOST`, `PGPORT`, `PGUSER`, and `PGDATABASE` to the empty target.
5. Set `RESTORE_VERIFICATION_SQL` to a statement that raises an error unless
   the expected projection and private-state invariants hold.
6. Run:

   ```bash
   SKIP_CONFIRM=yes REQUIRE_EMPTY_DATABASE=yes \
     scripts/restore-postgres.sh /backups/patchwork/patchwork_TIMESTAMP.dump
   ```

The script refuses a target containing any user table. It validates the
archive and optional checksum, restores with `--exit-on-error`, deletes all
browser sessions, OAuth state, and OAuth sessions in one transaction, runs the
operator verification SQL, proves that no session rows remain, and emits
measured `duration_seconds` and `recovery_point_seconds`.

At minimum, verification SQL must check:

- `indexer_aid_post_projections` and projection state are present;
- `request_workflows`, blocks, reports, and audit state have expected counts;
- `moderation_queue_items` and audit records have expected counts. Without the
  rows of delisted and suspended content, that content is public again;
- the three session tables are empty after invalidation.

Start the indexer first, then moderation, API, and web. Require deep readiness,
projection freshness, a new OAuth login, and the real browser smoke journey
before restoring traffic. Never reuse session cookies or OAuth payloads from a
backup.

## Backup monitoring

Home staging uses the host job collector, Uptime Kuma and ntfy. Watch
`patchwork-recovery-backup` on the production server and `patchwork-independent@backup`
on the development host. Both have a 900-second freshness threshold. The collector interval
and Kuma retries add detection delay. Prometheus rules below apply only on
installations that run Prometheus.

Run a restore drill at least quarterly and after material schema or backup
changes. Always restore into a disposable empty database; never use the live
database as the drill target.

## Independent recovery on the development host

The production server runs `patchwork-recovery-backup.timer` at minutes 08, 18, 28,
38, 48 and 58. This separate rapid directory keeps approximately two hours
of successful dumps. The original six-hour schedule and its retention remain
unchanged. The development host pulls at minutes 00, 10, 20, 30, 40 and 50. A new database
archive must be less than five minutes old. At nominal timing the preceding
snapshot is roughly twelve minutes old just before the next pull. A missed
run can exceed the objective. There is no continuous WAL recovery.

The independent timer uses the existing operator SSH route to stream the
archive, checksum sidecars, current and previous manifests, source evidence
and private attachment bucket directory into a restricted temporary directory
in memory. The checksum check runs before the encrypted Restic write.
Only the development host holds the repository password. Backups are separate from the
general host repository and excluded from the router. Restic keeps snapshots
within seven days of the newest snapshot and prunes daily at 02:04 UTC.
Expired data can persist until pruning, especially if backups stop.

To reinstall, install the two recovery-backup units under `deploy/systemd`
on the production server with the existing staging backup wrapper. On the development host install the
three independent units and copy `scripts/export-recovery-bundle.sh`,
`scripts/pull-recovery-bundle.sh` and `scripts/check-recovery-bundle.py`
to `/usr/local/lib/patchwork-recovery` as root with mode 0700.
Use the existing protected password and repository. Never initialize over
a recovery repository. Reload systemd and enable the corresponding timers.
Keep an owner-controlled credential recovery copy separate from the repository.
Never paste the key into logs, issues or the release manifest.

Run from a trusted checkout on the development host with Python 3.11+, Restic, Docker,
a local PostgreSQL 16 Alpine image and sufficient free memory.

```sh
sudo restic -r /var/lib/patchwork-recovery/repository -p /etc/patchwork-recovery/password check --read-data
sudo bash scripts/drill-independent-restore.sh
```

If the newest snapshot is incomplete, pass a verified earlier snapshot ID
to the drill. The drill checks bytes, extracts only database inputs to memory,
restores into an empty, network-isolated container, invalidates sessions and
checks database integrity. It removes the temporary target. Bucket files are
storage-engine data, not portable S3 objects. The database and bucket are
not a transactional snapshot. Before recovery to service, test compatible
object-store readback and access control, reconcile deletion markers, and
verify current credentials. Never promote drill output directly.

To stop this additional path, disable the independent backup and prune
timers on the development host and the rapid timer on the production server. Retain the repository,
credential and last known good copies until the owner resolves retention.
The original six-hour backup remains operational.

## Alternative S3 database and private-object replication

The validated local archive is necessary but does not survive loss of the
staging host. `scripts/replicate-independent-backup.sh` copies a checksum-
verified database archive and a snapshot of the private attachment bucket to a
separately configured S3-compatible destination. Each run uses a unique,
append-only snapshot prefix, requests destination-side encryption, reads the
database back for SHA-256 verification, and compares every attachment byte
after readback. It never deletes the source archive or object bucket.

Required protected configuration:

- `PATCHWORK_INDEPENDENT_BACKUP_URI` and destination AWS profile;
- `PATCHWORK_ATTACHMENT_SOURCE_URI` and source AWS profile;
- separate source/destination endpoints where applicable;
- `AES256` or KMS encryption, with the KMS key identifier held outside Git;
- a Prometheus textfile path exported by the host collector.

The destination account, credentials, encryption keys, and retention controls
must be independent of the staging host. A successful local mock or same-host
copy is mechanism evidence, not independent durability evidence. Before
launch, restore one replicated database archive into an isolated empty target,
validate session invalidation and required tables, and compare the restored
private-object snapshot. Record RPO, RTO, destination control owner,
retention/deletion handling, and the exact release revision.

`PatchworkIndependentBackupFailed` fires after a failed attempt and
`PatchworkIndependentBackupStale` fires when the last successful independent
snapshot is older than 7.5 hours. An absent metric is also a deployment error:
the alert rules and textfile collector must be checked together during setup.
