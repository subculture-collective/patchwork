# Queued notification delivery

Materialization and dispatch use the same list of eligible destinations. Email requires a verified, enabled address. Push requires an active subscription. Both require the recipient’s current opt-in for that channel.

An attempt stores a random destination version. Changing an address, verification state, subscription credentials or revocation state rotates the version. A mismatch or missing consent ends the attempt as `skipped` with `target-ineligible`. Restoring access allows new notifications. It does not replay skipped messages. Provider feedback can disable only the version that received the message.

Stop old workers before applying migration 0052. Pending and retrying attempts created before the migration lack a version and will be skipped. Review this loss of queued messages and the consent rules before rollout.

## Worker leases

Each sweep claims one due attempt immediately before sending it. The batch size limits total claims per sweep. A claim lasts five minutes by the database clock. The attempt count identifies the current claim. Retries retain the provider idempotency key.

The sweep reports expired or superseded completions in `delivery.lostLeases`. These count toward processed work and do not count as accepted or failed sends. The worker discards late results, including requests to invalidate a destination. A provider may already have accepted the message, so use the original idempotency key when investigating duplicates.

## Phones

The apps register an APNs or FCM token with `POST /notifications/installations`. The worker sends to Android phones through FCM and to iPhones through APNs, each once its own credentials are set. Without them nothing is queued for those phones and the answer says `deliveryAvailable: false`. `GET /notifications/channels` lists the account's phones and says for each whether this server can send to it.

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

### Sending

Each phone is a destination of its own in the outbox, with its own attempts, lease and retries. A failure on one phone does not repeat the message on another. A message is tried at most five times.

The sender reads the token right before each request. It sends nothing if the registration is gone, expired, changed its token or belongs to another account, or if the member turned push off. The attempt then ends as `skipped` with `target-ineligible`. Registering again with the same token does not cancel queued messages.

Google and Apple can read what they deliver. A message holds the notification ID, its type and a general text in the member's language. The text comes from a fixed list in the code. A stored title is only used to look the text up, and an unknown title gives "You have a new notification".

If an answer is lost, the retry can arrive twice. Both copies carry the notification ID as the Android `tag`, so the second replaces the first. FCM ignores `collapse_key` for messages it displays itself, so the sender does not set one. For iPhones the notification ID is the `apns-collapse-id`, and the `apns-id` stays the same for every attempt to reach one phone. Google and Apple keep trying to reach an offline phone for one hour.

### Turning FCM on and off

The owner first creates a Firebase project, enables the Firebase Cloud Messaging API (V1), and creates a service account that may only send messages. Then set all three values from its key file, in the environment of every API process:

| Setting | Value in the key file |
| --- | --- |
| `NOTIFICATION_FCM_PROJECT_ID` | `project_id`. It must be the project the Android app is built with (`patchworkFirebaseProjectId`) |
| `NOTIFICATION_FCM_CLIENT_EMAIL` | `client_email` |
| `NOTIFICATION_FCM_PRIVATE_KEY` | `private_key`, on one line with `\n` between the lines |

Restart the API. It does not start if one value is missing or malformed, and the error names the setting. The Google addresses are fixed in the code.

To check: register a test phone and look for `deliveryAvailable: true`, send that account a notification, and see that it arrives. `patchwork_notification_delivery_setup_failures` must stay at 0.

To turn it off, empty all three values and restart. Queued messages for Android phones end as `skipped` with `sender-off`. Registrations stay, so turning it on again needs no action from members. To replace the key, create a new one, set it, restart, check, and then delete the old key.

### FCM answers

| Code in `last_error_code` | Meaning | What happens |
| --- | --- | --- |
| `fcm-unregistered` | The token is gone | That registration is deleted, unless it changed in the meantime |
| `fcm-setup-credentials` | Google refused the service account, also after one renewal | Retry. The channel pauses for a minute |
| `fcm-setup-sender-mismatch` | The token belongs to another Firebase project | No retry. The phone stays |
| `fcm-setup-permission`, `fcm-setup-not-found` | The API is off, the account lacks the right, or the project ID is wrong | No retry. The phone stays |
| `fcm-http-400` | Bad token or bad message. Google's answer does not separate them reliably | No retry. The phone stays until its registration expires |
| `fcm-http-429`, `fcm-http-5xx`, `fcm-oauth-http-5xx` | Temporary | Retry, no sooner than `Retry-After` |
| `fcm-timeout`, `fcm-network`, `fcm-oauth-timeout`, `fcm-oauth-network` | No answer | Retry |

### Checking Android phones in the beta

