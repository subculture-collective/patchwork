# Native Android shell

Independent Kotlin/Compose phone shell for #250, minimum API 29 and target API
36. It uses native Material navigation, system text sizing, light/dark colors
and external English/Spanish XML resources. Browse includes anonymous public
discovery; Account provides native sign-in and the screens that need it; Settings
holds the language choice. Every tab links to About, and Android back dismisses it.

Settings includes a persisted system-default/English/Spanish language choice.
See [Android localization](../../docs/localization/android.md) for native
resource validation, translator export/import and large-text pseudolocale tests.

Browse includes anonymous public discovery and its bounded cache for #261.
[Android public discovery](../../docs/operations/android-public-discovery.md)
records the contract, offline limits, checks and pending device gate.

Account provides the native provider-login and protected-session surface
for #258. See [Android native sign-in](../../docs/operations/android-native-auth.md)
for callback allowlists, storage boundaries, fixture tests and pending device/security gates.
The same page covers creating an account (#306).

Build with JDK 21 and Android SDK platform 36/build tools 35.0.0:

```sh
apps/android/gradlew -p apps/android --no-daemon \
  :app:lintDebug :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

The checked-in Gradle 8.14.3 wrapper pins the distribution SHA-256. AGP 8.13.0,
Kotlin/Compose compiler 2.1.20 and Compose BOM 2024.12.01 are fixed to the
foundation host's available versions. The compiler plugin follows
[Android's Kotlin/Compose setup](https://developer.android.com/develop/ui/compose/setup-compose-dependencies-and-compiler).

`debug` uses reserved `org.example.patchwork.shell.development` and emulator
loopback `http://10.0.2.2:4000`. `staging` uses
`org.example.patchwork.shell.staging` and reserved
`https://staging.patchwork.invalid/api`. Override `-PpatchworkApiBaseUrl` for an
authorized environment. These test identities make no ownership claim.

Shared listing links use the web app's origin: `http://10.0.2.2:5173` for
`debug` and `https://staging.patchwork.invalid` for `staging`, or
`-PpatchworkWebOrigin`.

Release tasks require an explicit owned `-PpatchworkApplicationId` and HTTPS
`-PpatchworkApiBaseUrl` and `-PpatchworkWebOrigin`. No release signing configuration or credentials are
included. Development permits loopback cleartext; staging/release disable it.
App/build identity is 0.1.0 (1), visible with environment in About. The source
namespace remains separate from a future owned distribution application ID.

## Request and offer drafts

"Write a request or offer" in the Account tab keeps one draft for the signed-in
account. It cannot publish yet (#267). The draft is encrypted under its own
Keystore key, in the no-backup folder, and holds only the text and choices on the
form. It is deleted seven days after its last change, on sign-out, on
deactivation and when a different account signs in. A session that ends or is
refused keeps it for the same account.

A deactivation screen must call `AuthViewModel.deactivated()` once the server
confirms. A deactivation made elsewhere reaches this app as a refused session, so
the encrypted draft stays, hidden, until it expires or someone else signs in.

## Adding a screen for members

1. Put the feature in its own package, with its copy in
   `res/values/strings_<feature>.xml` and `res/values-es/strings_<feature>.xml`.
2. Add a `MemberScreen` to `memberScreens` in `member/MemberArea.kt`, under the
   line for its feature. It then appears in the Account tab for signed-in members
   only.
3. Create the view model inside the screen with `viewModel { … }`. It belongs to
   the signed-in person and is cleared when they sign out or someone else signs
   in. Keep private text there, not in `rememberSaveable`, which outlives a sign-out.
4. Call the API through `member.api`, off the UI thread. Match the feature's own
   `MemberFailure.code` values first and use `memberFailureText` for the rest.
   For a change, keep one idempotency key until it succeeds or the person edits it.

`ui/Controls.kt` has the choice menu, checkbox row and date format to reuse.

## Device verification

CI runs `:app:connectedDebugAndroidTest` on a clean Android 15 emulator for
every branch that touches this app, and the merge gate requires it to pass. A
skipped test counts as a failure. Use a device here only to look at a screen.

Use `device_list` and `device_open` before any interaction. On the acquired
development host emulator, install the debug APK and launch through the returned
`agent-device` command. Use that command for taps, back, settings and screenshots.
Run `:app:connectedDebugAndroidTest` with `ANDROID_SERIAL` set to that acquired
device; the project test runner may install/run its test APK. Do not start a
second emulator or reuse another session. Compilation and device-test evidence
are recorded separately in the PR.

The app is not an npm workspace. Root npm commands continue to cover only the
existing JavaScript/TypeScript workspaces.

On 2026-11-15, the development host's JDK 21/SDK 36 passed Debug lint, the configuration unit
test, Debug and Staging APK builds, instrumentation APK build, and the
launch/navigation instrumentation smoke on the acquired `T3_Pixel_API_35`
Android 15 (API 35) emulator. The checks were repeated after adapting system
bar icons with `enableEdgeToEdge()`. Test runner installation is disposable;
install the app APK separately for interactive review. No physical phone,
minimum-API device, release signing or store distribution was qualified.

Interactive shared-device review also confirmed launch, About navigation and
readable system-bar icons in light and dark appearance. The device was returned
to light appearance and the task's Device panel session was closed.

## Member response decoder

Run the JVM tests with JDK 21 and the Android SDK described above.

```sh
apps/android/gradlew -p apps/android --no-daemon --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process :app:testDebugUnitTest :app:testStagingUnitTest
```

`MemberDecoderTest` wraps the shared JSON fixtures in OkHttp responses and
passes them through `decodeMember`. It checks publication states and deletion,
active and completed connections, nullable message fields, HTTP 401 and 409,
unknown states and missing required fields. Invalid responses return a fixed
result without logging the payload or parser exception. The shell has no
member readback screen yet. These tests require no device or live session.

CI runs when this app or an existing shared fixture changes, and checks both
JUnit reports for missing suites and skipped cases.
