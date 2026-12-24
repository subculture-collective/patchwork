# Native iOS shell

SwiftUI phone shell for #249, iOS deployment target 17.0. Browse, Account and
Settings use native tabs, lists and navigation, system text sizes and light/dark
colors. All copy is in one string catalog in English and Spanish, and Settings
has the language choice; see [iOS localization](../../docs/localization/ios.md).
The app cannot sign in yet (#257) and the Account tab says so.

Browse reads the public API without a session (#260): requests, offers,
resources, volunteers and organizations, with search, ZIP or county, category,
status, demo or community data and pages. It never asks for the location
permission. The ZIP and county points come from the files in
`packages/at-lexicons/src`, which the project bundles. Answers are kept in
Caches for at most 24 hours (20 lists of up to 256 KB, not backed up) and shown,
marked as a saved copy, when the server cannot be reached.

From a clean checkout on the Mac workstation:

```sh
xcodebuild -project apps/ios/Patchwork.xcodeproj -scheme Patchwork \
  -configuration Debug -sdk iphonesimulator \
  -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath apps/ios/.build/simulator CODE_SIGNING_ALLOWED=NO build-for-testing
```

`Debug` uses loopback development API port 4000 and the reserved test identity
`org.example.patchwork.shell.development`. `Staging` uses a reserved `.invalid`
API endpoint and `org.example.patchwork.shell.staging`; override
`PATCHWORK_API_BASE_URL` for a real staging environment. `Release` has no
identity/API defaults and fails validation unless an explicit owned
`PATCHWORK_BUNDLE_ID` and HTTPS `PATCHWORK_API_BASE_URL` are supplied. These
are Xcode build settings, not secrets. No Apple team or signing credentials
are checked in. Do not use the reserved test identities for store distribution.
App/build version is 0.1.0 (1), visible with environment in About.

## Adding a feature

New Swift files need no project edit. `Patchwork/` and `PatchworkUITests/` are
folder-synchronized groups (Xcode 16 or later): a file in them is compiled into
the app or its interface tests. Give every Swift file a unique name, because two
files with the same name in one target do not compile.

| What | Where |
| --- | --- |
| Requests, decoding, rules and anything else without SwiftUI or UIKit | `Patchwork/Core/<Feature>/` |
| View models and screens | `Patchwork/<Feature>/` |
| Tabs and app-wide screens | `Patchwork/Shell/` |
| Copy | `Patchwork/Localizable.xcstrings` |
| Unit tests | `Tests/` |
| Interface tests | `PatchworkUITests/` |

1. Put logic in `Core`. The app compiles these files itself, and `Package.swift`
   compiles the same files as `PatchworkCore`, so `swift test` reaches them
   without a simulator. Files in `Core` cannot use code outside it. Tests start
   with `@testable import PatchworkCore` and read shared fixtures as
   `Tests/ReadbackTests.swift` does.
2. Add copy to the catalog in both languages with a comment for translators,
   under a key such as `chat.emptyInbox`. Use the key in the view:
   `Text("chat.emptyInbox")`. A view model returns a `LocalizedStringKey`, not
   finished text, so that a language change takes effect at once.
   [iOS localization](../../docs/localization/ios.md) covers arguments, plurals,
   plain strings and permission reasons.
3. Read both languages, then run
   `python3 -B scripts/check_ios_localization.py --record-reviewed`. It sorts the
   catalog and updates `docs/localization/ios-review.json`. After merging main,
   run it again if either file changed on both sides.
4. Give controls an `accessibilityIdentifier`. In an interface test, start with
   `XCUIApplication.launched()` and use `app.reach("identifier")`, which scrolls
   to the element first. Cover the largest text size as
   `PatchworkUITests/LocalizationTests.swift` does.
5. Check the work, from the repository root on a Mac:

```sh
python3 -B scripts/check_ios_localization.py
swift test --package-path apps/ios --jobs 2
```

Then compile the app with the command above. CI runs all of this and the
interface tests for every branch that touches `apps/ios`. To run the interface
tests on a Mac, see
[the build notes](../../docs/operations/native-build-environment.md).

## Verification on 2026-11-15

The Mac workstation's Xcode 27.2 (27B52), Swift 6.4.2, simulator SDK 27.2: unsigned Debug app
and UI-test target plus the Staging app compiled successfully from a task-owned copy at
`~/Work/Builds/patchwork-wave2-9c67d399`. This is compilation only.
The same checks run from checkout in `.github/workflows/native-ios.yml`.

No iOS device host was available then, so the smoke test was compiled but not
run. Since 2026-12-23 CI runs it. For every branch that touches this app,
`native-ios.yml` picks the newest iPhone simulator on a clean GitHub macOS
runner, installs the Debug app there without signing and runs the interface
tests. The merge gate requires them to pass, and a skipped test counts as a
failure. The run log names the simulator and iOS version.

A person has not yet used the app on a simulator or a phone. To run the tests
on the Mac workstation, take a simulator with the shared device tools and pass
its UDID to the test command in
[the build notes](../../docs/operations/native-build-environment.md).

Native list/navigation accessibility follows [SwiftUI's built-in accessibility
behavior](https://developer.apple.com/documentation/SwiftUI/View-Accessibility);
physical-device, larger-text and screen-reader qualification remain future
acceptance work.

The shell declares the SwiftUI scene lifecycle explicitly and uses a named
light/dark accent. Source review caught both before release.

## Plain Swift tests

From the repository root on a Mac with Xcode installed, run
`swift test --package-path apps/ios --jobs 2`. The XCTest target compiles
the same `Patchwork/Core` files as the iOS app and reads JSON directly from
`packages/mobile-contracts/fixtures`. It needs no simulator or credentials.

The contract tests cover publication and connection states, nullable fields, authorization
errors and unknown states. A missing counterpart identifier must produce only
`TransportError.invalidResponse`. Keep private response bodies out of diagnostics.
