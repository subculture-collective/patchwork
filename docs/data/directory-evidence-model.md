# Directory identities and field evidence

Issue #24 introduces a shared contract in
`packages/shared/src/resource-directory.ts`. Additive migration 0038 and
`resource-directory-store.ts` retain its entities, relationships and assertions.
Discovery reads and public AT records still use the existing profile path. Switching those consumers to this model requires separate
review and qualification; storing evidence alone does not publish it.

An organization is a publisher-described entity, not a verified ownership claim.
A place describes a site. A service describes an offering independently of the
building. Service-location relationships allow several offerings at one site and
one offering at several sites. Organization membership is explicit; matching
names never establishes shared ownership. The graph is bounded per import batch,
not intended to hold the entire national catalog in one document.

Each assertion names its exact subject, field, source, observation time, original
confirmation and expiry, review state, conflict state, and raw-byte hash when one
exists. `directoryAssertionsFor` only returns current assertions for that exact
subject. Building hours are not service hours, and service hours do not silently
inherit into a site-specific delivery. Multiple matching assertions are returned
as alternatives; a caller must resolve conflicts through review, not select the
newest source. An explicitly open conflict is never qualifying evidence.

Observed time records seeing the source. It does not renew confirmation or expiry.
Pending, rejected, expired, future-confirmed, and openly conflicting assertions
cannot qualify filters. Existing eligibility evaluation continues to enforce the
per-rule evidence inside an eligibility assertion as well; the new graph is not
an eligibility engine or an HSDS conformance claim.

Remote-only services need no site and cannot have a physical service-location
relationship. Confidential places have no public listing reference. This contract
contains no address or coordinate fields; existing public-address approval remains
the authority for coordinates. It contains no personal travel origin or private
coordination data, and it adds no public AT record family.

`directoryFromLegacyProfile` is a deterministic, non-mutating compatibility view.
The caller supplies the original observation time and explicit source identities
for every evidence URL. It preserves the original evidence dates and conflicts,
leaves unavailable raw hashes null, and keeps similarly named organizations and
services scoped to their original resource until a separate reviewed identity
decision links them. Resource-level display hours are never parsed into service
schedules. No database backfill runs merely by importing this helper.

The store writes one graph transaction at a time and checks canonical hashes on
replay/readback. Existing identities are immutable through this intake API:
changed content fails instead of overwriting evidence or extending its dates.
New evidence needs a new assertion identity. Reviewer decisions are stored
separately (see below) and never rewrite an assertion. Changing entity identity
metadata or merging identities needs an explicit future reviewed transition. Typed foreign keys
bind assertions to exactly one organization, place, service or service-location.

## Bounded legacy backfill

Apply the normal API migrations, then preview one page:

```sh
npm run resources:directory:backfill -w @patchwork/api -- --mode=preview --limit=25
```

Use `--mode=persist` to retain that page and `--after-uri=<nextAfterUri>` to advance.
The maximum page is 100 profiles. Each profile is atomic; if a later profile fails,
earlier profiles remain committed. Replaying the same page is safe and reports
zero new rows for identical data. A changed profile at an existing identity fails
closed for review. There is no automatic loop, schedule, or production backfill.

Only existing structured profiles are converted. A plain location listing does
not acquire service assertions from its display hours or category. Source IDs
prefixed `legacy-url:` identify the exact previously recorded evidence URL; they
do not authorize publisher fetching or claim runtime-adapter qualification. The
profile's stored update time becomes the legacy observation time, not a new
publisher fetch or confirmation. Original confirmation and expiry stay intact;
missing raw-byte hashes remain null. Equal organization names across resources
remain separate until reviewed matching establishes identity.

## Compatibility and rollback

Migration 0038 creates five independent directory tables and indexes, with no
changes to existing tables, public-address views, ownership claims, or AT schemas.
The legacy profiles, their history and initial publisher snapshots remain the
current application read path. The backfill reads them without mutation. Older
application code can run with the additive tables left in place; rollback the
application and stop the backfill, retaining the new evidence for investigation.
Do not delete the tables or edit the migration ledger as an ordinary rollback.
Any eventual physical removal requires a verified evidence backup and removal
of all consumers first. Ordinary database backups include these tables; an
independent production restore remains the separate #17/#27 qualification gate.

Verification includes many-to-many relationships, absent service hours at an open
building, competing sources, expiry after unchanged observation, confidential
location rejection, remote services, transactional rollback, hash corruption,
typed foreign keys, bounded preview/paging and legacy preservation/replay.

