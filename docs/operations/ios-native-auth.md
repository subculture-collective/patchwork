# iOS native sign-in

Implements #257. The app never sees a provider password, a PDS token or an app
secret. The HTTP contract is [the native handoff](native-auth-handoff.md), and
[Android](android-native-auth.md) follows the same rules.

## Callback and environment setup

The callback is the lower-case bundle identifier followed by `.oauth://callback`:

- Debug: `org.example.patchwork.shell.development.oauth://callback`.
- Staging with the reserved test ID: `org.example.patchwork.shell.staging.oauth://callback`.
- Release: the owned `PATCHWORK_BUNDLE_ID` followed by `.oauth://callback`.

Put the exact callback in the server's `API_NATIVE_CALLBACK_URLS`. An empty list
answers `NATIVE_AUTH_UNAVAILABLE`. This is the form Android uses, so apps that
share an identifier share the entry. No server setting was changed for #257.

The scheme is not registered in `Info.plist`. `ASWebAuthenticationSession` gives
the answer only to the session that asked, so another app can neither receive nor
send it.

## Creating an account

The Account tab offers this to a signed-out person (#304). The form sends one
`POST /auth/signup`, as [the wire contract](../../packages/mobile-contracts/README.md)
describes, and the account then goes through the same sign-in and policies as any
other. The app never makes an identity of its own.

| After the form is sent | What the app does |
| --- | --- |
| The account was created | Starts the sign-in with its handle. Until someone signs in, the Account tab says that the account exists and offers only to sign in or to use another account |
| The server refused | Says why, on the form. Unknown codes get a general message |
| No usable answer after sending | Says that the account may or may not exist. Nothing is sent again by itself. The person can sign in with the handle, or fill in the password again and retry |

The password is in a secure field and is never shown, logged or stored. The app
drops it when the form is sent, when the form closes and when the app goes to the
background. An invitation is as private, but stays on the form for a correction
until the form closes. An opaque cover hides the form from the app switcher.

What iOS leaves open:

- Swift cannot overwrite the memory of a text it has let go of, so a copy can
  remain in the app's own memory until iOS uses that memory again.
- Ordinary fields have no switch against learning. The app turns correction and
  capitals off, which also turns suggestions off. Another company's keyboard sees
  the handle, email and invitation. iOS never uses such a keyboard for a secure field.
- The password fields are marked as a new password. iOS suggests a strong password,
  and offers to save it, only for an app linked to its website (Associated Domains),
  which is not set up. A person can still save it in a password manager.
- If iOS ends the app while the answer is under way, nothing remembers the handle.
  Creating the account again then says that the handle is taken.

## The provider's page

`WebSignInBrowser` uses a private (ephemeral) browser session. With a shared one,
the provider would stay signed in inside the browser after "Sign out or change
account", and the next person with the phone could get the account back without a
password. The cost is that people enter their provider password at each sign-in,
which is at least once an hour of use because a session lasts one hour. Password
managers still work on that page. This is a choice for the security review.

The PKCE verifier and the state exist only in memory, inside the one call that
signs in. When iOS ends the app during sign-in, they are gone and the person
starts again. If the provider refuses, the server shows the web app's own error
page in the sheet. The app then sees only that the person closed it.

## What is stored

| What | Where | Protection |
| --- | --- | --- |
| Session token, its end time and the API address | Keychain, one generic password item | `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`, not synchronized with iCloud |
| A flag that a session is stored | `UserDefaults` | None. It holds no account data |
| One draft of a request or offer | A file of its own, see [the app's README](../../apps/ios/README.md#drafts-of-requests-and-offers) | Unreadable while the phone is locked, and not in backups |
| The handle of a created account, until its first sign-in or "Use a different account" | `UserDefaults` | None. A handle is public |
| A mark on the session that a closure of the account was requested | In the same Keychain item | As above |
| A data export, only while the share sheet is open | A file of its own in the temporary folder, see [the app's README](../../apps/ios/README.md#export-and-closing-the-account) | As the draft |

Keychain items survive deleting an app, and `UserDefaults` does not. Without the
flag, the app deletes the item instead of using it, so a reinstalled app starts
signed out. Sign-out removes the flag first, so it holds even if the Keychain
cannot delete the item at that moment.

Requests use an ephemeral `URLSession` without cookie, credential or cache
storage. Redirects are not followed. The token's text forms are redacted, and
errors carry only a code.

App Transport Security allows plain HTTP for `127.0.0.1` only, for the Debug API.
Release builds stop at launch unless their API address uses HTTPS.

## What ends a session

| Event | Session on the phone | What the person sees |
| --- | --- | --- |
| Sign out | Deleted before the server is asked | Sign-in form. If the server did not confirm, a note that the old session ends within an hour |
| One hour has passed, or the item belongs to another API address | Deleted without a request | "Your session has ended" |
| Any 401, or `UNAUTHORIZED`, `FORBIDDEN` or `ACCOUNT_DEACTIVATED` from a session check | Deleted | "Your session has ended", or that the account is deactivated |
| No connection, maintenance or a server error | Kept | "Your saved session cannot be checked", without the account's name |
| Keychain cannot be read, for example while the phone is locked | Kept | The same, with a button to check again |
| New policy version | Kept | The policies, before anything else |
| The server confirms that the account is deactivated or deleted (#302) | Deleted | Which of the two happened |
| The session ends after a closure request that got no answer | Deleted, with the draft | That the account may be closed, and that a closed account cannot sign in |
| "Sign in again" before deleting the account | Deleted; the draft stays | To sign in, then confirm within five minutes |

The app checks the session at launch, when it returns from the background, when
the server refuses a member request, and on request. At launch and on request it
uses `/auth/refresh`, which also asks the provider and never extends the hour.
The other checks use `/auth/session`: the server revokes a session when
`/auth/refresh` cannot reach the provider, so using it at each return to the app
would sign people out during a provider outage.

Phone notifications end with a sign-out, a refusal or another account. They go on when the hour
has just run out, and the sign-in form then says so. The rules are in the
[iOS README](../../apps/ios/README.md#notifications-on-the-phone).

## What each callback failure does

Every row ends on the sign-in form with nothing stored.

| Failure | Code exchanged | Message |
| --- | --- | --- |
| Page closed by the person | No | Sign-in cancelled |
| Sheet could not be shown | No | Interrupted, start again |
| Other scheme, host, path or user, a fragment, a missing, repeated or extra parameter, or a badly formed code | No | Interrupted, start again |
| State of another sign-in | No | Interrupted, start again |
| Answer after ten minutes | No | Interrupted, start again |
| Exchange refused by the server | Once, never repeated | Interrupted, start again |
| Exchange answer lost | Once, never repeated | Could not reach Patchwork |
| Session longer than one hour, allowing five minutes for the phone's clock | Yes, then revoked | Interrupted, start again |
| Keychain refuses the session | Yes, then revoked | Protected storage unavailable |

If the exchange works but the first session check does not, the session is kept
and shown as one that cannot be checked.

## Consent

The app shows the policy version and documents the server names. A document it
does not know asks for an app update instead. Each document and the 18+ statement
has its own switch, all off for each account and policy version. After acceptance
the app reads the status again instead of assuming it. The server decides on every
later request.

## Checks

- `Tests/NativeAuthTests.swift` covers the rules above with the real request code
  and an in-memory store and browser. `testNamedAuthJourney` is the full journey.
- `Tests/SessionStoreTests.swift` covers the Keychain attributes, reinstallation,
  a locked phone and a failed deletion, with the system calls replaced.
- `Tests/MemberAPITests.swift` covers the shared client for member screens.
- `PatchworkUITests/AuthJourneyTests.swift` signs in on a simulator through the
  real sign-in sheet, Keychain and HTTP stack, against a server inside the test.
- `Tests/SignupTests.swift` covers the account form, its request and every answer
  with the shared signup fixtures. `PatchworkUITests/SignupJourneyTests.swift`
  creates an account on a simulator, interrupts the sign-in and the answer, and
  looks for the password in the app's files, on the screen and in every request.
- `services/api/src/native-auth-wire-contracts.test.ts` binds the shared fixtures
  to the server's own services.

No real account, real provider or physical phone was used. Those checks belong to
the private beta (#309). The simulator does not show how a locked phone behaves.
