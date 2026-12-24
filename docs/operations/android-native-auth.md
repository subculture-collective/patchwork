# Android native sign-in

Implements the code portion of #258. Provider login remains in the system
browser; sign-in never collects a provider password or receives a PDS token.
[Creating an account](#creating-an-account) is the one place that takes one.
The HTTP contract is [the native handoff](native-auth-handoff.md).

## Callback and environment setup

The callback is the installed application ID followed by `.oauth://callback`:

- Debug: `org.example.patchwork.shell.development.oauth://callback`.
- Staging with the reserved test ID: `org.example.patchwork.shell.staging.oauth://callback`.
- Release: the explicitly owned `patchworkApplicationId` followed by `.oauth://callback`.

Configure the corresponding exact callback in the server's
`API_NATIVE_CALLBACK_URLS` before testing an authorized environment. Empty
configuration intentionally returns `NATIVE_AUTH_UNAVAILABLE`. The reserved
test IDs do not establish ownership of a distribution identity. No server
allowlist, production service or signing configuration was changed here.
Release continues to require an explicit HTTPS API URL. Loopback HTTP is for
the development fixture environment only, without real accounts.

The activity handles both cold-start and existing-task callbacks. It removes
callback data from its retained intent immediately. Exact callback authority,
path, state, parameter uniqueness and ten-minute initiation expiry are checked
before exchanging the single-use code. Pending verifier/state stay in the
ViewModel's memory across activity recreation. Process death, cancellation,
an invalid callback or a failed exchange require starting sign-in again.
Returning from a closed browser shows an explicit pending state with Cancel;
it never infers successful login from an activity resume.

## Storage and authority

Only the bounded Patchwork session and its expiry/API-base binding are stored.
Android Keystore supplies a non-exportable AES key; AES-GCM protects an atomic
record in `noBackupFilesDir`. Decryption failure clears that record. There is
no plaintext preference, backup copy, cookie jar, HTTP cache or logging
interceptor. The token's string representation is redacted. This is platform
protection, not evidence of hardware-backed storage on every supported phone.

The app refuses a session that ends more than an hour away by the phone's own
clock, plus five minutes for a phone whose clock is behind. iOS uses the same rule.

Restoration refreshes the provider-backed server session and reads current
versioned policy consent before exposing signed-in actions. HTTP uses explicit
bearer authorization without browser cookies, redirects or automatic exchange
retries. Expired/revoked sessions clear local credentials and identity. A
transient validation failure retains the encrypted credential but exposes an
unavailable state with no protected actions or old-account identity.

Consent requires all five known policy acknowledgements and a separate 18+
confirmation. Policy/document changes are read from the server, unfamiliar
document sets require an app update, and acceptance is followed by an authority
re-read. All acknowledgement state is keyed by account and policy version.
The server remains the authorization authority for every later member command.

Deactivating or deleting the account clears the same state once the server
confirms. The record also says whether a closure is still waiting for an answer;
[the Android README](../../apps/android/README.md#account-export-and-closure)
describes what happens then.

Logout clears local state before attempting server revocation. A failed remote
logout explicitly says that only local logout was confirmed and that the old
bounded session expires within one hour. Nothing queues a later write. The
next account starts without the previous handle, consent selection or identity.

## Creating an account

Signed-out people can create an account hosted by Subcult's community server
(#306). The app sends one `POST /auth/signup`, then starts the browser sign-in
above with the new handle. It never signs in with the password.

- The server accepts the request without `Origin` because it carries no cookie,
  `Authorization`, `Referer` or `Sec-` header. A client that adds one gets
  `403 CSRF_ORIGIN_INVALID`.
- The request goes once, over HTTPS (or to a loopback address), without
  redirects or retries. A dropped connection, an unreadable answer,
  `PDS_UNAVAILABLE` and other 5xx answers can come after the account was
  created. The app then says it does not know, and offers sign-in or a new attempt.
- The password, email and invitation stay in memory. The password fields are
  emptied on every attempt and when the form closes. Compose keeps text as
  strings, which cannot be overwritten, so a copy can stay in memory until it
  is garbage collected.
- Saved state holds only the handle of an account that was created and is not
  signed in yet. It goes when sign-in succeeds or the person dismisses it.
- The form blocks screenshots, asks the keyboard not to learn or suggest, and
  does not write to the clipboard while a password field has focus.
- Password managers can fill the form. Offering to save a new password needs
  Compose 1.8; this app uses 1.7.

`POLICY_VERSION` in `signup/Signup.kt` must match `CURRENT_POLICY_VERSION` in
`packages/shared`. A test fails when they differ. Installed apps with an older
version ask the person to update.

## Verification and remaining gates

On the development host, 2026-11-16 UTC:

- Debug and Staging each passed 15 auth/HTTP unit tests plus the configuration
  test. `namedNativeAuthJourneyAgainstDeterministicHttpFixtures` exercises the
  real HTTP client and auth coordinator through PKCE handoff, consent, refresh,
  restoration and revocation against a local fake API.
- Debug lint, the app APK, and the instrumentation APK compiled successfully.
- Four server handoff/wire tests, the API typecheck, 20 localization checks,
  maintained-resource validation and `git diff --check` passed. The new fixtures
  are bound to the production handoff and onboarding services.
- Read-only auth implementation review identified no actionable defect.

The shared emulator failed to start with SIGSEGV. Following the device tool's
diagnostic command once produced a boot, then hung QEMU threads and exit signal
11. The instrumented runner saw offline/no connected devices; no UI test or
interactive deep-link journey passed for this change. The compiled UI suite
adds consent/cancellation/fallback cases and an encrypted-record tamper check.

The PR remains draft pending a stable acquired-device run, interactive callback
and restoration checks, and the security-review checkpoint in #258. Physical
phones and real-provider evidence remain private-beta qualification. No real
member account, deployment or store submission was used.

Reproduce the non-device checks from the repository root:

```sh
rtk proxy env JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 \
  ANDROID_HOME=~/Android/Sdk apps/android/gradlew -p apps/android \
  --no-daemon --max-workers=1 -Dorg.gradle.jvmargs=-Xmx768m \
  :app:testDebugUnitTest :app:testStagingUnitTest :app:lintDebug \
  :app:assembleDebug :app:assembleDebugAndroidTest
rtk proxy npx vitest run services/api/src/native-auth-wire-contracts.test.ts \
  services/api/src/auth/native-handoff.test.ts
rtk proxy npm run typecheck -w @patchwork/api
rtk proxy python3 -B scripts/check_android_localization.py
```

Acquire the emulator through the device tools before running
`:app:connectedDebugAndroidTest` with its current `ANDROID_SERIAL`. Launches,
callbacks, input and screenshots use the `agent-device` command returned by
that session. Do not replace missing device evidence with an HTTP fixture pass.
