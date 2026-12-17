# HTTP command ownership

This register traces production API paths at de3e590 through their effects. Each entry covers every write method on its paths unless explicitly qualified. Read-only paths are listed separately so a new endpoint needs a decision even if omitted from /contracts. Check changes with `npm run test:unit -- command-ownership`.

## Commit order

- **Executor** means the HTTP idempotency store opens a transaction, takes the account advisory lock, checks deactivation, reserves and locks the command row, runs the callback, writes any authoring receipt and response, then commits. A second client inside the callback can commit before the receipt or starve the pool.
- **Local** describes the durable effect of the request. Queued notifications are local until a worker dispatches them. **External** means a provider can succeed independently of the database. Authentication and session resolution before dispatch are common prerequisites.
- **Direct** means the route bypasses the HTTP receipt lock. Its module owns any transaction and retries. A gap means no proof here of recovery across the stated failure window. Issue links identify work to verify before removing legacy callbacks in #386.

## Mutations

| Paths | Owner | Effect | Lock and effect order | Recovery evidence or gap |
| --- | --- | --- | --- | --- |
| /coordination/pickups | CoordinationService and PostgresLifecycleRepository.transition | Local | Capacity edits and acceptance count active and completed places after locking the workflow.  Both pickup close and lifecycle resolution lock the workflow, reject active helpers, cancel pending offers, record history and audit, and mark public sync pending on the command client. | coordination-service.postgres.test.ts compares both paths and covers receipt rollback and replay |
| /coordination/offers /coordination/offer-decisions /coordination/connections | CoordinationService | Local | Executor → workflow or offer → connection and inbox | Gap #371, race the final place |
| /coordination/matches /inbox/read /outcomes | CoordinationService | Local | Executor → coordination service writes, including moderation queue for flagged outcomes | Gap #386, verify matches, read markers and outcomes separately from offers |
| /coordination/windows /coordination/window-decisions | CoordinationSchedulingService | Local | Executor → connection or window → history and intents | Gap #372, interrupt receipt storage |
| /groups /groups/join-requests /groups/join-decisions /groups/invitations /groups/invitation-responses /groups/invitation-revocations /groups/member-removals /groups/role-changes /groups/departures /groups/ownership-transfers /groups/closures /groups/rooms /groups/room-closures | DurableGroupService | Local | Executor → group → membership and rooms | Gap #373, include non-membership group and room changes in #386 audit |
| /chat/conversations /chat/messages /chat/read /chat/messages/redactions /chat/reports | DurableChatService | Local | Executor → conversation or message → receipts, redactions or report evidence and moderation queue | Gap #374, cover report replay under #388 |
| /aid/post/transition /aid/post/assign /aid/post/accept /aid/post/decline /aid/post/handoff | LifecycleService | Local | Executor → workflow → transition and audit | Gap #375, test every assignment variant |
| /blocks /reports | BlockService and ReportService | Local | Executor → repository write | Gap #386, fail after repository write |
| /account/consent /account/preferences | AccountOnboardingService | Local | Executor → account settings | Gap #380, test consent independently |
| /account/delete /account/deactivate | AccountPrivacyService | Local | Executor skips outer account lock → command row → privacy transaction takes account lock → cleanup | Gap #387 and #386, preserve lock order and resume cleanup |
| /organizations /organization-invitations/accept /organizations/invitations /organizations/members /organizations/members/role /organizations/stewardships /organizations/stewardships/reconfirm /organizations/resource-claims /organizations/resource-claims/decision /organizations/public-resource | OrganizationService | Local | Executor → membership, stewardship or resource claim → audit | Gap #386, migrate membership and claim decisions |
| /verification/applications /verification/appeals /verification/decisions /verification/appeal-decisions /verification/exact-address/requests /verification/exact-address/decisions | VerificationCaseService | Local | Executor → case and eligibility writes → audit | Gap #386, replay decisions and address approvals |
| /maintenance/declare /maintenance/resume | MaintenanceModeService | Local | Executor → service transaction locks singleton → audit | Gap #386, fail before response persistence |
| /at/aid-posts /at/aid-posts/close /at/aid-posts/status/reconcile | AidPostCommandService | External | Restore OAuth → executor → PDS and lifecycle checkpoints → local receipt | Gap #377, recover remote success before receipt. See authoring-receipts.postgres.test.ts for unchanged CID |
| /at/directory-resources /at/volunteer-profile | Directory and volunteer command services | External | Executor → AT client write → response | Gap #386, reconcile remote CID before retrying create, update or delete |
| /moderation/policy/apply /moderation/state /moderation/audit | Moderation gateway | External | Executor → worker HTTP → worker policy transaction or read | Gap #388, replay policy key after lost response. State and audit use POST for reads |
| /auth/signup /oauth/login /oauth/callback /auth/refresh /auth/session /auth/native/start /auth/native/exchange | AT auth runtime | External | Direct → provider or handoff → session persistence | Gap, test lost callback, refresh and logout responses |
| /admin/signup-invitations /admin/signup-invitations/revoke | SignupInviteService | Local | Direct → invitation write | Gap, retry issue and revoke |
| /account/saved-discovery /account/saved-discovery/alerts | SavedDiscoveryService | Local | Direct → saved state → alert cancellation | Gap, retry preference changes |
| /resource-corrections /resource-corrections/respond /resource-corrections/review /resource-corrections/status | ResourceCorrectionService | Local | Direct → correction or decision, status reads only | Gap, replay reviewer decision |
| /admin/source-refresh/candidates/apply-contact /admin/source-refresh/candidates/dismiss | Source refresh | Local | Direct → candidate decision and evidence | Gap, retry an applied change |
| /location/consent /location/signal /location/revoke | ExactLocationSignalService | Local | Direct → session eligibility → transient signal or revocation | Gap, reject stale signals after revocation |
| /attachments/uploads /attachments/uploads/:attachmentId /attachments/:attachmentId /attachments/access /attachments/review | AttachmentService | External | Direct → metadata and object operations → scan or cleanup jobs | Gap, reconcile orphaned objects after interruption |
| /notifications/email | DurableNotificationService | External | Direct → endpoint update → verification mail on POST. DELETE only disables locally and joins the executor in #380 | Gap #380, keep send outside receipt transaction |
| /notifications/read /notifications/read-all /notifications/archive /internal/notifications/provider-feedback | DurableNotificationService | Local | Direct → intent, endpoint or provider feedback state | Gap #380, replay revocation and feedback independently |
| /notifications/email/confirm /notifications/push | DurableNotificationService | Local | Direct at baseline. #380 adds one shared executor callback → verified endpoint or push subscription, including email disable | durable-notification-service.postgres.test.ts in #380 covers revocation rollback. Requests without a stable key cannot replay across retries |
| /support/checkout /support/portal /organizations/payments/onboarding | Support and organization payments | External | Direct → local eligibility or prepared checkout → Stripe → local result | Gap #393, lose provider response and replay |
| /account/support/recognition /moderation/payment-recipients/suspend /moderation/payment-recipients/restore | Support and payment moderation | Local | Direct → supporter or recipient state → audit where applicable | Gap, retry suspension and recognition |
| /internal/payments/stripe/webhook /internal/payments/stripe/connect-webhook | Payment webhook service | Local | Direct → signature verification → durable event → later worker | Gap, retry identical event after acknowledgment loss |
| /travel/plan | TravelService | External | Direct → transient router request without durable command lock | Gap, verify retries retain no coordinates |

