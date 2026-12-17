# Aid post recovery

Retry a create with the same account, Idempotency-Key and original body. The API commits the command hash before contacting the PDS. A keyed create cannot replace an existing record. After an ambiguous failure the API reads that exact URI and accepts only matching content. A conflict requires reviewing the source before another submission.

The API checks account activation again when committing the workflow, receipt and response together. Deactivation cannot recall a public write already in flight. Incomplete intents expire under command retention and contain no session token or post body. Recovery requires an authenticated retry.

## Owner readback

GET /account/requests keeps publication as pending or projected. The optional publicationState distinguishes indexing, sync_pending, failed, conflict and projected. Workflow failures take precedence over matching CIDs. A different projected CID alone indicates indexing lag. Deleted receipts suppress stale projections. Refresh reads current state and never schedules a write. My requests hides lifecycle controls after a failed refresh until the next successful read.

The publication-*.json fixtures in packages/mobile-contracts/fixtures contain complete owner responses. The deleted example is an empty page.