## Reviewer evidence lookup

Signed-in moderators and administrators can inspect one subject with
`POST /admin/source-refresh/directory-evidence`. Send a JSON body with
`subjectType` (organization, place, service or service-location) and
`subjectId`. The endpoint uses the same role check as the publisher queue
and returns a non-cacheable response. It performs no writes.

Each page includes `evaluatedAt`, up to 25 items in assertion ID order and
`nextCursor`. Pass a non-null cursor as `after` with the same subject to
continue. Each item holds the assertion as recorded at intake, the latest
reviewer decision as `review` (or null), and `current`, evaluated at the page
timestamp against the decided review and conflict states. Inspect every page before comparing sources. A
current assertion can have competing alternatives. The endpoint neither
selects a winner nor authorizes publication or an identity merge.

In the moderation queue, expand a service under a publisher candidate and
select **Inspect evidence**. Links come from the current listing profile,
using the same service IDs as the legacy backfill, including remote services.
They do not describe a historical snapshot of the candidate. A listing with
no linked services differs from a service with no stored assertions. Neither
case authorizes inferring service hours from a building schedule.

Load more to retain earlier alternatives alongside the next page. Refreshing
the queue clears loaded evidence. Older APIs omit the service list, so
rolling back hides the lookup without changing stored evidence.

## Reviewer decisions

A moderator or administrator records one decision at a time with
`POST /admin/source-refresh/directory-evidence/decisions`. The body holds
`assertionId`, `decision`, `expectedRevision` and a `reason` of 10 to 2,000
characters. The reviewer comes from the session.

| Decision | Allowed when | Result |
| --- | --- | --- |
| `accept` | Not already reviewed, no open conflict, and the source's own confirmation is current | Reviewed |
| `reject` | Not already rejected | Rejected |
| `flag-conflict` | No open conflict | Conflict open |
| `resolve-conflict` | Conflict open | Conflict resolved |

Each decision changes one state and keeps the other. Acceptance never sets,
renews or extends confirmation and expiry. Evidence without source dates, or
whose dates are not current, cannot be accepted. Resolving a conflict on one
assertion does not decide its alternatives; reject or accept each one.

Decisions are appended to `directory_assertion_reviews` (migration 0057) with a
revision number per assertion. The latest revision overrides the intake review
and conflict states; the assertion row, its hash and its dates never change.
`expectedRevision` is the revision the reviewer last saw, 0 before any decision.
A stale revision returns 409 `DIRECTORY_ASSERTION_CHANGED`, including a retry
after a lost response; reload to see the recorded decision. A refused transition
returns 409 `DIRECTORY_DECISION_NOT_ALLOWED`.

The reviewer must be independent. A member of an organization that claimed a
linked listing gets 403 `INDEPENDENT_REVIEW_REQUIRED`. The check walks from the
subject to its services (for a place, the services delivered there), their
organizations, every service of those organizations, and those services'
locations and places. A listing is linked when any of those identities starts
with its legacy prefix, or a reached place names it as `legacyResourceUri`. The
walk errs toward refusing: a claimant cannot decide on a sibling service of the
same publisher organization or on another site of a service they deliver.

In the moderation queue, each inspected assertion shows its decided states,
the latest decision and its reason, and a **Record a decision** form. The form
offers only decisions the rules above allow and explains when acceptance is
blocked. It sends the revision the reviewer loaded; if another reviewer decided
first, the panel asks for a queue refresh instead of overwriting.

A decision does not publish anything, edit a listing or profile, or merge
identities. Discovery still reads the legacy profiles. A reviewer's account
export lists their own decisions and reasons. Account deactivation clears the
reviewer and reason on that account's decisions and keeps the decision and
resulting states.

Rollback: older application code ignores the review table, so the lookup falls
back to intake states and decisions stop affecting `current`. Keep the table;
the decisions remain for when the release returns.

Older code also does not redact decisions when an account is deactivated, and a
repeat deactivation returns early from its existing receipt. After redeploying,
clear decisions made by accounts deactivated in the meantime:

```sql
UPDATE directory_assertion_reviews SET reviewer_did=NULL, reason=NULL
 WHERE reviewer_did IS NOT NULL
   AND encode(sha256(convert_to(reviewer_did,'UTF8')),'hex') IN (SELECT did_hash FROM account_deactivations);
```
