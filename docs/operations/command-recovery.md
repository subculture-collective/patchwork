# Recover commands and scheduled work

Reviewed source for Waves 1 and 2 is
[24bf8956](https://github.com/subculture-collective/patchwork/commit/24bf8956a7c5c8c6fdab74d767b2e856a4c1498d).
Use the [command inventory](../architecture/command-ownership.md) to identify
the route before retrying. Keep the actor, key and payload unchanged. If a
provider may have accepted a write, inspect its record before sending again.

## Reproduce the checks

From the repository root with dependencies installed and Docker available, run
`npm run test:unit` for runtime and checkpoint tests, then
`TZ=UTC npm run test:integration` for the disposable PostgreSQL suites.
Check the report for skipped cases. The [account register](../account-data-ownership.md)
tracks export and deletion coverage.

## Failure and recovery by owner

| Owner and authority | Failure exercise | Recovery |
| --- | --- | --- |
| API and PostgreSQL for pickup, offers, scheduling, groups, chat and private lifecycle | Force receipt completion to fail, then replay with a single connection. Check the domain row, audit and inbox counts in the corresponding PostgreSQL suites. | Drain the writer. Restore a compatible API and replay the original command. Keep completed receipts so retries return the recorded response. |
| Author’s PDS for public records, API for attempt and receipt state | In the lifecycle and authoring receipt suites, complete an older attempt after a newer write. | Read the record and compare its CID with the latest checkpoint. Reconcile from current private status. Never restore an old CID over a newer confirmation. |
| Indexer for derived projections and saved Jetstream position | In indexer runtime and checkpoint tests, fail a projection or quarantine write, then restart. | Resume from the saved cursor. Verify the failed batch applies and freshness resumes before trusting discovery. Advancing to the observed cursor can lose events. |
| Notification module for destinations, attempts, export and deactivation | In the durable notification and account privacy suites, revoke a destination, expire a lease or interrupt cleanup. | Stop old workers before changing destination versions. Keep unversioned attempts suppressed. Recheck consent and use the original provider idempotency key if delivery is uncertain. |
| Moderation worker for case history and appeals | Run the report triage suite with duplicate evidence and a concurrent reviewer decision. | Keep migration 006 and stable report IDs. Drain incompatible writers. Check the audit trail and active appeal before a reviewer reopens a flagged case. |

## API job inventory

The scheduler in `services/api/src/index.ts` registers jobs according to the
enabled services. Use the API lifecycle and graceful shutdown tests to check
registration and draining. Before reverting a role split, stop both processes,
wait for exit and start one combined API. Follow the
[rollback policy](rollback-policy.md) for image changes. Keep the current
schema and verify compatibility before starting an older writer.

| Scheduler name | State and owner | Check after restart |
| --- | --- | --- |
| retention | API retention service and payment lifecycle | Check eligibility cutoffs and retained rows before resuming deletion. |
| organization | Organization reconfirmation | Inspect due dates and duplicate notices. |
| verification | Verification case expiry | Check expired decisions and visibility. |
| coordination | Offer expiry and scheduling | Check remaining capacity and participant history. |
| group | Group service | Check expired invitations and membership access. |
| chat | Chat service | Check expired conversations and read access. |
| location | In-memory signaling service | Sessions belong to the HTTP process. Start fresh consent after restart. A separate jobs process cannot clear another process’s memory. |
| attachment | Attachment service and private object store | Reconcile scans, metadata, pending deletes and orphaned objects before serving bytes. |
| payment | Payment webhook processor | Match provider event IDs against local processing state before replay. |
| notification | Saved discovery, delivery, retention and resource corrections | Check digest counts, eligible destinations, lease ownership and cleanup. |

For release evidence use the [acceptance checklist](../current-acceptance.md#recovery-acceptance).

## Local integration evidence

A temporary merge of main `3b7fe0e9`, publication `6e487cc3` (including
`6bce165a`) and connection reads `14d0d769` passed 1,320 unit tests in 166
files and 319 PostgreSQL tests in 57 files without skips. Both commands
above used UTC and appended `-- --maxWorkers=2 --testTimeout=60000 --hookTimeout=60000`.
This covered simulated PDS recovery, owner readback and blocked chats.
Pickup closure changes from #382 were outside this run.

For the jobs role on this revision apply API migration 0055 first. Follow
[Job freshness](incident-response.md#job-freshness) to compare the last
successful sweep with pending work. HTTP readiness alone cannot establish
that a worker is processing the queue.

A second temporary merge combined main `3b7fe0e9`, connection reads
`14d0d769`, pickup closure `6ec0bb00` and capacity admission `16fb4b73`.
All 34 PostgreSQL tests passed without skips. Reproduce with
`TZ=UTC npm run test:integration -- coordination-service.postgres durable-chat-service.postgres lifecycle-transition-handler.postgres lifecycle-service.postgres --testTimeout=60000 --hookTimeout=60000`.
This run exercised closure replay and revoked chat reads in the same build.
Human privacy review remains separate.

## Cross-branch review

The combined review used main `3b7fe0e9` plus pickup `16fb4b73`, chat
`14d0d769`, scheduler drill `f6d20bf2`, payments `61ef3f1d`, executor
`8829432d`, publication `85bd4971`, iOS `2030e3c9` and Android `085a499a`.
The local merge resolved overlapping executor and API changes by keeping
the guarded client for local writes and committing the intent before remote
aid creation. Both changes reached main by `5f76db07`. Only POST /at/aid-posts may use the two-phase remote executor.

- Local tree `00ff9823` passed workspace typechecking and 338 PostgreSQL
  tests in 57 files. The renewal retry passed with the UTC disposable database.
- After the client forwarding assertions from `c6c5f6b3`, local tree
  `77d98006` passed 1,321 unit tests in 166 files. Both suites ran without
  skips using the flags above. The traceability check covered 40 criteria
  across eight stories. The location check covered 90 surfaces and HTTP logging.
- The executor inventory uses a probe write per local route. Domain tests
  inject receipt failures on representative paths. They do not cover every
  handler with a real payload.
- The [overlap drill](job-recovery-drill.md) uses two scheduler instances,
  a synthetic provider and forced lease expiry. It establishes one recorded
  delivery and independent observation of recovery. Process death, real
  provider deduplication and alert delivery still need release evidence.
- For checkout, apply migration 0056 before the new writer. The support
  service tests simulate a lost Stripe response. Reuse the same key and
  parameters within the 23-hour window. Stop retries and reconcile with
  the provider when the window expires or the original parameters are
  unknown. Keep the pinned request on rollback and disable incompatible
  checkout writers until reconciliation finishes.

These local revisions identify test inputs only. Repeat the checks on the
integrated GitHub revision before using results for release review.


## Post-merge verification

Main `5f76db07` includes the guarded executor, checkout recovery, connection
authorization and recoverable PDS creation. The local integration build
added publication `571adcff`, iOS `25cc2b28` and Android `daea3e95`.
Workspace typechecking passed. The UTC commands above passed 1,321 unit
tests and 338 PostgreSQL tests with no skips, including rejection of remote
execution for a local block command and aid-post updates. The source checks
covered 40 acceptance criteria and 90 durable surfaces plus HTTP logging.

For a release, compare the final main revision to the Gitea deployment
manifest and all four running images. Check the credentialed browser jobs
and the readiness response before reporting deployment.
