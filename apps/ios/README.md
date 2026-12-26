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
that screen is stored, and there is no directory or search. A shared link is
pasted into the field, or opens the group from outside once links are set up
([Notifications and links](#notifications-and-links)).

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
has no way to edit a group or a room. Each open room has its conversation, and so
does each waiting join request (see "Chat").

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
Owners and admins edit a claimed listing's name, hours, requirements, website
and phone, from the approved claim or the listing's page (#477). The editor
covers the tabs, so only its own button leaves it, and it asks first. A save
says when the listing was last changed: the server refuses one that is out of
date, and the editor keeps the text and shows what is published. What is typed
is not stored or sent later.

The same editor has the listing's services (#489): their details, requirements,
and weekly, overnight and closed hours in the service's own time zone, with
reconfirming and a preview drawn by the public listing's own views. Only what
the steward changed is written again, so whatever the app cannot read is sent
back as published, and a profile it cannot keep whole is not offered for
editing. A problem in the list leads to its entry, removing an entry that has
text asks first, and after a conflict each service that both sides changed is
taken whole from one of them.

The list of places has **Add a listing**, and the page of a listing that the
signed-in account published has **Edit listing** and **Delete listing** (#668).
A form covers the tabs like the listing editor. It publishes the position rounded
to about 1 km, never the phone's, and what is typed is only held in memory. A
publish that gets no answer is sent again with the same key, so it cannot create
a second listing. After the server has refused one, the next try gets a new key.

Browse reads the public API without a session (#260): requests, offers,
resources, volunteers and organizations, with search, ZIP or county, category,
status, demo or community data and pages. The ZIP and county points come from
the files in `packages/at-lexicons/src`, which the project bundles. Answers are
kept in Caches for at most 24 hours (20 lists of up to 256 KB, not backed up)
and shown, marked as a saved copy, when the server cannot be reached. Signing out,
closing the account and a new sign-in delete them.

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

Public resources have the same List and Map switch (#305), and Home links to the
map. It uses the same map view and network rules, and the Android app's rules for
[places](../../docs/operations/android-public-discovery.md#places).

- `/query/resource-map` answers with the approved public addresses in the view. The
  server alone decides which places have one. The app draws only the latest answer
  and never stores it. A new search, a failed read or leaving the map removes every
  circle, and coming back reads the places again.
- Places at one address open as a list of at most 20. Each is read again for its
  source and checks, and a place the server no longer has is left out.
- The page says how many places are in view and how many more match.
- **Search this area** searches the list around the middle of the map, rounded to
  about 1 km, as far as the corner of the view. The API searches up to 250 km, so
  the button is off for a wider view. A list found this way is not kept for offline
  use.
- Each read sends the edges of the view and the filters. The phone's position is
  not sent or drawn.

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
does not know is named when the search is opened. An alert appears in
[Notifications](#notifications-and-links).

An active connection in the inbox has its time window (#296), one for each
connection, with the Android app's rules: propose, accept, decline, replace or
cancel, and declining and cancelling ask first. Times are picked in the phone's
zone and sent with their offsets and that zone's name, and a window is shown
there and, when it differs, in the zone it was proposed in. The pickers work on
clock readings, so a time the clocks jump over is refused on screen and one that
happens twice has to be chosen. A change whose answer is lost repeats its key.
Drafts are in memory only, and there is no place, map or calendar entry.

Home has one "Support Patchwork" entry under the legal links, for everyone (#481).
It opens the website's `/support` page in the phone's browser; the app takes no
payment and shows no amounts, tiers or badge there (see
[Gifts in the apps](../../docs/operations/native-store-policy-assessment.md#gifts-in-the-apps)).
The button goes away only while `GET /support/tiers` says that giving is off.
"Your gifts" on the Account tab shows the member's own monthly and past gifts from
`GET /account/support`, held in memory only, and "Manage" opens the website's
Settings in the browser. The app calls neither `/support/checkout` nor
`/support/portal`.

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
`PATCHWORK_WEB_ORIGIN` are supplied. `PATCHWORK_PUSH_ENVIRONMENT` and
`PATCHWORK_LINK_HOST` are empty in every configuration
([Notifications and links](#notifications-and-links)). These are Xcode build settings, not secrets. No Apple team or signing credentials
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
   to the element first. Type with `app.type("text", into: "identifier")`. A test
   of a member's screen calls `server.skipConsent()` and then
   `app.signInAfresh(toSee:)`, which starts the app with the fixture server's
   member signed in. Only Debug builds have that shortcut. Open another screen with
   `app.tap("identifier", toSee: "next")`, because a slow simulator can lose a
   tap. `launched()` starts on the Browse tab; pass `tab: nil` for Home. Cover the
   largest text size as `PatchworkUITests/LocalizationTests.swift` does.
5. `Patchwork/PrivacyInfo.xcprivacy` is Apple's privacy manifest. When a feature
   sends the server something new, or uses a function that Apple asks apps to
   explain, update it and [the page about it](../../docs/product/ios-privacy-manifest.md).
6. Check the work, from the repository root on a Mac:

```sh
python3 -B scripts/check_ios_localization.py
python3 -B scripts/check_ios_privacy.py
swift test --package-path apps/ios --jobs 2
```

Then compile the app with the command above. CI runs all of this and the
interface tests for every branch that touches `apps/ios`. Seven Macs
share the interface tests; `scripts/interface_tests.py` deals them out in file
order, so a new test needs no entry anywhere.
A test that fails is tried once more, because a simulator there can stall for a minute;
the run then passes with a warning that names it.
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
- A text field reads its text from the model each time: `Binding { model.draft.name }`.
  With a copy taken in `body`, the field falls back to the text of the last redraw, and
  letters typed quickly are lost.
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
  the draft and the data export below, each in a `ProtectedFile`, and the saved lists
  of Browse, and the owner of the phone's push registration. The handle
  of an account created here is kept until its first sign-in.

## Notifications and links

"Notifications" in the Account tab lists the member's notifications, with filters for
unread, read and archived ones, and marks and archives them. The number on the tab is the
unread count; the app icon has none. From there "Email and phone notifications" adds, confirms
and removes an email address and turns notifications on for this phone.

### Where a path leads

`Core/Links/AppLinks.swift` is the only place that turns a path into a screen. It knows a
closed list. `packages/mobile-contracts/fixtures/app-links.json` has the same list for both
apps, and `LinksTests` runs every line of it.

- A link from outside opens a listing, a request or a group on the address in
  `PATCHWORK_WEB_ORIGIN`. It only opens the screen. Every other page of the website goes on to
  the browser.
- A tapped notification tells the app only its ID. The app looks it up in the signed-in
  member's own list and takes the screen from there. If it is not there, or was for another
  account, the app shows the list and says so.
- A target this version has no screen for is offered on the website.
- Someone who is signed out signs in first and then lands on the target. A group link for one
  member never opens for another. A listing or a request needs no sign-in.
- The app asks before it leaves a screen that may hold typed text. `.coveredInAppSwitcher()`
  and `AsksBeforeLeaving` tell it about such a screen, so put one of them on a new one.

In Debug builds two launch arguments stand in for iOS: `-PatchworkLink <URL>` and
`-PatchworkTappedNotification <ID>`.

### The two build settings

Push and website links need an app ID of a paid Apple developer account. There is none yet, so
both settings are empty in `Configuration/Notifications.xcconfig`. An unsigned build then has no
entitlements and needs nothing. Set both or neither; the build stops at half of it.

| Setting | Value |
| --- | --- |
| `PATCHWORK_PUSH_ENVIRONMENT` | `development` for a build that Xcode installs, `production` for TestFlight and the App Store. `Release` takes only `production`. The server calls the first one `sandbox` in `NOTIFICATION_APNS_ENVIRONMENT` |
| `PATCHWORK_LINK_HOST` | The host of `PATCHWORK_WEB_ORIGIN`, such as `patchwork.example`, in lower case and without a port |

With both, the build uses `Configuration/Patchwork.entitlements`. The build then needs a team and
a provisioning profile with Push Notifications and Associated Domains. The website's side is in
[App links](../../docs/operations/native-app-links.md).

### Notifications on the phone

`Core/Notifications/PushInstallation.swift` keeps which member turned notifications on, and the
random ID the server knows this phone by, in a Keychain item that stays on this phone. Its rules:

- Only the member's own press starts it. iOS asks for permission then, not before.
- Signing out, closing the account or signing in with another account ends it. The app tells iOS
  to stop, clears what is showing and forgets the member. That needs no answer from the server.
  Without an owner it tells iOS again at each start.
- At sign-out the app also asks the server to remove the phone, for at most five seconds.
  Sign-out goes on without an answer. The server removes the phone with the session too.
- The random ID stays until the server confirmed the removal. The next member who turns
  notifications on then replaces what the server still has for this phone.
- When the server refuses a session, nothing arrives until the same member signs in again. When
  a session just runs out after its hour, notifications go on, as the server intends. The
  sign-in form says so and has a button to stop them.
- The app registers again when its member is signed in at a start and when Apple gives it a new
  token. It never stores the token.
- "On" means registered. The app repeats what the server says about sending
  (`deliveryAvailable`) and never promises that a notification arrives.

Apple's calls promise less than these rules. Its documentation does not say that
`unregisterForRemoteNotifications` works offline or cancels the token, and
`removeAllDeliveredNotifications` returns before it is done. A message that is already on its way
can still appear.

The tests use a stand-in for the phone and never contact Apple. What only a real phone can show
is listed in [the steps for the beta](../../docs/notification-delivery.md#checking-iphones-in-the-beta).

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

An accepted answer points to the inbox, where the connection leads to its messages and
its meeting time. No route asks a suggested volunteer for help (#543).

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
"Exact-location exchange" opens [the screen for it](#exact-location).

A completed connection shows the person's own outcome, or the form for one (#297).
The form says first who can read it. What is typed stays in memory until the server
records it or the connection's screen closes. A safety flag shows the crisis lines.
The code is in `Core/Outcomes/` and `Outcomes/`.

## Exact location

The screen for an active connection leads to "Private exact-location exchange" (#285,
#286). It opens an encrypted connection to the other person, sends this person's position
over it after a separate press, and shows the other person's. [ADR-0007](../../docs/architecture/adr/0007-native-webrtc-and-relay.md)
has the rules and the reasons.

**Nobody can use it yet.** No server has a relay, so the app says that sharing is not
available. It never connects directly.

| Part | Place |
| --- | --- |
| Requests and strict reading of answers | `Core/Location/LocationAPI.swift` |
| One attempt, from the press to its end | `Core/Location/LocationAttempt.swift` |
| The one exchange a signed-in person can have | `Core/Location/LocationSharing.swift` |
| When a position may be sent | `Core/Location/PositionSharing.swift` |
| The phone's position | `Core/Location/PhonePositions.swift`, the only file that asks for the exact one |
| WebRTC | `Location/WebRtcPeer.swift`, the only file that imports it |
| Screen | `Location/LocationView.swift` |

- Both people press "Start private connection" within two minutes. The connection lasts
  five minutes at most, and an attempt gives up after 25 seconds without a connection.
- Stop, the end of the time, leaving the screen, the background, a locked phone, signing
  out, a block and a refusal from the server each end it. The app then closes the
  connection, forgets the proofs and tells the server. A lost connection does not come
  back; both people start again.
- Agreeing to the connection sends nothing. "Send my exact location" does, at most every
  10 seconds and 30 times in one connection. A position goes out only if the phone took it
  after the press, at most 10 seconds ago and to within 50 metres. The limits are the
  Android app's. After a minute without a good position, sending stops.
- iOS asks for location while the app is in use, and then for the exact location, each at
  most once for a press. `NSLocationDefaultAccuracyReduced` keeps the rest of the app
  approximate. The two reasons are in `Info.plist` and `InfoPlist.xcstrings`. With an
  approximate location the app sends nothing and says how to change it. Changing it in
  Settings puts the app in the background, which ends the connection.
- Every end takes the listener away from the phone and forgets both positions. "Stop
  sending" keeps the connection. What was sent stays on the other phone until the
  connection ends there.
- The other person's position is shown with its age, and marked as old after a minute. It
  has no map and cannot be selected or copied. While the screen is recorded or mirrored,
  the app hides the positions but goes on sending. It cannot prevent a screenshot.
- `Member` holds the exchange, so signing out and a block end it without waiting for the
  screen. The message to the server uses the session there was at that moment and is sent
  once. If it gets lost, the server ends the exchange after five minutes at most.
- Everything is in memory only. The types that hold secrets are `Unprinted`, and
  `node scripts/check-exact-location-absence.mjs` refuses code in these folders that logs,
  stores or passes on anything.
- `WebRTC/Package.swift` pins the exact file and its checksum. To raise the version, change
  both, and renew `Location/webrtc.txt` as below.

`Location/webrtc.txt` holds WebRTC's license, its patent grant and the licenses of the
code built into the framework. `LicensesTests` fails when it, or the name on the About
screen, is for another version than the pinned one, and when the app has a package with
no license there. The publisher ships only WebRTC's own license, so renew the file by
hand:

1. The release notes of `stasel/WebRTC` name the WebRTC commit. Take `LICENSE`,
   `PATENTS` and the `LICENSE` files under `modules/third_party/` and
   `common_audio/third_party/` at that commit.
2. `tools_webrtc/libs/generate_licenses.py` there names the license file of each
   third-party library. `DEPS` names the repository and revision of each folder; a
   folder without its own entry comes from `src/third_party`.
3. Check what is in the new framework with the release's `dSYM` archive:
   `dwarfdump --debug-info --recurse-depth=0` lists every compiled source file. The
   script does not name everything, for example `utf8_range` and `rustc-demangle`.
4. Add the `PATENTS` files of libvpx, libyuv and libaom. The Alliance for Open Media
   Patent License (libaom) has to come with every binary that contains its codec.
5. Keep one `# name` paragraph before each text. Change the version in the first two
   paragraphs, and `licenses.webRtc` in the string catalog.

The package tests use a fake connection and a fake position, and need no WebRTC. To connect two real ends inside
one Mac process and see whether the library writes anything to a log, run
(it downloads 46 MB the first time):

```sh
PATCHWORK_WEBRTC=1 swift test --package-path apps/ios --filter WebRtcPeerTests
```

CI does not run these.

## Chat

One screen shows all three kinds of conversation (#276, #281). The code is in
`Core/Chat/` and `Chat/`.

| Conversation | Opened from | Read by |
| --- | --- | --- |
| Two people of a connection | The active connection | Those two |
| A group's room | The group's rooms and members screen | Every member of the group, later ones too |
| A request to join a group | The request: the applicant's on the Groups screen, others' on the group's screen | The applicant, the owner and current moderators |

A new-message entry in the inbox opens any of them. The button for a request's
conversation appears only where the server named one, and someone who may not read it
is told the same as for any other conversation that is not available. In a room or a
request, each message is signed with its author's handle, or says "Account" and a short
identifier when the server knows no handle.

The server can read messages; they are not end-to-end encrypted, and the screen says
so. The app holds the messages and the unsent text in memory only. Nothing is queued
or written to disk. Another tab or app keeps them, and the screen reads again when it
comes back. Closing the screen, signing out or switching accounts forgets them. So
does a read or a change that the server refuses: a block, a closed connection or
room, a decided or expired request, a lost role or membership, a deactivated account. The screen is covered in the app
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
new text was not sent. Closing the screen forgets the key with the text.

People remove their own messages, for 24 hours after sending, and report other
people's. A report names the message and does not carry its text.

## Export and closing the account

"Account privacy" in the Account tab exports the person's data and deactivates or
deletes the account (#302). The rules are in `Core/Privacy`.

The export is read into memory and checked to be this person's. The share sheet needs
a file, so one is written with complete file protection to a temporary folder that
backups leave out. It is deleted when sharing ends, is cancelled or fails, when the
screen closes, when the session ends and at the next start. The clipboard is not
offered. What the chosen app does with its copy is out of this app's control.

Before the question, the screen says what Patchwork removes, what it keeps and for how
long, and that the AT Protocol account stays. Deleting also needs a switch to be turned
on, and a sign-in from the last five minutes.

The session is marked before the request leaves. Without a clear answer the app says
that the account may or may not be closed, and offers to check or to send the same
request again with the same key. A session that still works shows that the account is
open and removes the mark. If the marked session ends instead, the app deletes
everything of this person and says that the closure was not confirmed.

## Private files

A post's screen in "My requests and offers" leads to its private attachments (#280),
and the verification form to evidence files (#479): images and PDFs that the server
scans before anyone can open them. Both use one screen and one upload queue, in
`Core/Attachments/` and `Attachments/`, and the rules are the Android app's.

| Rule | How |
| --- | --- |
| Choosing | The system's photo picker and file importer, so there is no permission. Evidence can also be photographed |
| Checked before anything is sent | Kind by the first bytes, never the name; 10 MB; 40 million pixels; no encrypted PDF |
| Where it was taken | Removed from JPEG, PNG, WebP and GIF before sending, with other notes; the pixels are not re-encoded. A PDF is sent as it is |
| Camera | Only for evidence, and asked for only when **Take a photo** is chosen. The photo is redrawn in memory, at most 4,096 pixels a side, and is not added to the photo library |
| Five files a post | Only the apps have this limit. The server limits the account to 25 files and 50 MB |
| Opening | Only a ready file, with a new short-lived address each time, read from this app's own server |
| On the phone | Nothing is written: chosen, sent and opened files stay in memory and go with the screen. The temporary directory is emptied of what a system picker may leave, after a choice, on leaving the screen and at launch |

The server takes no idempotency key for files. After an upload without an answer, the
app asks the list whether the file arrived, and if not, sends it again under the same
permission. Nothing is shown as uploaded or deleted until the server says so. The
files screen and the open file are covered in the app switcher.

Interface tests name a file with `-PatchworkChosenFile`, which **Choose a PDF or
image file** then takes in a development build instead of opening the importer.

## Verification

"Verification" on the Account tab (#479) applies for yourself, an organization or one
of its listings, shows each application's status and expiry, renews, appeals, and asks
for an exact address to be shown. The code is in `Core/Verification/` and
`Verification/`.

| Rule | How |
| --- | --- |
| Who is offered what | An organization needs its owner or admin. A listing needs an active stewardship: an owner or admin for any of them, a steward for their own. The server decides every request |
| Evidence | A file can be chosen only when the server says it passed the scan |
| Reasons | The server does not say why an application was decided. The answer to an appeal and the review reason of an address request are shown |
| A lost answer | Sending the same thing again carries the same key. A refused request is never shown as sent |
| The exact address | Warned about before sending, held in memory only, cleared when sent or when the screen is left, and never read back from the server's answer |
| A photo lost to the system | The camera writes down only that it was open. If the app starts again with that note, the screen says the photo was not kept |

A simulator has no camera. Interface tests name a refusal with
`-PatchworkCameraProblem denied`, which a development build shows in its place.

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

## Moderation

"Moderation" is in the Account tab for moderators and admins, by the role in the server's
session answer (#473). It holds the queue, one case with its actions and audit trail, and
the pause. The server checks every action. The code is in `Core/Moderation/` and
`Moderation/`. Nothing from these screens is stored, and the app switcher covers them.

`Core/Review/` and `Review/` hold what other review screens can use:

- `UnlockGate` asks for the phone's unlock if the last one is more than five minutes old.
  A phone without a passcode cannot decide.
- `ReviewQuestion` is the confirmation. It says what the action does.
- `DecisionNotice`, shown by `ReviewOutcome`, says what became of a decision, also when someone else decided first or
  the answer was lost. After a lost answer the app reads the case and looks for its own
  key in the audit trail. It says "recorded" only when the server did.

The pause screen always shows a fresh reading of the server's state. After it,
`ServiceMonitor` asks again too.

Interface tests start with `-PatchworkUnlock passes`, because they cannot unlock a phone.
Release builds do not have that option.

## Reviewing verification and exact addresses

"Verification review" is on the "Moderation" screen (#491). It lists applications and
approvals that end within 30 days, appeals, and requests to show an exact address. One case
is open at a time and nothing opens the next one. The code is in `Core/EvidenceReview/` and
`EvidenceReview/`. It uses `UnlockGate` and `ReviewQuestion` from moderation.

- An exact address is read only for the request that is open. The lists do not hold it, and
  none of these types prints itself.
- A file can be opened once its safety check has passed. Each opening asks the server for a
  new short-lived address. The file stays in memory and goes when it is closed, when the case
  closes and when the app goes to the background. There is no button that exports it.
- A decision reads the case again before the question, and sends the case as it was seen
  (`expectedUpdatedAt`, `expectedStatus`). The server refuses one that is out of date. It
  needs the API change in [#639](https://github.com/subculture-collective/patchwork/pull/639):
  without it the server rejects these fields.
- After a lost answer, a decision about a case can be sent again with the same key. A decision
  about a file cannot: the app reads the case and says what it can tell.

## Listing review

"Listing review" is the second row for the same roles (#483). It holds corrections, claims
to a listing, service details that were copied from providers' websites, and changes from
public sources. The code is in `Core/ListingReview/` and `ListingReview/`, and uses the
parts above.

`ReviewItemModel` holds one open item and decides one thing at a time. Before it asks for a
confirmation it reads the item again, because the server does not notice every change: it
compares the revision of a correction and of a fact, but only the status of a claim. An item
that changed must be read before it can be decided. After a decision nothing opens by itself,
and the list keeps its place.

A claim's evidence is private. The list drops it, the open claim keeps it in memory, and it
goes when that screen closes. `Unprinted` types and an empty `customMirror` keep all of this
out of logs.

After a lost answer the app reads the item and compares it with the decision. A correction
that left the list may have been decided by someone else, and no route says by whom. The app
then says that it cannot tell.

Changes from public sources (#495) are the fourth list. `SourceReview` holds one change, with
the listing's source data and what the source says now. Thousands can wait, so the list shows
one page of 50. When the app looks for one change again, it starts at the page it was on and
stops where the change would have been. Applying is offered only when `contact` is not empty:
the change touches the phone number and website alone, and the app can show every value. The
server's fields, kinds and reasons that this version does not know are shown as they came. A
change that no longer fits the listing is refused by the server. It stays in the list, the
app reads it again and keeps the written reason.

## Invitations, provider links and donations

`Core/AdminTools/` and `AdminTools/` hold the other tools of the web's administrators (#497).
One `AdminToolModel` serves all three lists, with the unlock, the confirmation and the memory
rules of the moderators' screens.

- Signup invitations are offered to `admin` and `super_admin`. Donations and the link for a
  provider are offered to moderators as well. The link is on the page of a listing that no
  organization manages, and is read only after it is opened.
- The server shows a new address once. The app holds it in memory, and drops it when the
  screen closes, the person signs out, or its entry in the list no longer works. It leaves the
  app only through the Copy and Share buttons. A copy stays on this phone and iOS removes it
  after 10 minutes. The address is shared as text, because iOS opens a URL to make a preview.
  The app sends nothing to a provider.
- None of these routes replays a change by its key. A second request to make an address makes a
  second one, so the app never sends one again by itself. After a lost answer it reads the
  list, marks new entries, and says that the address is lost.
- The server accepts a second suspension but keeps the first reason and records nothing. The
  app sees that from the reason in the answer and says so.
- Opening a decision about donations reads the number of monthly gifts again. The request names
  no version, so the server cannot notice a change made after that.
- `PAYMENTS_UNAVAILABLE` and `SIGNUP_INVITATIONS_UNAVAILABLE` mean that the server runs without
  the service. That is not shown as an empty list.

## Drafts of requests and offers

The draft holds the text and choices on the form, never a position or an attachment.

| Rule | How |
| --- | --- |
| Encrypted, unreadable while the phone is locked | iOS "complete" file protection. It needs a passcode on the phone |
| Not in backups | Its directory, `member-post-draft-v1` in Application Support, is marked as excluded |
| One account | The owner is inside the record. Only the account that last signed in can read or write it |
| Seven days after the last change | Deleted at launch, on return to the app, or on the next read. The app must run for this |
| Sign-out, closing the account, another account, a refusal with `ACCOUNT_DEACTIVATED` | `NativeAuth` deletes it. Deleting works while the phone is locked |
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
