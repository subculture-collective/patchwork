# Account data ownership

Each domain owns the decisions below for its SQL migration tables. Add a row in the same PR as a new table, including worker and shadow state. Run `npm run test:unit -- account-data-ownership`. A human must review personal data, consent and exemption reasons before merge.

This register describes AccountPrivacyService. “selected” covers selected fields or joined summaries. “excluded” means no separate account export. Erasure describes local effects on matching records during deactivation, including cascades. “partial” includes redaction and selective deletion. “retain” means no blanket removal. Existing expiry and cleanup jobs still apply. Review rows marked “Review” for residual identifiers before approving retention. These decisions do not change deadlines or erase upstream records.

| Tables | Owner | Export | Deactivation | Erasure | Retention or exclusion reason |
| --- | --- | --- | --- | --- | --- |
| account_preferences, account_policy_consents | Accounts | selected | Remove preferences and consent records | delete | Account settings end with the account |
| account_preference_audit | Accounts | excluded | Remove history | delete | Internal change log |
| account_deactivations | Accounts | excluded | Store hashed receipt | retain | Replay protection until receipt expiry |
| at_oauth_sessions, patchwork_browser_sessions, platform_roles | Auth | selected | Remove sessions and privileges | delete | Export metadata only to protect credentials |
| at_oauth_state, native_auth_completions | Auth | excluded | Leave to expiry | retain | Temporary sign-in secrets. Review completion DIDs |
| signup_invite_links | Auth | excluded | No direct cleanup | retain | Invite revocation history. Review creator and revoker DIDs |
| http_idempotency_commands | API | selected | Remove actor commands except deactivation and deletion | partial | Keep replay protection for account closure |
| volunteer_private_profiles, saved_discovery, resource_corrections, aid_authoring_receipts | Discovery | selected | Remove owned records | delete | Personal content |
| discovery_events | Discovery | excluded | Remove author events | delete | Legacy event stream |
| resource_correction_events | Directory | excluded | Cascade or redact actor details | partial | Shared correction history |
| resource_provider_links | Directory | excluded | Clear the reviewer who made the link | partial | Shows which published contact each listing was checked with. Deleted a year after the link expires |
| public_resource_claims | Directory | selected | Delete pending and rejected claims and strip approved evidence | partial | Approved stewardship record |
| public_resource_audit_events | Directory | selected | Redact actor and details | partial | Shared listing history |
| public_resource_listings, resource_service_profiles, resource_service_profile_history | Directory | excluded | No direct cleanup | retain | Shared service catalog and revisions. Review attribution |
| directory_assertions | Directory | selected | Redact collector | partial | Imported service catalog. The export lists the evidence the account collected. The evidence remains |
| directory_organizations, directory_places, directory_service_locations, directory_services | Directory | excluded | No direct cleanup | retain | Imported service catalog |
| directory_assertion_reviews | Directory | selected | Redact reviewer and reason | partial | Shared evidence review history. The export holds the account's own decisions and reasons. The decision and resulting states remain |
| source_refresh_candidates, source_refresh_operational_status, source_refresh_quarantines, source_refresh_runs | Directory | excluded | No direct cleanup | retain | Import validation and recovery |
| showcase_record_metadata, showcase_seed_runs | Showcase | excluded | Check origin before account operations | retain | Seed provenance |
| organizations, organization_memberships | Organizations | selected | Transfer ownership or remove organization and remove memberships as applicable | partial | Other members depend on shared organizations |
| organization_resource_stewardships | Organizations | selected | Revoke stewardship | retain | Resource authority history |
| organization_invitations | Organizations | selected | Remove sent and received invites | delete | Access ends |
| organization_notification_events | Organizations | excluded | Delete recipient events | delete | Delivery bookkeeping |
| organization_audit_events, verification_audit_events | Trust | excluded | Redact identifying fields | partial | Internal review trail |
| verification_applications, verification_evidence_metadata, verification_appeals, exact_public_address_requests | Trust | selected | Delete applicant data and redact reviewer references where applicable | partial | Other applicants keep their cases |
| verification_decisions | Trust | excluded | Cascade or redact reviewer | partial | Internal case history |
| private_attachments | Attachments | selected | Delete owner metadata | delete | Private uploads; after a clean scan only the cleaned copy is stored |
| attachment_scan_attempts | Attachments | excluded | Cascade with attachment | delete | Internal scan history |
| attachment_moderator_actions | Attachments | excluded | No direct cleanup | retain | Safety record. Review moderator references |
| attachment_deletion_jobs | Attachments | excluded | Leave cleanup queue intact | retain | Object removal retries |
| activity_inbox_items, notification_intents, notification_email_endpoints, notification_push_subscriptions | Notifications | selected | Remove recipient data | delete | Delivery ends |
| api_job_health | Operations | excluded | No account references | retain | One timing and failure summary per scheduler |
| notification_installations | Notifications | selected | Remove phones, tokens included | delete | Rows exist only while a phone is registered, 30 days at most without renewal |
| notification_delivery_attempts | Notifications | excluded | Cascade with intent | delete | Internal retry history |
| coordination_offers, coordination_connections, coordination_windows, coordination_outcome_feedback | Coordination | selected | Remove own offers and feedback with dependent rows | partial | Other participants own remaining records |
| coordination_offer_events, coordination_window_events | Coordination | excluded | Cascade with parents or redact offer actor | partial | Shared scheduling history |
| request_workflows, request_assignment_events, request_handoff_events, request_transition_events | Requests | selected | Delete requester workflows and dependent events | partial | Other requesters keep their workflows |
| groups, group_rooms, group_memberships, group_join_requests, chat_conversations | Groups | selected | Transfer or close groups, remove membership access and redact join requests | partial | Shared rooms and conversation history |
| group_invitations | Groups | selected | Remove invitations involving account | delete | Access ends |
| chat_messages | Chat | selected | Redact authored messages | partial | Preserve conversation sequence |
| chat_participant_state, chat_message_receipts | Chat | selected | Delete participant and recipient state | delete | Personal read state |
| group_audit_events, chat_audit_events, chat_abuse_report_evidence | Safety | excluded | Remove actor or author link and cap retention | partial | Restricted safety evidence |
| user_blocks, abuse_reports, operational_audit_events | Safety | selected | Remove owned blocks and limit retained identifiers and deadlines | partial | Abuse prevention and investigation |
| platform_maintenance_audit | Operations | excluded | Pseudonymize actor and cap retention | partial | Incident history |
| platform_maintenance_state | Operations | excluded | No direct cleanup | retain | Global maintenance controls. Review operator DIDs |
| donations, supporter_subscriptions | Payments | selected | Detach donor and schedule cancellation for recurring gifts | partial | Accounting |
| supporter_recognition | Payments | selected | Remove recognition | delete | Public attribution ends |
| donor_accounts, payment_checkout_sessions, payment_audit_events, payment_recipients | Payments | excluded | Detach donor or pseudonymize actor | partial | Processor reconciliation and audit |
| payment_charge_states, payment_commands, payment_webhook_events | Payments | excluded | No direct cleanup | retain | Settlement and replay protection. Review payload identifiers |
| supporter_tier_prices, supporter_tier_versions, supporter_tiers | Payments | excluded | Keep catalog | retain | Shared pricing history |
| moderation_audit_records, moderation_submission_reviews | Moderation worker | excluded | Pseudonymize actors and cap retention | partial | Restricted case evidence |
| moderation_queue_items, moderation_notification_events | Moderation worker | excluded | No direct deletion. The retention run deletes a delisted or suspended item's row once its content is deleted or its owner's account is closed | retain | Case continuity and delivery. After the retention period a marked item keeps only its address, type, origin, mark and date. Review subject references |
| moderation_report_receipts | Moderation worker | excluded | No independent erasure. Cascades on queue item deletion. Deleted at the end of the retention period when the mark is kept | retain | Deduplicates reports for the case lifetime. Stored results include the subject and case context |
| indexer_aid_post_projections, indexer_directory_resource_projections, indexer_volunteer_profile_projections | Indexer | selected | Remove author projections | delete | Local public copies |
| indexer_checkpoints, indexer_projection_state, indexer_projection_events, indexer_projection_tombstones, indexer_dead_letters | Indexer | excluded | No direct cleanup | retain | Replay and recovery. Review event identifiers |
| indexer_identity_cache, indexer_network_accounts, indexer_repo_reconciliation_queue | Indexer | excluded | No direct cleanup | retain | Network synchronization. Review cached identities |
| jetstream_v2_shadow.indexer_projection_events, jetstream_v2_shadow.indexer_projection_tombstones, jetstream_v2_shadow.indexer_projection_state, jetstream_v2_shadow.indexer_dead_letters, jetstream_v2_shadow.indexer_identity_cache, jetstream_v2_shadow.indexer_network_accounts, jetstream_v2_shadow.indexer_repo_reconciliation_queue | Indexer | excluded | No direct cleanup | retain | Shadow replay diagnostics. Review cached identities |
| jetstream_v2_shadow.indexer_aid_post_projections, jetstream_v2_shadow.indexer_directory_resource_projections, jetstream_v2_shadow.indexer_volunteer_profile_projections | Indexer | excluded | No direct cleanup | retain | Shadow comparison. Review residual public copies |

## Notification export and deactivation

The notification module in `services/api/src/notification-account-data.ts`
uses the account privacy transaction. It exports inbox items under
`data.coordination.inbox` and notification history, email status and push
subscription metadata under `data.notifications`. Push URLs, keys, token
hashes and delivery attempts stay out of the export.

`data.notifications.installations` lists each registered phone's row ID,
platform, APNs environment and dates. The device token, the hash of the app's
installation ID and the session hash stay out. Deleting the account's
preferences also deletes its phones, so deactivation by an API version from
before migration 0060 removes them too. Restoring a backup deletes all
installations, because a backup can hold a phone that has signed out since.

Deleting recipient intents cascades to queued attempts. Account privacy
records completion in the same transaction. If that write fails, retry the
account command to run cleanup again. Cleanup cannot recall a message already
handed to a provider.
