# AT Protocol artifacts

These documents describe versioned identity, record, and deletion contracts.

Alpha data placement and ingestion are governed by
`docs/architecture/adr/0003-at-alpha-data-boundaries.md`. Aid posts, directory resources, and volunteer profiles are public write
collections. Jetstream is the initial filtered live source, backed
by repository reconciliation; it is not treated as record authority or a
complete historical source.

Phase 2 artifacts and guarantees:

- `lexicon-versioning.md` — schema set, field constraints, semver policy.
- `identity-session.md` — DID auth/session lifecycle and error model.
- `tombstone-contract.md` — delete/tombstone lifecycle and downstream guarantees.
- `collection-audit.md` — permitted and prohibited collections checked against write, ingestion and projection code.

## Aid post status reconciliation

Starting reconciliation captures the private status and assigns a unique attempt
ID in one database update. A newer attempt or a private status change invalidates
that ID, even if the status later changes back. Only the active attempt can record
success or failure. A late success returns `REVISION_CONFLICT`. Fetch the current
PDS CID and retry with a fresh idempotency key. If the PDS already has the desired
status, the retry confirms its CID without another record write or duplicate audit
event. The receipt writer checks the confirmed CID and status again before saving.