Nobody has tried this yet: it needs a Firebase project, a signed build and a real phone with Google Play services (#310). Use two test accounts, A and B. Send notifications to A from a third one.

1. **Before asking.** Install the build and sign in as A. Android must not ask about notifications. Under Notifications, "Email and phone notifications" says that they are off on this phone.
2. **Say no.** Press "Turn on notifications on this phone" and refuse. The screen says so. Refuse again, then press once more: the screen leads to the phone settings.
3. **Say yes.** Allow it. The screen says that the phone is registered.
4. **App open.** Send A a message. The phone shows "You have a new notification", and the number on the Account tab goes up.
5. **App in the background.** Press Home and send another. The phone shows a general sentence, also on the lock screen. Tap it: the chat opens.
6. **App stopped.** Swipe the app away, send another and tap it: the chat opens. Then use "Force stop" in the phone settings and send one. Android holds it back until the app is opened again.
7. **Later in the settings.** Turn notifications off in the phone settings and come back. The screen says that the settings hold them back.
8. **Sign out.** Sign out as A and send A a message. Nothing arrives. Repeat with the phone offline while signing out, then connect it.
9. **Another account.** Turn notifications on as A, let the session run out, and sign in as B. A's messages no longer arrive. A notification of A that was still showing is gone.
10. **After an hour.** As A, wait until the session has run out. A message still arrives. Tap it: the app asks A to sign in and then opens the chat.
11. **Android 10 to 12.** These versions do not ask. Pressing the button turns notifications on at once.
12. **No Google Play services.** On such a phone the screen says that they are missing.

### Turning APNs on and off

The owner needs a paid Apple developer account. There they turn on push notifications for the app's bundle ID and create an APNs key, limited to that bundle ID if possible. Apple lets you download the key file once. Then set all five values in the environment of every API process:

| Setting | Value |
| --- | --- |
| `NOTIFICATION_APNS_KEY_ID` | The key's 10-character ID |
| `NOTIFICATION_APNS_TEAM_ID` | The 10-character ID of the developer team |
| `NOTIFICATION_APNS_PRIVATE_KEY` | The content of the `.p8` file, on one line with `\n` between the lines |
| `NOTIFICATION_APNS_TOPIC` | The app's bundle ID |
| `NOTIFICATION_APNS_ENVIRONMENT` | `sandbox` for builds installed from Xcode, `production` for TestFlight and the App Store |

A server sends to one environment. A phone that registered for the other gets `deliveryAvailable: false`, and nothing is queued for it.

Restart, check, turn off and replace the key as for FCM. The sender keeps one connection to Apple open. It opens a new one after an error, a timeout or a notice from Apple that it is closing, and closes it when the API stops.

### APNs answers

| Code in `last_error_code` | Meaning | What happens |
| --- | --- | --- |
| `apns-unregistered` | The token is gone | That registration is deleted, unless it changed or the phone registered again after the time Apple gives |
| `apns-setup-credentials` | Apple refused the key, key ID or team ID, or the server clock is wrong | Retry. The channel pauses for a minute |
| `apns-setup-token-updates` | Provider tokens were renewed too often | Retry. The channel pauses for 20 minutes |
| `apns-setup-bad-device-token` | A bad token, or the wrong `NOTIFICATION_APNS_ENVIRONMENT` | No retry. The phone stays |
| `apns-setup-topic` | The token belongs to another app, or `NOTIFICATION_APNS_TOPIC` is wrong | No retry. The phone stays |
| `apns-setup-forbidden` | The key may not send in this environment or for this app | No retry. The phone stays |
| `apns-http-429` | Too many messages to this phone | Retry after a minute or more |
| `apns-http-5xx` | A problem at Apple | Retry after 15 minutes or more, as Apple asks |
| `apns-timeout`, `apns-network` | No answer | Retry |
| Other `apns-http-` codes | Apple refused the message | No retry. The phone stays |

### Checking iPhones in the beta

Nobody has tried this yet: it needs a paid Apple developer account, a signed build with `PATCHWORK_PUSH_ENVIRONMENT` and `PATCHWORK_LINK_HOST`, the APNs key on the server, and a real phone (#310). Use two test accounts, A and B. Send notifications to A from a third one.

1. **Before asking.** Install the build and sign in as A. The phone must not ask about notifications. Under Notifications, "Email and phone notifications" says that they are off on this phone.
2. **Say no.** Press "Turn on notifications on this phone" and refuse. The screen says that the phone does not allow them. iOS asks only once, so the way back is the phone's Settings.
3. **Say yes.** Allow them in Settings, come back and press the button again. Then delete the app, install it again and allow them in the system's question. Both times the screen says that the phone is registered.
4. **App open.** Send A a message. A banner with a general sentence appears, and the number on the Account tab goes up. The app icon never has a number.
5. **App in the background.** Go to the Home screen and send another. The phone shows a general sentence, also on the lock screen. Tap it: the chat opens.
6. **App stopped.** Swipe the app away, send another and tap it: the app starts and the chat opens.
7. **Something typed.** Start a post, type a few words, go to the Home screen and tap a notification. The app asks before it leaves the post. "Stay here" keeps the words.
8. **Later in the settings.** Turn notifications off in Settings and come back. The screen says that the settings hold them back.
9. **Sign out.** Sign out as A and send A a message. Nothing arrives. Repeat with the phone offline while signing out. Restart the phone, connect it without opening the app, and send another. Apple does not document this case, so write down what happens.
10. **Another account.** Turn notifications on as A, let the session run out, and sign in as B. A's messages no longer arrive. A notification of A that was still showing is gone.
11. **After an hour.** As A, wait until the session has run out. A message still arrives, and the sign-in screen says that this phone still gets notifications. Tap the message: the app asks A to sign in and then opens the chat.
12. **Installed again.** With notifications on as A, delete the app, install it again, sign in as B and turn them on. Either B's phone is registered, or the screen says that the phone still belongs to another account.
13. **Links.** With the app stopped, in the background and open, tap a listing, a request and a group link in Notes. Each opens its screen in the app. `/map` opens in the browser. See [App links](operations/native-app-links.md#check) for the address itself.

### Migration 0062

It gives every registration a version, adds phones to `eligible_notification_targets`, and allows channel names for them. The previous API version can run on this schema: it asks only for `email` and `push`. If a previous worker runs beside a new one, it can mark a phone's queued attempt as skipped. To go back, run the previous version. Nothing in the schema has to be undone.
