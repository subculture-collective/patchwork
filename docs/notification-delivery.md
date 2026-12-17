# Queued notification delivery

Materialization and dispatch use the same list of eligible destinations. Email requires a verified, enabled address. Push requires an active subscription. Both require the recipient’s current opt-in for that channel.

An attempt stores a random destination version. Changing an address, verification state, subscription credentials or revocation state rotates the version. A mismatch or missing consent ends the attempt as `skipped` with `target-ineligible`. Restoring access allows new notifications. It does not replay skipped messages. Provider feedback can disable only the version that received the message.

Stop old workers before applying migration 0052. Pending and retrying attempts created before the migration lack a version and will be skipped. Review this loss of queued messages and the consent rules before rollout.

## Worker leases

Each sweep claims one due attempt immediately before sending it. The batch size limits total claims per sweep. A claim lasts five minutes by the database clock. The attempt count identifies the current claim. Retries retain the provider idempotency key.

The sweep reports expired or superseded completions in `delivery.lostLeases`. These count toward processed work and do not count as accepted or failed sends. The worker discards late results, including requests to invalidate a destination. A provider may already have accepted the message, so use the original idempotency key when investigating duplicates.
