# Moderation Standard Operating Procedures

## Overview

This document describes the standard operating procedures (SOPs) for content
moderation on the Patchwork mutual aid platform. These procedures cover the
full lifecycle from initial triage through escalation and appeal handling.

For verification-specific appeals, see [verification-appeals.md](./verification-appeals.md).

## Moderator Roles

| Role         | Permissions                                           |
| ------------ | ----------------------------------------------------- |
| junior_mod   | View queue, triage (assign priority/category)         |
| senior_mod   | + Apply policy actions (delist, suspend, restore)     |
| lead_mod     | + Escalation review, bulk actions, appeal handling    |
| admin        | + Moderator management, system configuration          |

## 1. Content Triage SOP

### Purpose

Ensure all reported content is reviewed promptly and categorized for
appropriate action.

### New evidence on existing cases

The inbox marks a resolved case **New evidence** when another report arrives.
The Queued filter includes these cases. Read the new reason and the audit
history before acting. To reopen a flagged case, enter an audit reason and
choose **Reopen case**. This queues the case without changing visibility or
the previous appeal outcome. Reports during a pending appeal or an appeal
under review join that review. They do not change its status.

Apply moderation migration 006 before deploying the API and worker. Send a
stable `reportId` with each `POST /moderation/queue/enqueue` request. Reuse
it only for retries on the same subject. The worker returns the original
response while the case exists. Read `/moderation/state` for current status.
Receipts expire with the case, or with its details when its mark is kept
(see [What a mark does](#what-a-mark-does)). Chat identifies a repeat by message, reporter
and reason. Safety reviews use the submission idempotency key. Each escalated
feedback record has its own subject.

The worker serves HTTP, checks submissions synchronously, records urgent
notification events and schedules retention. It logs
`MODERATION_WORKER_CONCURRENCY` but starts no claim, acknowledgement or
failure loop. Reviewers make policy and appeal decisions.

### Two moderators and one case

`POST /moderation/policy/apply` accepts an optional `expectedUpdatedAt`: the
`updatedAt` of the case as the moderator saw it. If the case has changed since,
the worker writes nothing and answers 409 with
`{ "error": { "code": "MODERATION_CASE_CHANGED", ... }, "item": <current case> }`.
A decision or a new report changes `updatedAt`. A worker lease does not. An
unreadable value gets 400 `INVALID_CASE_VERSION`. A request without the field
applies to whatever state the case is in. A repeated request with the same
`Idempotency-Key` returns its first answer.

The web console sends the field with every decision. On 409 it shows the current
case, keeps the typed reason and sends nothing again.

### Procedure

1. **Review queue** -- Open the moderation console at `/moderation`. The queue
   is sorted by most recent update. Use filters to focus on pending items.

2. **Assess content** -- For each queued item:
   - Read the report reason and any attached summary.
   - Review the subject content (aid post, conversation, or directory resource).
   - Check report count and whether the subject has prior moderation history.

3. **Categorize and prioritize** -- Mark items as:
   - **High priority**: 3+ reports, active appeal, suspended content, or
     content involving safety concerns.
   - **Normal priority**: Routine reports requiring standard review.

4. **Apply action** -- Based on assessment (senior_mod or above):
   - `delist` -- Take the content out of lists, the map and alerts. Its direct
     address still opens.
   - `suspend-visibility` -- Hide the content from everyone but its owner.
   - `restore-visibility` -- Remove the mark, so the content shows everywhere
     again.

5. **Document** -- Every action requires a written reason. The audit trail
   records the actor, timestamp, previous state, and new state automatically.

### What a mark does

`delist` and `suspend-visibility` put a mark on one post, resource or volunteer
profile. A report alone hides nothing. The automatic check on a submission also
sets `suspended` when it holds the submission for review.

| | Delisted | Suspended |
| --- | --- | --- |
| Lists, search, map and totals | Missing | Missing |
| Saved-search alerts, matching suggestions, organization pages | Missing | Missing |
| Search-engine list of `/places/` pages | Missing | Missing |
| Direct address | Opens, with a note that a moderator removed it from public lists | Answers as if the address did not exist |
| New offers, arrangements, chats, groups and exact-location sharing | Refused | Refused |
| Arrangements, inbox and chats people already have | Stay | Stay |

- The owner still sees the content in their own list and at its address, and can
  edit, close and delete it. On the website a notice tells them about the mark.
  For a claimed public listing, the owners and admins of the organization that
  claimed it count as owner. Moderators do not: they read the case in the queue.
- Editing the content or publishing it again does not remove the mark.
- The mark lasts until a moderator uses `restore-visibility`, decides an appeal
  with `resolve-appeal-rejected`, or the content or its owner's account is
  deleted.
- Seven days after the decision the hourly cleanup deletes the audit entries and
  the reports. If the mark is still set, it also clears the reasons, the report
  count and the preview, and keeps only the content's address, its type and
  origin, the mark and the date. The case stays in the queue view under
  **Resolved**, where a moderator can still remove the mark.
- A mark on a whole account or on a conversation hides no content. It only stops
  new offers, arrangements, chats, groups and exact-location sharing, and now
  lasts until a moderator removes it.

### Timeline Target

| Stage            | Target SLA      |
| ---------------- | --------------- |
| Initial triage   | 4 hours         |
| Action decision  | 24 hours        |
| Documentation    | Immediate       |

## 2. Escalation SOP

### When to Escalate

A moderator should escalate when:

- The content involves potential legal issues or real-world safety threats.
- The report involves a verified organisation or trusted volunteer.
- The moderator is uncertain about the appropriate action.
- The subject has been previously moderated and re-reported.
- A junior moderator encounters content requiring policy action.

### Escalation Path

1. **Level 1 -- Senior moderator review** (junior_mod escalates to senior_mod)
   - Use the escalation function in the console.
   - The item moves to `pending` appeal state and is flagged for senior review.
   - Target resolution: **8 hours**.

2. **Level 2 -- Lead moderator review** (senior_mod escalates to lead_mod)
   - The item moves to `under-review` state.
   - Lead moderator reviews full audit trail and prior context.
   - Target resolution: **24 hours**.

3. **Level 3 -- Platform Governance Board**
   - For unresolved or contested decisions after Level 2.
   - Governed by the escalation process in
     [verification-appeals.md](./verification-appeals.md).
   - Target resolution: **5 business days**.

### SLA Targets

| Escalation Level | Target Resolution |
| ---------------- | ----------------- |
| Level 1          | 8 hours           |
| Level 2          | 24 hours          |
| Level 3          | 5 business days   |

## 3. Appeal Handling SOP

This process follows the same pattern as verification appeals (see
[verification-appeals.md](./verification-appeals.md)) adapted for content
moderation decisions.

### Procedure

1. **Receive appeal** -- When a user disputes a moderation action, the system
   creates an appeal record. The item moves to `pending` appeal state and
   re-enters the queue.

2. **Acknowledge** -- The system sends an immediate acknowledgement to the
   user with the appeal ID. No moderator action required for this step.

3. **Review** -- A lead_mod or admin reviews the appeal:
   - Examine the original moderation action and its reason.
   - Review the full audit timeline for the subject.
   - Assess whether the original decision was consistent with policy.
   - Move the appeal to `under-review` state.

4. **Decision** -- The reviewer either:
   - **Upholds** the original action (`resolve-appeal-upheld`, **Keep the
     decision** in the web console): the moderation action stands and the user
     is notified with the reason.
   - **Reverses** the original action (`resolve-appeal-rejected`, **Reverse the
     decision** in the web console): this also removes the mark, so the content
     shows again without a separate `restore-visibility`, and the user is
     notified.

5. **Notify** -- The user receives a notification with the appeal outcome,
   the reviewer's reasoning, and any next steps.

### Best-effort response targets

These are operating targets, not service levels or guarantees. Patchwork aims
to review reports within two business days when staffing and safety conditions
permit; urgent flags are routed immediately to configured moderator channels.

| Stage              | Best-effort target |
| ------------------ | --------------- |
| Acknowledgement    | Immediate       |
| Initial review     | 3 business days |
| Decision           | 5 business days |

## 4. Emergency Content Removal SOP

### Immediate Action Criteria

Content must be removed immediately (within 1 hour) without standard triage
when it:

- Contains credible threats of violence or self-harm.
- Exposes personally identifiable information (doxxing).
- Contains child safety concerns.
- Involves active fraud targeting vulnerable individuals.

### Procedure

1. **Immediate suspend** -- Any moderator (including junior_mod via
   escalation) applies `suspend-visibility` with reason `[EMERGENCY]`.

2. **Notify lead** -- Escalate to lead_mod or admin immediately via the
   escalation workflow.

3. **Post-action review** -- Within 24 hours, a lead_mod or admin reviews
   the emergency removal:
   - Confirm the action was warranted.
   - Document the full context in the audit trail.
   - If the action was unwarranted, restore visibility and notify the user.

4. **External reporting** -- If required by law or platform policy, file
   reports with relevant authorities or trust and safety partners.

### Timeline Target

| Stage              | Target SLA      |
| ------------------ | --------------- |
| Emergency removal  | 1 hour          |
| Lead notification  | 2 hours         |
| Post-action review | 24 hours        |

## 5. Moderator Rotation and Fatigue Management

### Guidelines

- **Shift length**: Moderators should not review content for more than 4
  consecutive hours without a break.

- **Queue assignment**: The moderation console distributes items across active
  moderators. No single moderator should handle more than 50 items per shift.

- **Content exposure limits**: Moderators reviewing graphic or disturbing
  content should be rotated to lower-severity queues after 2 hours.

- **Wellness check-ins**: Lead moderators conduct weekly check-ins with their
  team to assess workload and mental health impact.

- **Escalation without penalty**: Moderators may escalate any item they feel
  uncomfortable reviewing without negative consequences.

### Rotation Schedule

| Day       | Primary Coverage | Backup Coverage |
| --------- | ---------------- | --------------- |
| Weekdays  | 2 senior_mods    | 1 lead_mod      |
| Weekends  | 1 senior_mod     | 1 lead_mod (on-call) |

## Audit Trail

Every moderation action creates an immutable audit record containing:

- Action type (delist, suspend, restore, appeal transitions)
- Actor DID (who performed the action)
- Timestamp
- Reason / notes
- Previous state snapshot (queue status, visibility, appeal state)
- Next state snapshot

The full audit trail for any subject is available via the moderation console
audit timeline view or the `GET /moderation/audit?subjectUri=...` endpoint.
