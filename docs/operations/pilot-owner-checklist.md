# Protected pilot owner checklist

Use this checklist to decide whether Patchwork may leave protected testing.
It does not authorize recruitment, public requests, or policy publication.
Record decisions and redacted evidence on the linked issue. Keep identities,
precise origins, private messages, contact details, credentials, and provider
tokens out of this file and public issue comments.

## Current decision

**NO-GO for a public mutual-aid service.** The service can remain in protected
testing and can accept voluntary general-fund gifts. A controlled pilot needs
all applicable items below to be explicitly accepted in
[#172](https://github.com/subculture-collective/patchwork/issues/172).

The [recovery evidence](evidence/pilot-recovery-2026-12-18.md) supplements the December 17 review.
The December 17 launch review established a coherent deployed release, a
successful local database restore, working payment alert acknowledgment, and
automated accessibility, English, and Spanish checks. Those results are useful
baseline evidence. They do not replace a named reviewer, consenting tester,
partner, or accountable operator.

## Decisions required before inviting real participants

| Decision | Owner must record | Linked gate |
| --- | --- | --- |
| Pilot boundary | Geographic area, participant cap, service hours, emergency boundary, and pause conditions | [#172](https://github.com/subculture-collective/patchwork/issues/172) |
| Operating coverage | Named primary, distinct secondary, incident commander, moderator, appeal reviewer, and how they acknowledge handoff | [#168](https://github.com/subculture-collective/patchwork/issues/168) |
| Publisher review | An independent reviewer for each current candidate, a reasoned decision, or a named follow-up owner. Recount the live queue before work begins. | [#166](https://github.com/subculture-collective/patchwork/issues/166) |
| Legal and data practice | Jurisdiction, effective dates, privacy and security contacts, donation/refund position, policy approval, and records retention decision | [#169](https://github.com/subculture-collective/patchwork/issues/169) |
| Recovery contract | Accepted RPO/RTO, independent backup destination, retention period, object/evidence scope, and restoration authority | [#167](https://github.com/subculture-collective/patchwork/issues/167) |

## Exercises to run with consent

### Device and travel qualification

Use the owner-approved iPhone with Vivaldi and a disposable identity. Obtain
fresh consent before turning on location. Run only in the selected pilot area.

- [ ] Select a resource and request a precise origin.
- [ ] Complete walking, transit, arrive-by, and wheelchair wording checks.
- [ ] Deny location permission, cancel, disconnect, retry, and request an
  outside-coverage route.
- [ ] Confirm the origin is absent from browser URL, storage, application
  logs, screenshots, and retained evidence.
- [ ] Retain a redacted outcome and the deployed revision, not coordinates.

Record the result on [#164](https://github.com/subculture-collective/patchwork/issues/164).

### Notifications and recovery handoff

Use consenting disposable accounts and a test mailbox and browser profile.

- [ ] Complete sign-in and account recovery handoff to the monitored support
  address.
- [x] Verify application email delivery, webhook feedback and suppression
  after disabling the temporary email endpoint. See the [December 18
  follow-up](evidence/pilot-recovery-2026-12-18.md#follow-up-on-release-c0edb1b9).
- [ ] Confirm an email through signed-in settings and verify browser push
  receipt, withdrawal and suppression on a consenting device.
- [ ] Verify provider feedback, retry behavior, and recipient isolation.
- [ ] Retain message identifiers and timestamps privately, with no recipient,
  message content, or credential in public evidence.

Record the result on [#165](https://github.com/subculture-collective/patchwork/issues/165).

### Incident and rollback game day

Use the template in [protected-pilot-game-day.md](protected-pilot-game-day.md).

- [ ] Both named responders independently access monitoring and staging.
- [x] Trigger a safe source, routing, or backup alert and record human
  acknowledgement and resolution times.
- [ ] Test non-acknowledgment escalation to the secondary.
- [ ] Confirm maintenance mode blocks unsafe writes while retaining safe
  reads and status.
- [ ] Rehearse a rollback or recovery against the current immutable release
  manifest, then record revisions and restart health.

Record the result, acknowledged secondary coverage, and recurring drill date
on [#168](https://github.com/subculture-collective/patchwork/issues/168).

### Independent backup recovery

The owner selected a separate encrypted repository on the development host with seven-day
retention and no router replication. See the [recovery runbook](disaster-recovery.md)
for the ten-minute path and limits of the database drill.

- [ ] Copy a database archive, private-object sample, and operational evidence
  to the approved independent destination.
- [ ] Restore into an isolated environment from that copy and verify schema,
  relevant user data, private-object access controls, and operational records.
- [ ] Exercise the deletion and suppression safeguards in the agreed scope.
- [ ] Measure recovery time and accepted data-loss window. Record only
  aggregate results and the release/backup identity.

Record the result on [#167](https://github.com/subculture-collective/patchwork/issues/167).

## Independent review packet

The protected-pilot review register is currently unassigned for security,
privacy/retention, accessibility, Spanish, and legal/policy review. Each
reviewer must be independent of the implementation.

Give reviewers the current release identity, the launch review, the relevant
runbooks, and a private method for sensitive evidence. Ask each to provide:

1. Scope and version reviewed.
2. Findings with severity, reproduction or criterion, owner, due date, and
   residual risk.
3. Clear disposition of every launch-blocking finding.
4. Reviewer name or accountable role, date, and review expiry.

Do not replace this with automated tests. Update the
[review register](reviews/protected-pilot-review-register.md) and
[#169](https://github.com/subculture-collective/patchwork/issues/169) only
after an actual review.

## Final #172 decision record

The accountable owner records one of these decisions after reconciling the
above evidence against the exact deployed release:

| Decision | Meaning |
| --- | --- |
| `NO-GO` | Protected testing continues. List open owners and a review date. |
| `CONDITIONAL GO` | A bounded pilot opens. State area, cap, hours, named coverage, expiry, pause conditions, and every accepted limitation. |
| `GO` | All required gates are accepted and public operating responsibility is established. |

For any decision, record the release revision, CI/deployment evidence,
rollback target, payment and moderation readiness, and where private evidence
is retained. A general-fund payment configuration does not itself approve
fundraising by organizations or real participant recruitment.