## Read-only paths and routing fragments

- /oauth/client-metadata.json /query/aid-post /query/directory-resource /query/map /query/feed /query/directory /query/volunteers /query/resource-map /aid/post/lifecycle /moderation/queue
- /account/export /account/requests /account/onboarding /organizations/profile /organizations/mine /organization-invitations /organizations/resources /organizations/audit /identity/resolve /identity/handles
- /groups/linkable-requests /groups/details /verification/mine /verification/review /verification/exact-address/review /coordination/mine /inbox /outcomes/mine /location/session
- /attachments /attachments/content/:attachmentId /notifications /notifications/channels /support/tiers /support/recipients /support/badges /support/supporters /account/support /organizations/payments /moderation/payment-recipients
- /status /maintenance /health /health/ready /metrics /contracts /admin/source-refresh/candidates
- Suffixes, redirects, prefixes and probes only — /start /respond /review /alerts /revoke /dismiss /suspend /moderation/ /admin/source-refresh /auth/callback /otp/actuators/health

## Retirement checklist

Before #386, check the remaining executor callbacks in safety, maintenance, onboarding, privacy, organizations and verification. Test each local write with a one-connection pool and an interrupted receipt. Separate PDS and worker HTTP recovery first. Direct routes need an explicit retry policy, not automatic wrapping. Keep provider callbacks and credential exchange on their own authentication paths.
