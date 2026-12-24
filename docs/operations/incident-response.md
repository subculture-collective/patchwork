# Incident Response Runbook

Tracks: [incident qualification #18](https://github.com/subculture-collective/patchwork/issues/168) and [current acceptance](../current-acceptance.md).

---

## 1. Severity Classification

Severity levels align with the [Alerting Policy](alerting-policy.md) and
the escalation ladder in the [RACI Matrix](raci.md).

| Priority | Severity | Description | Examples | Response Time |
|----------|----------|-------------|----------|---------------|
| **P1** | Critical | Complete outage or data-loss risk affecting all users | `service_down`, `error_rate_high`, `checkpoint_stale` | 5 minutes |
| **P2** | Warning | Major feature degraded; workaround may exist | `latency_p95_high`, `queue_depth_high`, `disk_usage_high` | 15 minutes |
| **P3** | Info | Minor degradation with limited user impact | Elevated latency below threshold, intermittent UI errors | Daily review |
| **P4** | Low | Cosmetic or non-urgent issue | Log warnings, UI alignment bugs | Next sprint |

---

## 2. Incident Commander Role and Responsibilities

### 2.1 Who Is the IC?

The Incident Commander is activated for any **P1** or **P2** incident. By
default, the on-call Infrastructure engineer assumes the IC role. For the
current home-staging environment, Patrick Fanella is the named primary on-call,
escalation owner, and default IC. Any senior engineer may assume the role if:

- The INFRA on-call is unavailable
- The incident is primarily a trust-safety or product concern
- A handoff is needed due to fatigue or timezone

### 2.2 IC Responsibilities

1. **Own the incident** -- single point of coordination and decision-making.
2. **Establish communication** -- open a dedicated incident channel (e.g.,
   `#incident-YYYYMMDD-<slug>`) and post the initial status message.
3. **Assign roles** -- delegate investigation, mitigation, and communication.
4. **Authorize mitigation** -- approve rollbacks, feature flags, traffic shifts.
5. **Provide status updates** -- at minimum every 15 minutes for P1, every
   30 minutes for P2.
6. **Declare resolution** -- confirm the incident is resolved or downgraded.
7. **Schedule post-incident review** -- within 48 hours for P1, 1 week for P2.

### 2.3 IC Handoff

1. Announce handoff intent in the incident channel.
2. Provide a written summary: current status, actions taken, open threads,
   pending decisions.
3. Incoming IC acknowledges and confirms context.
4. Announce: "IC is now @incoming-engineer as of HH:MM UTC."
5. Outgoing IC remains available for 30 minutes after handoff.

---

## 3. Communication Templates

### 3.1 Internal -- Incident Channel Opening

```
[P<N> INCIDENT] <title>
Detected: YYYY-MM-DD HH:MM UTC
IC: @<name>
Status: Investigating

Summary:
<1-2 sentence description of symptoms>

Impact:
<Which users/features are affected>

Current actions:
- <what is being done>

Next update: HH:MM UTC
```

### 3.2 Internal -- Status Update

```
[UPDATE] <title> (P<N>)
Time: YYYY-MM-DD HH:MM UTC
IC: @<name>
Status: Investigating | Mitigating | Monitoring | Resolved

Changes since last update:
- <actions taken and findings>

Current hypothesis:
<what we think is happening>

Next steps:
- <planned actions>

Next update: HH:MM UTC
```

### 3.3 External -- Status Page (Initial)

```
Investigating: <user-facing feature> is experiencing <degraded performance | errors | downtime>

We are aware of an issue affecting <feature>. Our team is actively
investigating. We will provide updates as we learn more.

Posted: YYYY-MM-DD HH:MM UTC
```

### 3.4 External -- Status Page (Resolved)

```
Resolved: <user-facing feature> issue has been resolved

The issue affecting <feature> has been resolved as of HH:MM UTC.
<Brief description of what happened and what was done>.
We apologize for the inconvenience.

Posted: YYYY-MM-DD HH:MM UTC
```

---

## 4. Response Procedures by Alert Type

Each procedure references the executable Prometheus rules defined in
[alerting-policy.md](alerting-policy.md). Services emit source metrics and
redacted structured operational events; Prometheus and the external alert
receiver evaluate and deliver alerts.

### API error rate

Confirm the failing route from SLI counters and logs, verify PostgreSQL and PDS
health, then roll back the immutable four-image manifest if the regression
started with the current release. Never enable fixture fallback as mitigation.

### Indexer disconnect or lag

Check `patchwork_event_source_connected`, event-source lag, checkpoint health,
and PostgreSQL readiness. Escalate if the source remains disconnected for ten
minutes.

On staging, `patchwork-live-data.timer` runs `scripts/check-live-data.sh` every
two minutes. It fails when the API's `/health/ready` has not answered 200 for
about two minutes, and the host's job alert reports the failed unit.
`journalctl -u patchwork-live-data.service` shows the last answer. "Projection
lag exceeds 300 seconds" means the indexer has stopped receiving Jetstream
events or is catching up.

The indexer saves its position as the time of the last event it applied
(`jetstream-v2-time-us` in `indexer_checkpoints`, Unix microseconds). After a
restart, a reboot or a dropped connection it resumes 60 seconds before that
time, and ten minutes of missed events take a few seconds. It does not resume by
event number: Jetstream numbers events separately on each server behind the same
address, and on 2026-12-23 a restart that reached another server replayed a week
of events and kept the API down for more than two hours.

The live stream reaches back 36 hours. When the saved position is more than 35
hours old, the indexer logs `saved position is too old`, exits, and rebuilds
from the archive when the container restarts. That reads only Patchwork's
records and resumes six hours back, so allow about ten minutes.

Catching up runs at about 50 times real time. Jetstream closes a client that is
behind, so expect `stream stopped unexpectedly` with `CloseError` every 20
seconds or so until it is current. Each reconnect must show a later time than
the one before.

The indexer drops a connection that delivers no event for 120 seconds. Its log
shows `received no event for N s`, `socket disconnected` and `reconnecting in N
ms from <time>`. `patchwork_event_source_last_event_received_timestamp_seconds`
on the indexer's `/metrics` (port 4100 inside the container) gives the time of
the last event. If the lag keeps growing with no reconnect in the log, the event
handler itself is stuck: restart the indexer (on staging, `docker restart
patchwork-staging-spool`). Restarting is always safe; events that arrive twice
are ignored.

### Moderation queue age

Inspect the oldest durable queued case, lease owner and expiry, retry time, and
last failure code. Recover expired leases or repair the failing dependency;
never delete cases merely to clear the gauge. For an urgent-notification alert,
confirm that a configured moderator role and channel exist, restore the
notification sweep, and verify the durable event is consumed exactly once.
Never copy the subject submission, contact data, exact location, or private
attachment into incident notes.

### Maintenance mode

Confirm an incident commander owns the declared reason and that public reads
and `/status` remain healthy while every new-submission and exact-location
write returns the stable maintenance response. Do not resume to clear the
alert. A moderator with `maintenance_mode:manage` may resume only after the
declared privacy, authorization, abuse, integrity, backlog, monitoring, or
backup condition is verified healthy; the resume must appear in the durable
audit log. An environment override must be cleared through the deployment
configuration before an in-product resume is possible.

### Database unavailable

Stop writes, determine whether the failure is transient or data-loss related,
and choose restart, immutable rollback, or empty-database restore. Follow the
disaster-recovery runbook for restoration and require new OAuth login afterward.

### Retention enforcement

Check the API retention completion/failure event and the last-attempt and
last-success metrics. A failed pass rolls back its entire transaction and must
be retried only after checking database availability and migration 0012. Never
manually broaden a deletion predicate to clear the alert. A stale pass beyond
two hours is treated as a scheduler or API-liveness fault.

### Private attachment deletion

Check `patchwork_attachment_deletion_failures_pending`, the redacted
`attachment_pipeline_sweep_completed` event, MinIO health, and the durable
`attachment_deletion_jobs` rows. Do not remove failed jobs or attachment
metadata to clear the alert. Restore object-store connectivity, allow the
bounded exponential retry to run, and verify that the original and derivative
keys are absent before resolving the incident. If the entire sweep failed,
check PostgreSQL, ClamAV, and MinIO readiness without copying object keys,
filenames, upload tokens, signed URLs, or attachment bodies into logs or
incident notes.

### Notification delivery

In-app intents remain durable while email or push delivery is unavailable.
Check the pending, retry, dead-letter, oldest-pending, and sweep-failure
metrics plus bounded error codes. Restore the configured provider or scheduler
and allow stable provider-idempotency keys to retry; do not recreate intents
or edit attempt counts manually. Invalid push subscriptions and bounced email
endpoints are disabled automatically. Never put email addresses, push
endpoints, subscription keys, notification bodies, exact locations, private
evidence, moderation notes, or provider credentials in incident notes.
Provider feedback uses its dedicated bearer-token boundary.

The setup-failures metric counts phone messages that failed in the last hour
because Google or Apple refused our credentials or settings. Look up the
`last_error_code` in the list for [FCM](../notification-delivery.md#fcm-answers) or
[APNs](../notification-delivery.md#apns-answers).
No phone is removed for these errors.

### Payment webhooks

Stripe deliveries are recorded by event ID only, then applied by a sweep that
re-fetches each event from Stripe. A dead letter means the fetched event was
missing (Stripe keeps events for 30 days), disagreed with the signed delivery,
or exhausted its retries. Check the pending, retrying, dead-letter,
oldest-pending, sweep-failure and signature-failure metrics and the bounded
`last_error_code`. `STRIPE_UNAUTHORIZED` means the API key was rotated or lacks
scope; fix the key and the queued events retry on their own. A burst of
signature failures usually means a rotated webhook secret; if the secret is
current, treat it as forged traffic. After fixing a cause, requeue specific
dead letters with `PaymentWebhookService.requeue`; do not edit attempt counts
or insert events by hand. Setting `PATCHWORK_PAYMENTS_MODE=off` does not stop
webhook intake. The same sweep pauses monthly gifts to organizations that can
no longer receive them; a sustained pause-failure count means those donors may
still be charged, so restore Stripe access promptly or pause the listed
subscriptions in the organization's Stripe account.

Account deactivation queues a command to end each of the donor's monthly gifts
at the end of the paid period, because the Stripe call cannot run inside the
deactivation transaction. The webhook sweep sends these commands. A stale
command means Stripe is unreachable or not configured; the donor's account is
already deactivated, but Stripe will keep renewing until the command goes
through. A dead-lettered command was rejected by Stripe: check
`last_error_code`, set the subscription to cancel at period end in the Stripe
Dashboard if needed, then return dead letters to the queue with
`PaymentLifecycleService.requeueCommands`. The idempotency key is fixed per
subscription, so a repeated command is safe.

Moderators suspend an organization's donations from the moderator console with
a reason that goes to `payment_audit_events`. New gifts stop at once; the next
sweep pauses its monthly gifts and notifies their donors. Restoring does not
resume paused gifts. Payment records are deleted by the private retention
sweep after seven years, a placeholder until counsel sets the period.

Never put donor emails, card details, Stripe customer IDs or API keys in
incident notes.

### Source refresh

Check `systemctl status patchwork-source-refresh.service` (CPL, daily) or
`patchwork-hrsa-refresh.service` (HRSA, weekly), as the alert's `source` label
says, and the latest journal without rerunning the job first. A failed attempt leaves retained evidence and
review candidates unchanged. Confirm the API container is healthy, the evidence
bind mount is present, and the retained directory remains below 2 GiB. Retry the
oneshot service once after correcting the named failure. Do not delete raw,
manifest, or catalog evidence to clear the capacity guard; expand or archive the
volume with checksums intact. A stale alert uses the latest completed refresh,
so a concurrent skip does not renew source evidence.

Each persisted run also renews evidence for the source's unchanged listings; the journal's
JSON result shows `renewed` and `renewalCounts`. A renewal error, such as
`A listing changed during renewal`, fails the run after its candidates are
persisted. The renewal rolls back as a whole, so retrying the service once is safe.

For `PatchworkSourceRefreshQuarantined`, inspect the active source incident and
follow [publisher quarantine and recovery](../source-refresh.md#publisher-quarantine-and-recovery).
A preview may diagnose the source without clearing quarantine. Resume only after
review, using the exact incident ID and a recorded reason; repeated timer starts
do not clear it. If rolling back to an older runner, pause its timer before the
rollback because older code does not enforce quarantine.

### Source evidence expiry

`PatchworkSourceEvidenceExpiring` fires when at least 100 listed listings in one
source family (`family` label, from `docs/data/source-policies.json`) have source
evidence that expires within 14 days. Evidence lasts 90 days from retrieval. An
expired listing then shows its address with the date it was last checked; a
shelter's address, or one its source no longer confirms, is hidden (see
[source refresh](../source-refresh.md#renewing-source-evidence)). The gauge
`patchwork_public_resource_evidence_expiring_listings` reports every family, so a
smaller family's count is visible in Prometheus even below the threshold.

A scheduled source renews its own unchanged listings; the listings it keeps for
review expire unless someone reviews them. Any other family renews only by hand:
fetch the publisher again, build its catalog, then run a dry run and an applied
run of `resources:evidence:renew` (see [source refresh](../source-refresh.md)).
Never extend `source_expires_at` without fresh publisher evidence. The alert
resolves when the listings renew or expire.

### Travel routing

Check the OTP actuator health endpoint and `patchwork-staging-routing` logs.
Keep `API_ROUTING_SERVICE_URL` unset if the graph is absent, expired, or fails a
known Chicago itinerary. A graph replacement is atomic; restore the most recent
file under `/srv/patchwork-routing/previous` and restart only the routing
container. Do not treat actuator health as itinerary or accessibility proof.
Repeated `/travel/plan` failures should disable the API routing URL until the
router or graph is corrected.

For refresh failures, inspect `systemctl status patchwork-routing-refresh.service`
and its journal. The job qualifies a candidate in a separate OTP container before
publication and restores the complete previous release when post-publication
runtime health fails. Confirm both the actuator and a known itinerary after a
manual restore. Do not delete failed candidate logs or previous graph releases
while investigating the publisher, graph build, or runtime failure.

Every game day records UTC timestamps, commands, alert transition and delivery,
operator decision, recovery observation, and follow-up fixes in the Phase 7
evidence file. Local simulations do not satisfy the staging alert-delivery gate.


### 4.1 `error_rate_high` (P1 Critical)

**Condition**: HTTP 5xx error rate exceeds 5% over a 5-minute window.

**Triage steps**:

1. Check which service is emitting errors:
   ```promql
   rate(patchwork_sli_error_total{project="patchwork"}[5m])
   / rate(patchwork_sli_request_total{project="patchwork"}[5m])
   ```
2. Check application logs for the affected service for stack traces.
3. Check recent deployments -- was a new version rolled out in the last hour?
4. Check downstream dependencies (Postgres, AT Protocol relay).

**Mitigation**:

- If caused by a recent deploy: execute rollback (see rollback procedure in
  deployment docs).
- If caused by a downstream dependency: check dependency health; consider
  enabling circuit breaker or degraded mode.
- If caused by traffic spike: verify rate limiter is active; consider
  temporary traffic shedding.

**Escalation**: If not mitigated within 15 minutes, escalate to all
available engineering leads.

### 4.2 `latency_p95_high` (P2 Warning)

**Condition**: p95 response latency exceeds 2 seconds over a 5-minute window.

**Triage steps**:

1. Check API request duration:
   ```promql
   patchwork_sli_request_duration_seconds{service="api"}
   / patchwork_sli_request_total{service="api"}
   ```
2. Check Postgres query latency and connection pool usage.
3. Check for resource saturation (memory, CPU):
   ```promql
   patchwork_sli_saturation_ratio{service="api"}
   ```
4. Check for N+1 query patterns or missing indexes in recent code changes.

**Mitigation**:

- If caused by slow queries: identify and optimize; add missing indexes.
- If caused by resource exhaustion: scale horizontally or increase limits.
- If caused by a recent deploy: consider rollback.

### 4.3 `queue_depth_high` (P2 Warning)

**Condition**: Moderation queue pending depth exceeds 100 items.

**Triage steps**:

1. Check current queue depth and processing rate:
   ```promql
   moderation_queue_depth{service="moderation-worker"}
   ```
2. Check moderation worker logs for processing errors.
3. Check if the worker is running and healthy:
   ```promql
   patchwork_service_up{service="moderation-worker"}
   ```
4. Check for upstream spikes (spam wave, coordinated abuse).

**Mitigation**:

- If worker is down: restart the service.
- If worker is slow: check for blocking operations or resource constraints.
- If queue is flooded by spam: engage Trust & Safety for bulk action.
- Scale moderation workers if supported by deployment topology.

### 4.4 `checkpoint_stale` (P1 Critical)

**Condition**: Indexer checkpoint has not advanced in more than 5 minutes.

**Triage steps**:

1. Check checkpoint lag:
   ```promql
   patchwork_checkpoint_lag_seconds{service="indexer"}
   ```
2. Check indexer logs for errors in the ingestion pipeline.
3. Verify the AT Protocol firehose relay is reachable.
4. Check Postgres connectivity from the indexer.
5. Check checkpoint store health:
   ```promql
   patchwork_checkpoint_healthy{service="indexer"}
   ```

**Mitigation**:

- Jetstream v2 replay reconnects after errors or an unexpected stream end.
  Retry delays increase from 1 second to a maximum of 30 seconds and reset
  after acknowledged progress. Replay resumes after the last successfully
  acknowledged cursor; failed event handlers do not advance that cursor.
- If the firehose connection dropped: verify relay and database connectivity,
  then check `/ingestion/metrics` for an advancing source cursor and falling
  source lag. If replay remains stuck, restart only the indexer; it resumes
  from the saved checkpoint.
- A connected source or recently saved checkpoint does not prove catch-up.
  Check source lag and `/health/ready`. The API may keep refusing startup
  until projection lag is within its configured freshness limit. Preserve
  that limit and saved cursors while the indexer catches up.
- If Postgres is unreachable: check database health and connectivity.
- If the checkpoint store is corrupted: restore from the last known good
  checkpoint (see disaster recovery runbook).

**Escalation**: If checkpoint does not advance within 10 minutes of
mitigation, escalate to ENG-IDX lead.

### 4.5 `disk_usage_high` (P2 Warning)

**Condition**: Disk usage exceeds 80% on the data volume.

**Triage steps**:

1. Identify which volume is approaching capacity.
2. Check Postgres WAL accumulation and table bloat.
3. Check log rotation -- are old logs being cleaned up?
4. Check for unexpected data growth patterns.

**Mitigation**:

- Run `VACUUM FULL` on bloated tables (schedule during low-traffic window).
- Clean up old WAL files if archiving is current.
- Expand the data volume (cloud provider resize).
- Review and enforce data retention policies.

### 4.6 `service_down` (P1 Critical)

**Condition**: Health check endpoint is failing for a service.

**Triage steps**:

1. Check which service is down:
   ```promql
   patchwork_service_up{project="patchwork"}
   ```
2. Attempt to reach the service health endpoint directly:
   ```bash
   curl -s http://<host>:<port>/health | jq .
   ```
3. Check container/process status.
4. Check system resources (OOM kills, disk full, network).
5. Check recent deployments.

**Mitigation**:

- If the process crashed: restart the service and check logs for the crash
  reason.
- If OOM killed: increase memory limits or investigate memory leaks.
- If network issue: check DNS, load balancer, and firewall rules.
- If caused by a recent deploy: execute rollback.

---

## 5. Post-Incident Review Template

Use this template within 48 hours (P1) or 1 week (P2) of incident resolution.

```markdown
# Post-Incident Review: <incident title>

**Date**: YYYY-MM-DD
**Severity**: P<N>
**Duration**: HH:MM (from detection to resolution)
**IC**: <name>
**Participants**: <list>

## Summary

<2-3 sentence summary of what happened and the user impact.>

## Timeline

| Time (UTC) | Event |
|------------|-------|
| HH:MM | Alert fired / issue reported |
| HH:MM | IC activated, incident channel opened |
| HH:MM | Root cause identified |
| HH:MM | Mitigation applied |
| HH:MM | Service restored |
| HH:MM | Incident resolved, monitoring confirmed |

## Root Cause

<Description of the underlying cause.>

## Impact

- **Users affected**: <number or percentage>
- **Duration of impact**: <time>
- **Data loss**: <none | description>
- **SLO budget consumed**: <percentage of error budget burned>

## What Went Well

- <item>
- <item>

## What Could Be Improved

- <item>
- <item>

## Action Items

| Action | Owner | Due Date | Status |
|--------|-------|----------|--------|
| <description> | <name> | YYYY-MM-DD | Open |
| <description> | <name> | YYYY-MM-DD | Open |

## Lessons Learned

<Key takeaways for the team.>
```

---

## 6. Game Day Scenario Definitions

Game days are controlled exercises that simulate production incidents to
validate runbooks, tooling, and team readiness. See
the incident or exercise record attached to the relevant release for the exercise log template.

### Scenario 1: Service Outage -- API Down

**Objective**: Validate the `service_down` response procedure and IC activation.

**Setup**:
1. In a staging environment, stop the API service container.
2. Ensure monitoring is active and alerting is configured.

**Expected behavior**:
- `service_down` alert fires within 60 seconds.
- On-call engineer is paged within 5 minutes.
- IC is activated and opens an incident channel.
- API is restarted and health check returns 200 within the RTO target (< 1 hour).

**Success criteria**:
- Alert-to-acknowledgment time < 5 minutes.
- Alert-to-resolution time < 15 minutes.
- Communication templates used correctly.
- Post-incident review scheduled.

### Scenario 2: Data Corruption -- Checkpoint Store Failure

**Objective**: Validate the `checkpoint_stale` response and disaster recovery
restore procedure.

**Setup**:
1. In a staging environment, corrupt or remove the indexer checkpoint data
   in Postgres.
2. Allow the indexer to detect the stale checkpoint.

**Expected behavior**:
- `checkpoint_stale` alert fires within 5 minutes.
- Responder identifies the checkpoint store as unhealthy.
- Backup restore procedure is initiated (see [disaster-recovery.md](disaster-recovery.md)).
- Indexer resumes from the restored checkpoint.

**Success criteria**:
- Checkpoint restored from backup within RPO target (< 15 minutes of data loss).
- Full service recovery within RTO target (< 1 hour).
- Restore procedure matches documented steps.

### Scenario 3: Dependency Failure -- Database Unreachable

**Objective**: Validate response to a downstream dependency failure affecting
multiple services.

**Setup**:
1. In a staging environment, block network access to the Postgres instance
   (e.g., firewall rule or stop the Postgres container).
2. Allow all services to detect the failure.

**Expected behavior**:
- Multiple alerts fire: `service_down` (API readiness fails), `checkpoint_stale`
  (indexer cannot write checkpoints), `error_rate_high` (API 5xx spike).
- IC is activated and coordinates cross-service response.
- Services enter degraded mode where supported.
- After restoring Postgres, services recover automatically.

**Success criteria**:
- Grouped alert notifications are sent (noise reduction working).
- IC correctly identifies Postgres as the common root cause.
- All services recover within 5 minutes of Postgres restoration.
- No data loss beyond the RPO target.

---

*Maintain this runbook through the current incident-qualification issue.*

## Job freshness

Apply API migration 0055 before rolling out either role. Scrape HTTP /metrics even when jobs run separately. PostgreSQL holds one summary per task across replicas. Compare patchwork_job_last_attempt_timestamp_seconds with patchwork_job_completion_age_seconds and patchwork_job_duration_seconds. A value of -1 for age or duration means no successful completion. patchwork_job_stale is 1 until success or after two configured intervals without success. A missing notification series can mean no worker has started. Check job logs for job_health_write_failed and compare patchwork_job_failures_total across scrapes. Old rows survive disabling a task.

Check notification delivery active claims, pending, retrying, oldest pending seconds and dead letters. The oldest age includes processing rows even after lease expiry. Payment webhook retries count within pending. These queue gauges come from PostgreSQL. Legacy process counters describe only the scraped process. For index stalls inspect patchwork_event_source_connected and patchwork_event_source_lag_seconds separately. A quiet stream can also age. Check upstream activity before restarting. Job timing never gates HTTP readiness. Existing projection readiness checks still apply.
