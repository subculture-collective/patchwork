# Protected pilot recovery evidence, December 18, 2026 UTC

**Continue protected testing.** Use this record with the
[owner checklist](../pilot-owner-checklist.md). It covers the web release
below, not a subsequent deployment or a public launch decision.

## Release and fallback

GitHub main merged PR 436 as `2201fbcb04753f86e222018065d8da06e564b1da`.
The Gitea mirror accepted that exact source in [CI 24762](https://git.subcult.tv/subculture-collective/patchwork/actions/runs/24762)
and [deployment 24771](https://git.subcult.tv/subculture-collective/patchwork/actions/runs/24771).
All four publication jobs passed scanning, SBOM and provenance generation,
signing and verification. The deployment rechecked main and CI, applied
pinned images, refreshed dedicated sessions and passed the real OAuth/PDS
and release lifecycle browser suites. Running image references and revision
labels matched the checksummed manifest. The previous manifest also passed
its checksum and points to `7f4d85c53d9f12d35b4afb9e929776a052c306bf`.

The database reported 57 API, 17 indexer and 6 moderation migration records.
The operations suite exercised rejected trust, refusal at each migration,
failed API readiness, retained release state and rollback using isolated
fixtures. No live service interruption or failover was induced. A release
tag remains premature pending the pilot decision.
Five maintenance handler tests and three disposable PostgreSQL tests passed,
including authorization, blocked writes, readable status, rollback and
restart persistence. No live maintenance window was opened.

## Recovery

The owner approved a dedicated encrypted development host repository with seven-day
retention and no router replication. The [runbook](../disaster-recovery.md)
describes the ten-minute schedule and the separate six-hour local tier.
The first stream attempt produced an empty snapshot. Validation now runs
before writing. Use only snapshots passing the bundle and restore checks.

The unattended production server backup began at 04:58 UTC and the development host completed its
independent pull at 05:00:03. A second drill using this scheduled copy
verified 486 files and completed in 19 seconds. The original dump was
139 seconds old when the restore began. Both drills left zero sessions.

The initial independent drill verified 486 files, including source evidence and
both release records. End-to-end duration was 12 seconds. The dump was 99
seconds old when database restoration started, measured from its original
file timestamp. These are drill measurements, not a worst-case data-loss
guarantee or a full-service recovery time. Restored session counts were zero.
Checks covered one projection, 29,005 directory listings and valid indexes.
There were no active workflows or attachments to exercise. A synthetic
test rejects modified attachment bytes. Compatible object-store recovery,
live access control, deletion reconciliation and a complete host-loss
exercise remain open. The infrastructure owner should repeat this quarterly
and after material changes with privacy review.

## Alert route

Synthetic failures for source refresh, routing refresh and the rapid
database backup were fed through the host checker without stopping services.
Kuma recorded a failure at 04:50:49 UTC and a healthy reading at 04:50:50.
The notification server retained both events and the operator confirmed
receiving both in the working session. No precise human response latency
was measured. Escalation to a second person and a coordinated maintenance
window remain open.

## Follow-up on release c0edb1b9

All four application containers were healthy and matched the current
manifest. Both manifest checksums passed. The fallback was 2201fbc.
The independent restore verified 486 files, left zero sessions and took
97 seconds end to end. The recovery point was 758 seconds old at database
restore. That leaves 142 seconds of margin against the 15-minute target
in this sample. A missed backup cycle could exceed the target.

The consenting recipient confirmed inbox delivery of both a direct Brevo
test and an application notification. The scheduler sent the latter once
at 06:14:14 UTC. Brevo recorded delivery and Patchwork recorded the webhook
at 06:14:20. Disabling the temporary email endpoint left zero eligible
targets. A second intent evaluated inside a rolled-back transaction produced
zero attempts. The temporary recipient and notification were removed.

The temporary address was provisioned as verified. The signed-in email
confirmation journey, support reply and recovery handoff still need a
consenting tester. HTTP tests simulate blocked and unsubscribe events.
No real provider suppression was triggered.

The browser push signing keys matched. The provider contact now uses the
published support mailbox. After the API restart, public health returned
200 and all ten scheduled jobs had completed within three scheduled
intervals. No browser was enrolled. Test push receipt, withdrawal and
suppression on a consenting browser before accepting #165.

Live general-fund tiers matched the approved amounts. The eligible
organization list was empty. Wait for an approved, consenting organization
to complete onboarding before advertising organization gifts.

## Publisher review

Of 2,941 pending publisher candidates, 2,103 were review items, 432 new
listings, 398 missing-source items and eight contact automation candidates.
Missing-source items had no current evidence payload. Verify removal against
prior evidence and publisher availability before deciding. No candidate was
approved or applied in this exercise.
