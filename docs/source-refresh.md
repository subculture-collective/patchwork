# Source refresh

The first implementation unit is a read-only catalog comparison. It reads live
listing state in a repeatable-read, read-only PostgreSQL transaction and compares
a candidate catalog with each listing's latest applied source evidence, using the
original imported snapshot until such evidence exists. It does not
fetch sources, write changes, renew evidence, or schedule jobs.

From the repository root, with `API_DATABASE_URL` configured for the intended
database:

```sh
npm run resources:refresh:preview -w @patchwork/api -- /absolute/path/catalog.json
```

The file uses the same strict catalog schema as the existing resource importer.
Output is JSON with a candidate catalog hash, generation timestamp, counts,
before/after values, evidence, and base listing/profile revisions. Unknown flags,
including `--apply`, are rejected. A source hash supplied in a catalog is metadata;
this command does not independently verify it against downloaded source bytes.

Only contact changes can receive `contact-automation-candidate`: phone values
must contain 7–15 digits with ordinary telephone punctuation, and changed website
URLs must use HTTPS on the same hostname without credentials. This classification
is a proposal for later verified execution, not approval to publish. Newer source
evidence is required for changed content; future or expired retrieval dates fail
the policy. These format checks do not establish that a phone number or URL works.

Claims, service profiles, pending corrections, withdrawn listings, changed source
identity, divergent current contact details, contact removals, and all non-contact
changes require review. A missing row in a represented source produces a review
signal, never an automatic closure. Omitted sources are outside the comparison.
A preview never renews source or provider evidence; renewal is a separate step
(below). Original source snapshots, source expiry, profile history, and public
projections remain untouched.

## Renewing source evidence

Public-source evidence lasts 90 days from `source_retrieved_at`. After that the
listing still shows its address, with the date it was last checked and advice to
confirm it. Two kinds of address disappear instead:

- **Shelters** (`is_shelter`): the category is `shelter`, or the name mentions a
  shelter, a safe house or domestic violence.
- **Addresses in doubt** (`address_doubt`): the source's latest read no longer has
  the listing (`absent-from-source`) or gives a different address
  (`changed-at-source`), or an earlier read left it unconfirmed without recording
  why (`not-confirmed`).

Every applied renewal updates `address_doubt` for the listings it does not renew,
and records each change as a `source-address-doubt-changed` audit event. A doubt
never hides an address whose evidence is still current. Migration
`0058_keep_expired_public_addresses.sql` set the first values. To roll back,
recreate the `eligible_public_resource_addresses` view from migration `0028`; the
two columns can stay.

Previews and persisted candidates never extend evidence. To renew it, retrieve the
source again, rebuild its catalog with the same builder or adapter, and renew:

```sh
npm run resources:evidence:renew -w @patchwork/api -- /absolute/path/catalog.json
npm run resources:evidence:renew -w @patchwork/api -- /absolute/path/catalog.json --apply
```

The command runs the preview policy above against live state. It renews only
listings that policy classifies as `unchanged` and whose new retrieval date is
later than the current one and inside the 90-day window. A listing whose only
change is a coordinate move under 100 m (`COORDINATE_DRIFT_TOLERANCE_METERS`), with
the same street address and no other review reason, also renews: publisher
geocoders shift unchanged sites between exports, usually by less than 50 m. The
listing keeps its imported coordinates, and
the audit event records `coordinateDriftMeters`. A persisted run does not queue
that move for review either, and when a listing's evidence is unchanged or
differs only by that drift, the run supersedes any candidate still pending for
it from an earlier run. A renewal moves
`source_retrieved_at`, `source_expires_at` and the record's
`source_last_verified_at` to the new retrieval, and appends a
`source-evidence-renewed` audit event with the source and catalog hashes. It
never changes listing content, `source_snapshot`, claims or profiles. Changed,
claimed, withdrawn, corrected and absent listings are reported under `kept` and
keep their existing date until a reviewer handles them. Without `--apply`
the command is a dry run. It takes the catalog import lock and fails, renewing
nothing, if a listing changes while it runs.

