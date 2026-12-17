# Queued notification delivery

Materialization and dispatch use the same list of eligible destinations. Email requires a verified, enabled address. Push requires an active subscription. Both require the recipient’s current opt-in for that channel.

An attempt stores a random destination version. Changing an address, verification state, subscription credentials or revocation state rotates the version. A mismatch or missing consent ends the attempt as `skipped` with `target-ineligible`. Restoring access allows new notifications. It does not replay skipped messages. Provider feedback can disable only the version that received the message.

Stop old workers before applying migration 0052. Pending and retrying attempts created before the migration lack a version and will be skipped. Review this loss of queued messages and the consent rules before rollout.
