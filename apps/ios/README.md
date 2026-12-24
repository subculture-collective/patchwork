# Native iOS shell

SwiftUI phone shell for #249, iOS deployment target 17.0. Home, Browse, Account and
Settings use native tabs, lists and navigation, system text sizes and light/dark
colors. All copy is in one string catalog in English and Spanish, and Settings
has the language choice; see [iOS localization](../../docs/localization/ios.md).
The Account tab creates accounts and signs people in; see
[iOS sign-in](../../docs/operations/ios-native-auth.md). No member change is
simulated by this shell.

Home is the first screen (#485), as on the web: 911, 988 and 211, what is listed
near a ZIP, the main ways in, and Terms, Privacy, Community guidelines and the
support contact. The numbers and links are part of the app, so they need no
account or connection; the numbers are on Browse too. Until a ZIP is chosen, Home
shows downtown Chicago and says so. It never asks for the phone's position, and
the chosen ZIP is kept in memory only. Its links open a search or a card on Browse,
or a member's screen on Account, which asks for a sign-in first. The policy pages
are those of `PATCHWORK_WEB_ORIGIN`.

Signed in, the Account tab opens Groups (#269): the person's groups with their
role, leaving one, accepting or declining an invitation with its token, join
requests, and applying through a pasted public group link or ID. Nothing on
that screen is stored, and there is no directory or search. The app has no
universal links, so a shared link is pasted into the field.

An active group opens its rooms and members. Its owner and moderators invite
someone by handle, share the new invitation's token, revoke invitations, decide
join requests and remove members. The owner also changes roles and hands the
group over. Role changes, removals, revocations and handovers ask first. The
server's role for this group only decides which buttons are drawn, and every
change is checked there and read back. The token is shown once, and requests
and tokens are only held in memory.

Groups are created on the Groups screen (#278), private unless the person chooses
public, and only the owner is offered closing one. On a group's own screen its
owner and moderators create and close rooms. A group or room can be linked only
to a request from the server's list, under a note that every member must be
authorized for it. Closing asks first, because it cannot be undone. The server
has no way to edit a group or a room, and room conversations are not here.

The Account tab also opens Organizations (#465): the person's organizations,
creating one, joining one with an invitation token, and for owners and admins the member list
with roles, removal and invitations. Searching and public profiles are on the
Browse tab. The app offers only what the person's current role allows and reads
the server again after every change or refusal. A new invitation token is shown
once, can be copied only to this phone's clipboard and is not stored.

A public listing's page claims it for an organization the person runs (#467),
and shows the person's own claim with the reviewer's reason. The Account tab's
Listings and claims lists what an organization looks after and when each must be
reconfirmed, reconfirms them and, for owners and admins, assigns them. The
evidence in a claim is held only until it is sent: the app does not read it back.
Editing a listing is on the web.

Browse reads the public API without a session (#260): requests, offers,
resources, volunteers and organizations, with search, ZIP or county, category,
status, demo or community data and pages. The ZIP and county points come from
the files in `packages/at-lexicons/src`, which the project bundles. Answers are
kept in Caches for at most 24 hours (20 lists of up to 256 KB, not backed up)
and shown, marked as a saved copy, when the server cannot be reached.

Filters and area search (#475) follow the web app: service, program, libraries
and distance for resources, urgency and age for requests and offers, with each
active filter removable. The server matches everyday words; the app has no word
list. The app asks for the location permission only when the person presses
**Use my location**, and takes one approximate reading, rounded to two decimals.
It stays in memory for that search and its pages. It is not logged, saved or
used as a cache key, and a list found with it is not kept for offline use. A ZIP
or county, **Clear area**, another listing type or a day drops it. To test a
refusal without the system's dialog, start a Debug build with
`-PatchworkLocationProblem denied` (or `restricted`, `off`, `unavailable`,
`timedOut`).

Requests and offers can also be shown on a map (#292), with the list's filters.
The rules are the Android app's; see
[the map](../../docs/operations/android-public-discovery.md#the-map). States open
their counties, a county opens its ZIPs, and a ZIP filters the list. The buttons
under the map do the same as a tap. What is different here:

- MapLibre 7.1.0 draws the map, pinned to that exact version in the Xcode
  project. [ADR-0006](../../docs/architecture/adr/0006-native-map-rendering.md) has
  the reasons and the measurements. The styles, letters and licenses are
  copied from `packages/mobile-map`.
- The SDK's requests go through `MapRequests`, a `URLProtocol`. It allows only the
  archive and the boundary files, sends `User-Agent: Patchwork` and no cookies,
  follows no redirects, and stops an archive answer that is not a byte range.
- The SDK keeps up to 50 MB of the map in Application Support, not backed up. The
  app itself stores nothing about the map.
- There are no saved searches in this app yet, so only a search by the phone's
  position brings up the note that the map shows every area.
- **About Patchwork** opens the licenses of the map software and data.

The interface tests start a Debug build with `-PatchworkWebOrigin` and
`-PatchworkAPIBaseURL`, both on their own loopback server.

A public resource has a page of its own (#463), read from
`/query/directory-resource` each time it opens and never saved, so an address
is only what the server sends then. It has call, website and Apple Maps
directions buttons, share and print.

A listing with a published address plans the trip there (#493), by transit or on
foot, in Chicago time, as on the web and Android. The position is read as for a
search near you, only when the person presses the button. It is sent in that one
anonymous request and is not kept: the screen holds the chosen options and the
trips found. The app switcher covers the trips. A listing outside the planner's
area offers only directions, and its position is not asked for. To stand in a
position, start a Debug build with `-PatchworkPosition 41.88,-87.63`.

Anyone can report a mistake in a listing from its page (#471) and follow the
report with its receipt, on the listing or from the Account tab. A signed-in
member also finds their reports there. The receipt works like a password: the
app makes it, uses it as the report's idempotency key, and keeps it in memory
only, as Android does. `Core/Corrections/` holds the requests and rules.

It also shows each service's hours, closures, next opening, published facts and
their sources (#469), with times in the place's time zone. The rules are
`Core/Listing/ServiceProfile.swift`, and the shared table
`service-details-cases.json` holds them to the web app's results. The
eligibility answers stay in the screen's memory: they are not stored, sent or
printed.

A listing and a search for public resources have a Save button (#487). A
visitor who presses it is told why saving needs an account and can sign in
there. "Saved items" on the Account tab lists both, opens them, removes them and
turns daily alerts on or off; `Core/Saved/` holds the requests and rules. The
lists are read from the server and held only in memory, and the app switcher
covers them. A saved search keeps a ZIP, or a point rounded to about 1 km: a
county's, or, as on the web, the approximate position the person searched near,
which the screen says before they save. A search around a saved point is never
written to the saved copies on the phone. A filter saved on the web that the app
does not know is named when the search is opened. The app sends no phone
notification for alerts yet (#295).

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
`PATCHWORK_API_BASE_URL` for a real staging environment. Shared listing links
use the web app's origin, `PATCHWORK_WEB_ORIGIN`: `http://127.0.0.1:5173` for
`Debug` and `https://staging.patchwork.invalid` for `Staging`. `Release` has no
identity, API or web defaults and fails validation unless an explicit owned
`PATCHWORK_BUNDLE_ID` and HTTPS `PATCHWORK_API_BASE_URL` and
`PATCHWORK_WEB_ORIGIN` are supplied. These are Xcode build settings, not secrets. No Apple team or signing credentials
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
   to the element first. Open another screen with
   `app.tap("identifier", toSee: "next")`, because a slow simulator can lose a
   tap. `launched()` starts on the Browse tab; pass `tab: nil` for Home. Cover the
   largest text size as `PatchworkUITests/LocalizationTests.swift` does.
5. Check the work, from the repository root on a Mac:

```sh
python3 -B scripts/check_ios_localization.py
swift test --package-path apps/ios --jobs 2
```

Then compile the app with the command above. CI runs all of this and the
interface tests for every branch that touches `apps/ios`. Three Macs
share the interface tests; `scripts/interface_tests.py` deals them out in file
order, so a new test needs no entry anywhere.
To compile a pushed branch without waiting for them, run
`gh workflow run native-ios.yml --ref <branch> -f compile_only=true`. To run the interface
tests on a Mac, see
[the build notes](../../docs/operations/native-build-environment.md).

## Adding a screen for members

`NativeAuth` in `Patchwork/Core/Auth/` holds the session. Views read it with
`@Environment(NativeAuth.self) private var auth`.

- Link a member screen from `Shell/AccountView.swift` and give it that view's
  `member`. When the session ends, cannot be checked or becomes another person's,
  that view closes every member screen, so nothing the last person loaded or typed
  can stay on screen. A sheet opened elsewhere needs `.id(ObjectIdentifier(member))`
  itself, as in `Posting/AskNeighbors.swift`.
- Put `.coveredInAppSwitcher()` on a screen that shows private text or a code, so
  the picture in the app switcher does not show it.
- Make requests with `member.api`: `get(_:query:)`, and `send(_:_:body:idempotencyKey:)`
  for changes. Keep the key while a person retries the same change, and use a new
  one for a new change.
- Requests throw `RequestFailure` with the server's stable `code`, or `OFFLINE`,
  `INVALID_RESPONSE` or `REQUEST_FAILED`. Match on the code and never show or log
  anything else from the server. `CancellationError` means that the screen closed.
- Do not handle an ended session or a new policy version. The client makes the app
  check the session, and the Account tab then says what happened.
- Anything a feature stores for one account must be deleted on sign-out and when
  another account signs in. `NativeAuth` tells its `AccountData` when. Today that is
  the draft below, in a `ProtectedFile`. The handle of an account created here is
  kept until its first sign-in.

## Requests and offers

"Write a request or offer" in the Account tab keeps one draft for the signed-in
account (#262) and publishes it (#265). "My requests and offers" edits, closes and
deletes published posts. A public resource listing can start a draft from its name,
category and the searched ZIP ("Ask the community for help").

A post is public. It carries a ZIP or a county, never a position. Accessibility tags
and the time window stay on the phone. Publishing happens only when the person presses
the button; nothing is queued or sent later. The draft is deleted only after the server
confirms the post.

Each try carries an idempotency key that is saved with the draft before anything is
sent. When no answer comes back, publishing the same content again repeats the key and
the time, so the server creates one post. Changed content gets a new key, and the
screen says that the earlier post may already be public.

## Offers and asks

A request or offer in Browse has "Offer help" or "Ask for this". "Offers and asks" in
the Account tab lists the member's posts that have answers or places, and the answers
the member sent. "My requests and offers" leads to the same screen for one post. There
the owner accepts or declines, sets the places for a pickup, closes it and sees
suggested helpers. The code is in `Core/Offers/` and `Offers/`.

After each change the app reads the member's list and the post again, and says a change
was made only when that read or the server's answer shows it. When no answer comes
back, trying the same change again on that screen repeats its idempotency key. Leaving
the screen forgets the key, and the note.

An accepted answer points to the inbox, where the connection leads to its messages.
Meeting times are not in the app. No route asks a suggested volunteer for help (#543).

## Inbox

"Inbox" in the Account tab lists the accepted connections and the newest 100 activity
entries, all of them or only the unread ones. An entry leads to its post, its
connection, the groups or the organizations, or says that the website has it. It is
marked as read only when the person presses "Mark read". The code is in `Core/Inbox/`
and `Inbox/`.

While the inbox or a connection is in front, the app reads again every 30 seconds, 20
times, and then waits for "Refresh". It stops when the screen is left or the app leaves
the foreground. A read that fails or is refused clears what was shown.

The two people complete or cancel a connection, after a question. The app asks the
server first whether the connection is still active, and afterwards it says what the
server shows. When no answer comes back, trying again repeats the idempotency key.
Meeting times and the exact location are not in the app. Each can add its own section
to `Inbox/ConnectionView.swift`.

A completed connection shows the person's own outcome, or the form for one (#297).
The form says first who can read it. What is typed stays in memory until the server
records it or the connection's screen closes. A safety flag shows the crisis lines.
The code is in `Core/Outcomes/` and `Outcomes/`.

## Chat

"Open messages" on an active connection, or a new-message entry in the inbox, opens the
conversation of its two people. The code is in `Core/Chat/` and `Chat/`. Rooms and join
requests are not here yet.

The server can read messages; they are not end-to-end encrypted, and the screen says
so. The app holds the messages and the unsent text in memory only. Nothing is queued
or written to disk. Leaving the screen, switching tabs, signing out or switching
accounts forgets them. So does a read or a change that the server refuses: a block, a
closed or ended connection, a deactivated account. The screen is covered in the app
switcher, and these values print nothing in a log or a dump. When the server cannot
be reached, the messages stay and the screen says they may be out of date.

While the screen is in front it reads every 10 seconds for 10 minutes, then waits for
"Refresh". A read covers every message on screen, not only the newest page, so a
removed message loses its text however old it is and no gap can open. A history of
more than 100 messages takes several requests, so it is read less often.

A message counts as read after its end stayed on screen for two seconds, and never
past an unread message that was not on screen.

A send that gets no answer is retried with the same key, so it is stored once. If the
text was changed in the meantime and the first try had arrived, the screen says the
new text was not sent. Leaving the screen forgets the key with the text.

People remove their own messages, for 24 hours after sending, and report the other
person's. A report names the message and does not carry its text.

## Safety

A post, a volunteer profile and a connection have a button to report the record, and
one to block the person. Blocking is also in a connection chat and in a group's member
list (#284). "Safety" in the Account tab says where these are and whether Patchwork is
paused. The code is in `Core/Safety/` and `Safety/`.

The question says first what a block does, that it lasts a year, and that no one can
list or undo blocks yet (#577). What is typed in a report stays in memory until the
server records it or the question closes. The app switcher covers it.

After a block, or a try that got no answer, `NativeAuth` replaces the `Member`. That
closes every member screen, as a sign-out does, and each reads again when it is opened.
`SafetyModel` moves to the new `Member`, so the question stays and says how it went. It
is shown above the tabs. A sheet that contains one of these buttons needs
`.safetyQuestions(.sheet)`, because the app cannot open a question behind it.

A try without an answer may have arrived. The app says so, locks the words and repeats
the key. For a block it keeps the key until sign-out, also when the question is closed.

`ServiceMonitor` reads `GET /status` without a session at launch, on return to the app
and after a change was refused because of a pause. A pause, or an answer it cannot read,
is shown above every tab until the server says otherwise. During a pause a post can be
written but not published. New policies are announced above the other tabs, and the
Account tab asks for them.

## Drafts of requests and offers

The draft holds the text and choices on the form, never a position or an attachment.

| Rule | How |
| --- | --- |
| Encrypted, unreadable while the phone is locked | iOS "complete" file protection. It needs a passcode on the phone |
| Not in backups | Its directory, `member-post-draft-v1` in Application Support, is marked as excluded |
| One account | The owner is inside the record. Only the account that last signed in can read or write it |
| Seven days after the last change | Deleted at launch, on return to the app, or on the next read. The app must run for this |
| Sign-out, another account, a refusal with `ACCOUNT_DEACTIVATED` | `NativeAuth` deletes it. Deleting works while the phone is locked |
| Storage that cannot be read now | The form stays closed and nothing is written, so the draft is neither shown as missing nor replaced |

A session that only ends keeps the draft for the same account. The server reports an
account that was deactivated elsewhere as an ended session, so that draft stays,
hidden, until it expires, someone signs in, or a sign-in is refused because the
account is deactivated. Text is saved 0.8 seconds after a change, on leaving the
screen and on leaving the app. The screen is covered while the app is not active, so
the picture in the app switcher does not show the text.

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