The scheduled CPL and HRSA jobs below renew their own evidence this way after
every persisted run, using the catalog they just fetched. They are the only
sources registered for recurring collection; Vivery's terms do not authorize it
(see [source onboarding](./data/source-onboarding.md)). Every other source's
evidence expires 90 days after its last manual renewal unless someone fetches it
again and runs the command above.

The API's `/metrics` reports
`patchwork_public_resource_evidence_expiring_listings{family=...}`: listed
listings whose evidence expires within 14 days, per source family. The monitoring host's
`PatchworkSourceEvidenceExpiring` alert fires at 100 or more in one family, so a
batch whose addresses would become dated together is flagged two weeks ahead (see the
[incident runbook](./operations/incident-response.md#source-evidence-expiry)).

## Chicago Public Library publisher adapter

The first source adapter targets the pinned City of Chicago dataset
`x8fc-8rcq`. It requests at most 500 rows, sorts normalized branches by their
stable publisher IDs, rejects
redirects and non-JSON responses, caps the raw response at 1 MB, and requires a
complete feed of 75–100 unique branches. When a baseline is supplied, at least
90% of its identifiers must remain; a smaller feed fails before any artifact is
written.

```sh
npm run resources:refresh:cpl -w @patchwork/api -- /absolute/evidence/directory
```

The adapter validates branch identity from an official `chipublib.org/locations/`
URL, Chicago locality and coordinate bounds, Cook County assignment, ZIP and
phone formats, and the shared catalog schema. Unknown publisher fields survive
only in the exact raw response. The derived catalog carries publisher hours as
display text; it does not convert that text to qualified schedules or infer
eligibility, accessibility, closures, or services.

Artifacts are written only after every row validates:

- `raw/<sha256>.json` is the exact response body and is immutable by content hash.
- `runs/<timestamp>-<sha-prefix>.manifest.json` records the request/response URL,
  retrieval time, content type, ETag, Last-Modified value, byte and row counts,
  and raw/normalized hashes.
- `runs/<timestamp>-<sha-prefix>.catalog.json` is the strictly validated derived
  source catalog for the read-only refresh preview. Its `retrievedAt` is the
  date of that fetch, even when the bytes match an earlier run, so the newest
  catalog can renew source evidence. Manifests written before 2026-12-06 may
  carry `catalogRetrievedAt`, the earlier date their catalog was normalized with;
  verification still honours it.

Reusing an artifact path succeeds only when its bytes match exactly. HTTP errors,
timeouts, redirects, malformed or oversized bytes, partial feeds, duplicate IDs,
invalid normalized values, and schema failures retain no run artifacts. The
evidence directory is operational state and must stay outside the source tree.

## Persistent candidates and contact application

Migration `0036_source_refresh_candidates.sql` adds append-only source runs and
candidate state. It changes no existing table and requires no backfill. A reading
with the same raw SHA-256 as the newest run of its source is a replay: it returns
that run and creates no work. If the source said something else in between, the
same bytes are a new reading with a run of its own (since migration
`0063_repeated_source_readings`), so a change that the source took back is
superseded. An older reading that arrives late is a replay. A later fetch of the
same bytes has a different catalog hash because of its date; it is accepted only
if its normalized resources match the earlier run's. Unchanged rows are
retained in the run preview but do not create queue entries.

After producing a read-only preview, persist it with its retained manifest:

```sh
npm run resources:refresh:persist -w @patchwork/api -- \
  cpl /absolute/run.manifest.json /absolute/preview.json
```

Only a candidate already classified as `contact-automation-candidate` can use
the guarded application command:

```sh
npm run resources:refresh:apply-contact -w @patchwork/api -- \
  --candidate=00000000-0000-0000-0000-000000000000 --apply
```

Application runs in one transaction and locks the candidate and resource. It
rechecks the source/raw hash, changed-field set, import origin, listed and claim
state, listing and projection timestamps, the hash of the last applied change (or
of the imported snapshot while there is none), service-profile revision, pending corrections, and current contact baseline.
Only `phone` and same-host HTTPS `website` candidates can reach this point. A
failed guard rolls back and leaves the candidate pending. A successful update
changes only projection contact data, appends a public-resource audit event,
marks the candidate applied, and supersedes older pending contact candidates for
the resource.

The original `public_resource_listings.source_snapshot` remains immutable.
Subsequent previews use the most recent applied candidate as source evidence, so
later publisher changes compare against the last applied evidence without
silently renewing the initial snapshot. Review, new-listing and missing-feed
candidates have no automatic apply path.

The moderator console lists pending and resolved candidates through the
reviewer-only `/admin/source-refresh/candidates` API. It shows the retained
publisher URL and hash, retrieval time, classification reasons, changed fields,
and normalized before/after values. Reviewers may apply contact-only candidates
through the same transaction guards or dismiss a current candidate with a
reason and exact revision timestamp. Reviewers who are active members of the
organization claiming a listing cannot decide its candidate. A newly persisted
candidate atomically supersedes older pending candidates for the same resource.

## Bounded orchestration

The end-to-end command fetches and retains CPL evidence, computes a read-only
preview, persists the resulting review queue, and then renews source evidence
for the listings the fresh catalog shows unchanged, as described under
[renewing source evidence](#renewing-source-evidence). It never applies a
listing change. Its JSON result reports `renewed` and `renewalCounts`. A failed
renewal fails the run, which records a failed attempt, so
`PatchworkSourceRefreshFailed` fires:

```sh
npm run resources:refresh:cpl-run -w @patchwork/api -- \
  /absolute/evidence/directory
```

`API_DATABASE_URL` is required. A PostgreSQL advisory lock permits one CPL run
at a time; a concurrent invocation exits successfully with
`skipped-concurrent` before contacting the publisher. HTTP 429 and 5xx responses,
timeouts, and network failures receive at most three attempts with bounded
backoff. Publisher-contract, normalization, partial-feed, and evidence failures
are not retried. Evidence is written only after the entire publisher response
validates, and candidate persistence remains transactional and replay-safe.

The production server deployment runs this command through the enabled
`patchwork-source-refresh.timer` after deployment of the signed API image and
its database migrations. The API container supplies the intended
database connection and `/srv/patchwork-public/source-refresh` is bind-mounted
at `/var/lib/patchwork/source-refresh`. The API image runs as the non-root
`patchwork` user (uid and gid 10001), so the evidence directory belongs to that
group: the wrapper sets its group from the container's configured user and keeps
it at mode `2770`, and new evidence inherits the group. Evidence written while the
API ran as root needs a one-time grant on the host:

```sh
dir=/srv/patchwork-public/source-refresh
sudo chgrp -R 10001 "$dir/raw" "$dir/runs" "$dir/blobs"
sudo find "$dir/raw" "$dir/runs" "$dir/blobs" -type d -exec chmod g+rwxs {} +
sudo find "$dir/raw" "$dir/runs" "$dir/blobs" -type f -exec chmod g+r {} +
```

The wrapper refuses to run at 2 GiB but
does not delete evidence. It records last-attempt and last-success timestamps in
`source_refresh_operational_status`; Prometheus alerts on a failed attempt or no
completed refresh for 36 hours. The timer runs daily at 03:15 America/Chicago
with up to 30 minutes of jitter. Patrick Fanella is the named responder.

Rollback is code-first: stop invoking the persist/apply commands and revert the
application code. The additive tables can remain without affecting older code.
Dropping them is optional and should happen only after their evidence has been
archived; no existing application columns or rows need reversal.

## Remaining implementation sequence

1. Ingest verified Chicago service assertions with source, review state, timezone,
   confirmation date and expiry. Cover unknown, contradictory and expired evidence,
   overnight hours, closures and eligibility rules. Demonstrate useful coverage
   before claiming hours/eligibility filtering is qualified.
2. Qualify real OAuth, PDS, mail and push provider journeys separately with
   disposable identities. Travel is active through the pinned OTP 2.10.0
   runtime: Chicago walk, CTA bus and rail, wheelchair, arrive-by,
   outside-graph, client-disconnect and eight-request concurrency checks passed.
   The signed API returned real Access Living and Chicago Tool Library
   itineraries, and its initial 15-minute post-activation window retained
   API/router availability with zero route errors.

Verification: the source-refresh unit suite owns classification, input
preservation and bounded retries; the PostgreSQL suite owns live-state joins,
concurrency, correction conflicts, reviewer decisions, supersession, transaction
cleanup and persisted-row preservation. The browser journey owns evidence
inspection and the reviewer commands. Run `npm run check`,
`npm run test:integration`, and the source-refresh reviewer browser scenario.
The activated production server timer has completed a successful live publisher retrieval,
replay-safe persistence and operational heartbeat. These checks still do not
establish Chicago structured service coverage or unrelated live-provider
qualification.


## Registered source jobs

`source-registry.ts` is the reviewed runtime allowlist, separate from the
[publisher inventory](./data/source-onboarding.md). CPL and HRSA (`hrsa-national`)
have qualified runtime adapters. The other 128 inventory identities are not
enabled by their presence in the catalog. Each definition records adapter version,
owner, cadence, geography, complete-feed bounds and bounded retry policy.
Adapter/version metadata is attached to persisted run evidence; retained raw
publisher artifacts remain unchanged. Old manifests remain readable.

```sh
npm run resources:refresh:run -w @patchwork/api -- --list
npm run resources:refresh:run -w @patchwork/api -- --source=cpl --output=/absolute/evidence --mode=preview
npm run resources:refresh:run -w @patchwork/api -- --source=cpl --output=/absolute/evidence --mode=persist
npm run resources:refresh:run -w @patchwork/api -- --source=hrsa-national --output=/absolute/evidence --mode=preview
```

Preview retains validated evidence and computes database comparisons but writes
neither candidate state nor operational success. Persist writes review
candidates, never listing changes. The original `resources:refresh:cpl-run`
command remains compatible and uses the same job lock and heartbeat path.

Set `PATCHWORK_SOURCE_REFRESH_PAUSED=cpl` in the executing API container's
environment to pause the job without fetching or writing a success heartbeat.
Unknown pause IDs fail rather than silently ignore a typo. This is an operator
kill switch, not permission to enable arbitrary publishers. The existing
systemd cadence remains authoritative; registering a source does not install a
schedule. New sources require an explicit adapter, reviewed access contract,
source-specific validation, schedule and monitoring qualification.

Jobs lock `source-refresh:<source-id>` independently. A concurrent skip leaves
the active job's outcome untouched. Only transient fetch failures are retried,
up to the registered three-attempt ceiling; preview/persistence/validation
failures are not network retries. Failure preserves the last success timestamp.
Out-of-order heartbeat writes cannot replace newer status. Disabled and preview
runs deliberately do not renew freshness, so a sustained pause remains visible
through existing staleness monitoring. Locks are released on failure, and an
unlock failure destroys the connection rather than returning a held session
lock to the pool.

The shared runner does not supply pagination or geography validation for a new
publisher: those remain adapter contracts. CPL continues to enforce its full
feed, baseline identifier retention, schema, geography and exact-byte bounds.
Storage limits and the non-JSON/large-publisher manifest evolution remain
separate work in issues #27 and #28. No new source schedule is activated by this
change.

### HRSA health centers

`hrsa-run.ts` collects HRSA's health-center service delivery sites from the
ArcGIS layer in `hrsa-adapter.ts`: a count, the full object-ID list, pages of 500
features, then the IDs and count again, which must match. Every response is
retained before parsing under `blobs/` and `arcgis-captures/`, and the run's
manifest under `arcgis-runs/<sha256>.json`; that hash is the run's `rawSha256`
and the catalog's source hash. `npm run resources:refresh:hrsa-preview -- <root>
--replay <sha256>` replays a retained run offline.

The catalog is the one `scripts/build-national-resources.py` builds, and the
imported `hrsa-national` listings came from that builder: the same exclusions
(inactive or mobile sites, restricted settings, coarse coordinates, PO boxes and
unsupported ZIPs), the same website handling, and a site at the same location as
a Chicago-metro listing or an earlier HRSA site (lower `OBJECTID`) is left out.
The source date is the retrieval day. The registry bounds the catalog at 9,000
to 14,000 sites (10,981 on 2026-12-06) and the collection at 32 MiB (9.9 MB on
2026-12-06); outside them the run fails and the source is quarantined.

A persisted run saves the review queue and renews unchanged listings, like CPL.
Changed sites (most often coordinates moved by 1 m or more, or a new street
address), new sites and sites missing from the feed become review candidates;
on 2026-12-06 that was about 1,600, 360 and 380. HRSA states no usage
limitations for this data ([source onboarding](./data/source-onboarding.md)).

`patchwork-hrsa-refresh.timer` runs it weekly, Sunday 05:15 America/Chicago with
up to 30 minutes of jitter, through the same wrapper
(`/usr/local/sbin/patchwork-source-refresh hrsa-national`). Weekly keeps renewed
evidence at least 83 days ahead while keeping the stored previews (about 11,000
rows each) and review candidates to one set a week. `PatchworkSourceRefreshFailed`
covers every source; `PatchworkSourceRefreshStale` fires when HRSA has no
completed run for 8.5 days. Install the units on the production server from `deploy/systemd/`:

```sh
sudo install -m 0755 scripts/run-source-refresh.sh /usr/local/sbin/patchwork-source-refresh
sudo install -m 0644 deploy/systemd/patchwork-hrsa-refresh.{service,timer} /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now patchwork-hrsa-refresh.timer
```

To pause HRSA, set `PATCHWORK_SOURCE_REFRESH_PAUSED=hrsa-national` in the API
container or disable the timer; to roll back, disable the timer and revert the
adapter. Renewed listings keep their new dates, which their audit events record.

### Publisher quarantine and recovery

Migration 0039 adds durable source-specific quarantine incidents. In persist
mode, a typed publisher-contract failure (malformed schema, oversized response,
unexpected response identity, wrong geography or suspicious record loss) records
a failure and quarantines that source. Later scheduled runs return
`skipped-quarantined` before fetching and do not renew attempt/success timestamps.
Other sources can run. Transient network/429/5xx failures retain bounded retries;
storage and persistence failures do not masquerade as publisher schema failures.

Inspect an incident:

```sh
npm run resources:refresh:quarantine -w @patchwork/api -- --source=cpl
```

After investigating/fixing the source contract, use the registered runner's
`--mode=preview` with a separate retained evidence directory. Preview is allowed
while quarantined and never clears an incident or writes a success heartbeat.
Review the complete-feed result before explicitly clearing the exact incident:

```sh
npm run resources:refresh:quarantine -w @patchwork/api -- \
  --source=cpl --quarantine=<incident-uuid> \
  --reason='Reviewed complete publisher preview and corrected source contract.'
```

Clearance takes the same source lock as the runner and fails during an active
job or when the incident ID is stale. A later incident cannot be cleared using
an older ID. History and the operator-supplied review reason remain in the
database. Clearance does not run a job, renew evidence or change public data.
Database access controls who can run this administrative CLI; there is no public
resume endpoint. The CLI does not independently attest that a human reviewed
the preview, so that remains the responder's responsibility.

`patchwork_source_refresh_quarantined` exposes the active state; the repository's
`PatchworkSourceRefreshQuarantined` rule targets each affected source using the
existing staging scrape labels and on-call owner. Deploy/reload and verify the
rule through the ordinary monitoring rollout; adding the file is not live alert
qualification. Apply migrations before the new application code. For application
rollback, pause the source timer first: older runners do not know about the new
quarantine table. Keep incident history and evidence intact.
