# Patchwork web launch review, December 17, 2026

**Recommendation: keep mutual aid in protected testing.** The giving page
accepts real payments. Do not use a real card for test scenarios. Do not
recruit people with real requests while the policy and staffing decisions
below remain open. The owner decision belongs in [#172](https://github.com/subculture-collective/patchwork/issues/172).

## What was checked

- All four deployed application containers reported revision `7f4d85c5`.
  Gitea CI run 24722 and deployment 24728 succeeded. The deployment log
  recorded both the real OAuth/PDS journey and the two-account lifecycle
  journey passing. This covers posting, discovery, reporting, blocking,
  closure and deletion, coordination, groups and chat. Verification and
  notification reads do not demonstrate outbound delivery.
- All ten sitemap URLs returned HTTP 200 with canonical and social metadata.
  The site labels itself pre-alpha. Public indexing can bring people to
  these pages before recruitment. Keep the testing notice visible.
- The directory held 29,005 listings. This count does not establish local
  coverage or current eligibility. Source, health-resource and routing
  refresh services last reported success. All ten scheduled jobs reported
  fresh results. The three moderation or administrator role grants do not
  establish three independent people or staffed shifts.
- Both current and previous release manifest checksums passed. The latest
  local backup at inspection passed its checksum and restored with
  exit-on-error into a network-isolated PostgreSQL 16 container on temporary
  memory storage. The restored database had 114 public tables, zero invalid
  indexes, one payment recipient and three price bindings. The temporary
  container was removed. No live rollback or independent-site restore ran.
  The live timer runs every six hours and PostgreSQL archive mode is off.
  The current setup cannot demonstrate the [recovery target](../disaster-recovery.md)
  of less than 15 minutes of lost data. Include private objects and operational
  records in a host-loss exercise before accepting recovery.
- The payment monitor reported healthy. The operator confirmed receipt of
  both the simulated failure and recovery. No gift or payout was simulated
  in live mode. Organization giving still requires a connected recipient.
- The support contact, live charge warning and draft policy changes in
  this review are subsequent to the deployed revision above. Recheck them
  after promotion in English and Spanish.

## Remaining decisions and drills

| Owner | Evidence to retain before the exit decision |
| --- | --- |
| Product and consenting tester | [#164](https://github.com/subculture-collective/patchwork/issues/164) Run a physical-device trip, denial, cancellation and retry. Keep coordinates private. |
| Engineering and recipient | [#165](https://github.com/subculture-collective/patchwork/issues/165) With a consenting test account, verify mail and push receipt, withdrawal and suppression. Check the support inbox and recovery handoff. |
| Independent reviewers | [#166](https://github.com/subculture-collective/patchwork/issues/166) Decide the publisher review queue. Sample actual pilot-area listings for hours, eligibility, contact and accessibility. Obtain consent from an organization before onboarding it. |
| Infrastructure and privacy | [#167](https://github.com/subculture-collective/patchwork/issues/167) Approve the independent destination and retention policy. Restore from that copy and verify recovery objectives and deletion safeguards. |
| Incident lead and backup | [#168](https://github.com/subculture-collective/patchwork/issues/168) Name a distinct secondary responder. Exercise escalation, acknowledgment and recovery using the [game day](../protected-pilot-game-day.md). Assign moderation shifts and an appeals reviewer. |
| Policy and independent reviewers | [#169](https://github.com/subculture-collective/patchwork/issues/169) Complete the [review register](../reviews/protected-pilot-review-register.md). Resolve jurisdiction, dates, contact routes, refunds, processor retention and language review. Publish the approved policies in both languages. |
| Release owner | [#171](https://github.com/subculture-collective/patchwork/issues/171) Bind the final signed release to CI and the fallback release. Exercise rollback in isolation. Confirm pilot limits against the accepted capacity budget. |

## First shift

1. Check service health, queue age, failed deliveries and the moderation
   queue. Confirm the primary and secondary are reachable before opening.
2. Route urgent safety concerns according to the [moderation SOP](../moderation-sops.md).
   Never request card details, private messages or exact locations by email.
   Preserve active appeals and require reviewer action to reopen a resolved case.
3. If a payment is disputed or appears missing, check the processor state
   and [payment queue](../incident-response.md#payment-webhooks) before
   asking anyone to retry. Use the [giving checklist](../giving-readiness.md).
4. Pause recruitment for lost moderation coverage, private-data exposure,
   broken authorization or unreconciled payments. Record the incident owner,
   affected scope and recovery evidence before resuming.
