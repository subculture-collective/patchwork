# Queued notification delivery

Materialization and dispatch use the same list of eligible destinations. Email requires a verified, enabled address. Push requires an active subscription. Both require the recipient’s current opt-in for that channel.

An attempt stores a random destination version. Changing an address, verification state, subscription credentials or revocation state rotates the version. A mismatch or missing consent ends the attempt as `skipped` with `target-ineligible`. Restoring access allows new notifications. It does not replay skipped messages. Provider feedback can disable only the version that received the message.

Stop old workers before applying migration 0052. Pending and retrying attempts created before the migration lack a version and will be skipped. Review this loss of queued messages and the consent rules before rollout.

## Worker leases

Each sweep claims one due attempt immediately before sending it. The batch size limits total claims per sweep. A claim lasts five minutes by the database clock. The attempt count identifies the current claim. Retries retain the provider idempotency key.

The sweep reports expired or superseded completions in `delivery.lostLeases`. These count toward processed work and do not count as accepted or failed sends. The worker discards late results, including requests to invalidate a destination. A provider may already have accepted the message, so use the original idempotency key when investigating duplicates.

## Phones

The apps register an APNs or FCM token with `POST /notifications/installations`. Registration delivers nothing. The worker has no APNs or FCM sender, phones are not in `eligible_notification_targets`, and the response says `deliveryAvailable: false`. #294 and #295 add the senders. They must skip rows past `expires_at` and accounts whose push preference is off, delete a row when the provider says its token is invalid, and check the row again right before sending.

**What proves control of a phone.** The app generates a random installation ID and keeps it on the phone. The server stores only its hash and never returns it. A request with the installation ID replaces whatever that phone registered before, under any account. So when a second member signs in on the phone and registers, the first member's registration is gone, even if they never signed out.

A device token alone is not enough. If another account holds the token under a different installation ID, the request gets 409 `INSTALLATION_OWNERSHIP_CONFLICT` and nothing changes. Knowing someone's token does not let a person take over or silence their phone. The same account can register its token again under a new installation ID, as happens after a reinstall.

An account switch keeps nothing from the earlier account. The row gets a new ID, so messages queued for the old ID cannot reach the new account.

**What ends a registration.** Each of these deletes the row and its token:

- The member removes the phone, or all phones.
- The session that last registered the phone signs out or is revoked. This also works when the session has already expired: `DELETE /auth/session` still answers 401, and the registration is deleted.
- The account is deactivated or deleted.
- The phone has not registered again for 30 days. The notification job deletes it on its next run.
- The account registers an eleventh phone. The one that registered longest ago is dropped.

Session expiry does not end a registration. Native sessions last one hour, so push would otherwise stop an hour after each sign-in. Turning off the push preference blocks new registrations and renewals. Existing rows then expire within 30 days unless removed sooner.

Tokens are stored readable, as browser push keys are, because the sender needs them. They are not returned, exported or logged.
