# Native Android shell

Independent Kotlin/Compose phone shell for #250, minimum API 29 and target API
36. It uses native Material navigation, system text sizing, light/dark colors
and external English/Spanish XML resources. The directory includes anonymous public
discovery; Account provides native sign-in and the screens that need it; Settings
holds the language choice. The first tab opens on the home screen (#486): the crisis
lines bundled with the app, listings near a ZIP and the ways in. The public directory
is one step in from there. Every tab links to About, and Android back dismisses it.

Settings includes a persisted system-default/English/Spanish language choice.
See [Android localization](../../docs/localization/android.md) for native
resource validation, translator export/import and large-text pseudolocale tests.

The directory includes anonymous public discovery and its bounded cache for #261.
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

## Requests and offers

"Write a request or offer" in the Account tab keeps one draft for the signed-in
account. The draft is encrypted under its own Keystore key, in the no-backup
folder, and holds the text and choices on the form, plus the publishing key below.
It is deleted once the server confirms the post, seven days after its last change,
on sign-out, on deactivation and when a different account signs in. A session that
ends or is refused keeps it for the same account.

Only the publish button sends a post. Before sending, the app saves an idempotency
key, the time and a digest of the post in the draft's file. If no answer comes back,
the app says that the post may already be public, also after a restart. Publishing
the same text again repeats the same request, so it cannot post twice. Publishing
changed text uses a new key. The key goes away with the draft, or when the server
refuses the post.

"Ask the community for help" on a listing opens the same form, filled in. That text
stays in memory until its writer is signed in, and only then becomes the draft. It
never replaces a draft without asking.

"My requests and offers" lists the member's posts and edits, closes and deletes them.
Every change names the version on screen, and the app reads the post again after
each answer. Closing marks the post resolved in Patchwork and then updates the public
copy, as the web page does. Edits and the keys for these changes are in memory only.

## Maps

Requests and offers in the directory have a List and Map switch (#293). The map
counts them by state, county and ZIP, and choosing a ZIP filters the list. See
[Android public discovery](../../docs/operations/android-public-discovery.md#the-map).
It uses MapLibre Native with the styles in
[`packages/mobile-map`](../../packages/mobile-map/README.md). About lists the licenses.

Public resources have the same switch (#307). Their map shows approved public
addresses and the places at them, and Home links to it.

`MapJourneyTest` and `PlaceMapJourneyTest` serve a small archive to the map in
byte ranges. That file, `src/androidTest/assets/map-test/chicago.pmtiles`, has land,
water, borders and place names for zoom 0 to 7 around Chicago, cut from a Protomaps
build (© OpenStreetMap contributors, ODbL). The tests look for the numbers and
circles in the drawn pixels, so they need an emulator that draws map text: start it
with `-gpu swangle_indirect`, as CI does.

## Inbox

"Inbox" in the Account tab lists accepted connections and recent activity. The
server sends the newest 100 items and has no way to ask for older ones. An item is
marked read only when the member asks. Items open the post, the connection, its
messages, groups or organizations; offers are still answered and decided on the offers screen.

While the screen is in front, it reads again every 30 seconds, 20 times, then says
that it stopped. "Refresh" or coming back to the screen starts over. Nothing runs
in the background. A read that fails clears what was on screen.

Completing or cancelling a connection asks for confirmation, reads the connection
from the server first and reads everything again afterwards. A retry repeats its
idempotency key.

## Chat

There are three kinds of conversation, on one screen:

| Kind | Opened from | Who can read it |
| --- | --- | --- |
| Accepted connection | the connection in the inbox | the two people |
| Group room | the room in "Groups" | every member, including people who join later |
| Request to join a group | the applicant's own request, or the group's list of requests | the applicant, the owner and the moderators |

An inbox item about a message opens all three. `ChatTarget` says which conversation
to open, and `ChatKind` lists the kinds the app knows. It opens no other kind.

A shared conversation names the author of each message. "Read by everyone" appears
when everyone the message was delivered to has read it. The conversation about a
request ends when the request is approved, declined or withdrawn, or expires.

Messages are in memory only while their screen is up. The window is protected from
screenshots and the recent-apps preview for that time. The server checks access on
every request. When it refuses one, the messages and the unsent text go at once and
the screen says only that the conversation is not available. The reason can be an
ended connection, a decided request, a closed room or group, a lost role or
membership, a block, or an account that was closed or is under review. When the
server cannot be reached, the messages stay and the screen says that they may be out
of date.

While the conversation is in front, it reads again every 10 seconds, 60 times, then
says that it stopped. A refresh does not move the reader. Older messages load when
asked for. A message counts as read after two seconds with its end on screen, and
only when no unread message before it was skipped.

Unsent text stays in memory until the server accepts it, the conversation closes or
the member signs out. A message keeps its idempotency key until the server gives a
clear answer, even if the words change in between. Nothing is queued or sent again
by itself. Removing works on the member's own messages. A report names the message
and does not copy its text.

## Time windows

An active connection in the inbox has its time window: one for each connection, as
on the web scheduling page. The member proposes it, answers it, proposes a
replacement or cancels a confirmed one. The server allows nothing further once a
window is declined, cancelled or expired, so declining and cancelling ask first.

Times are picked in the phone's time zone and sent with their offsets and that
zone's name. A draft keeps the zone it was picked in when the phone moves. A time
the clocks jump over is refused on screen, and one that happens twice has to be
chosen. A window is shown in the phone's zone and, when it differs, in the zone it
was proposed in. There is no place, map or calendar entry.

A change whose answer is lost repeats its idempotency key when pressed again, and
a later read says whether it arrived. Drafts are in memory only.

## Exact-location sharing

`location/` opens and ends the connection for sharing an exact location, by
[ADR-0007](../../docs/architecture/adr/0007-native-webrtc-and-relay.md), and sends the
phone's position over it. It is reached from an active connection in the inbox.

It is not usable yet. No environment has a relay, so the server refuses every start
and the screen says that sharing is not available.

| File | What it does |
| --- | --- |
| `LocationAttempt.kt` | The rules for one attempt, without WebRTC or Android |
| `PositionSharing.kt` | The rules for sending the person's own position, with their limits |
| `PhonePositions.kt` | The phone's position, from Android's own `LocationManager` |
| `LocationApi.kt` | The four calls to the server |
| `WebRtcPeer.kt` | The only file that knows the WebRTC library |
| `LocationPanel.kt`, `LocationViewModel.kt` | The screen |

- Each press on the start button is one agreement and one attempt. An attempt that has
  ended stays ended, so an answer that arrives late can do nothing.
- A connection is made only when the server names a relay and says to use nothing
  else. The app sends no network address except the relay's.
- Leaving the screen, the background and the lock screen end the sharing. Turning the
  phone does not, and it starts nothing.
- Time runs from the server's times and a clock that nobody can set.
- Everything is in memory. The classes that hold secrets are not data classes, because
  those print their fields. `node scripts/check-exact-location-absence.mjs` fails when
  this package gets a way to store or log something, or when another one uses it.
- The library writes shortened network addresses to the phone's log, and the app cannot stop that
  ([#599](https://github.com/subculture-collective/patchwork/issues/599)). Full addresses, session
  descriptions and messages must not appear there; `LocationJourneyTest` checks it.

Sending the person's own position:

- It starts with its own press on the confirmed connection, and only that press asks for
  the precise permission. Search and travel ask for the approximate one. There is no
  background permission, service or notification.
- With the approximate permission or none, nothing is sent and the screen says why. The
  permission is checked again for every position and every second.
- A position is sent when it was taken after the press, is at most 10 seconds old by the
  phone's monotonic clock, and is accurate to 50 metres or better. The other person is not
  told the accuracy, because the message has no field for it.
- At most one position every 10 seconds goes out, and at most 30 on one connection. After
  60 seconds without a good one, the phone stops looking. The connection stays open.
- Whether the connection may still carry a position is checked when it is sent. Whatever
  ends the attempt first takes the listener away from the phone.
- The app does not keep the person's own position, only when the last one was sent and how
  accurate it was. The other person's is marked as old after a minute.
- The button that opens the phone's settings calls `ui/AppSettings.kt`, which takes no
  argument, so this package still has no `Intent`. Going to the settings ends the sharing.

`LocationAttemptTest` and `PositionSharingTest` cover the rules with a clock and a
position set by hand. `LocationJourneyTest` covers the screen, and connects two real peers
inside one process without a relay. `PhonePositionsTest` checks on the emulator's location
service that the listener is really taken away.
No test uses a relay, two phones or two networks.

## Giving

Home has one "Support Patchwork" entry under the legal links, for everyone. It opens
the website's `/support` page in the browser. The app takes no payment and shows no
amounts, tiers or badge there; see [Gifts in the apps](../../docs/operations/native-store-policy-assessment.md#gifts-in-the-apps).
The button goes away only while `GET /support/tiers` says that giving is off.

"Your gifts" in the Account tab shows the member's own past and monthly gifts from
`GET /account/support`, held in memory only. "Manage" opens the website's Settings in
the browser. The app calls neither `/support/checkout` nor `/support/portal`.

## Account export and closure

"Account privacy" saves a data export and deactivates or deletes the account. The
system's file picker decides where the export goes. The app holds the export in
memory while it writes, and keeps no copy. An export that fails, or that the person
signs out of, is deleted from the chosen place. If that place cannot delete, the
file is emptied and the screen says so.

A closure goes through `Member.session.close()`. The session record is marked before
the request leaves. If no answer comes back, the app keeps the session and the draft
and says that the account may be closed. When the server next accepts the session,
the account is still open and the mark goes. When the session ends or is refused
first, the app deletes the session and the draft and says that the closure was not
confirmed. The mark survives a restart.

A closure made elsewhere reaches this app as a refused session without a mark, so
the encrypted draft stays, hidden, until it expires or someone else signs in.

## Private files

`attachments/` adds, lists, opens and deletes the private images and PDFs of a
member's own post. `AttachmentsApi` takes the purpose and the subject, so other
screens can use it for theirs.

- Files come from the system photo picker and document picker. The app asks for
  no storage or media permission.
- The type is read from the file's first bytes, never from its name. Type, size
  and the number of files are checked before anything is sent. The server checks
  the first two again.
- The upload streams from the picked file. An opened file is held in memory and
  drawn there: images by `ImageDecoder`, PDF pages by `PdfRenderer`. Neither is
  written to the phone, so there is nothing to clean up after a crash. No other
  app gets the file or its address, and the window is protected from screenshots.
- Every opening asks the server for new access. The session goes only to the
  app's own server, whatever address the answer names.
- After a lost answer the app looks in the server's list before it says anything.
  A retry uses the same one-time permission, so the file is not added twice.
- As on the web, the original file name goes to the server and image metadata is
  not removed on the phone. The server removes image metadata; it keeps a PDF as
  it is.

Verification also takes photos with the phone's camera app, which needs a file to
write to. `PhotoInbox` gives it one randomly named file in the app's no-backup folder
through `PhotoProvider`. That provider is not exported, and the camera app gets
access to that one address only. When the camera returns, the app withdraws the
access, reads the photo into memory and deletes the file. It also deletes the folder
after a cancelled photo, at sign-out and each time the app's process starts, so a
photo left by a crash is gone at the next start. The app asks for no camera
permission. A camera app may still keep a copy of its own, which this app cannot
prevent.

## Verification

`verification/` applies for verification of the member, an organization or a listing.
It shows status and expiry, takes appeals, and asks for an exact address to be made
public. Reviewing other people's applications is not part of it.

- Evidence uses `attachments/` with the purpose `verification-evidence`. Only files
  the server has accepted can be chosen for an application.
- Status, expiry and reasons are shown as the server sends them. A status or kind
  this version does not know is shown as unknown. The server gives reasons for
  appeals and address requests, but not for a decision on an application.
- The server has no renewal for members. "Apply again to renew" starts a new
  application for the same subject.
- An exact address is held in memory only. It goes when it has been sent, when the
  screen is left (turning the phone does not count), at sign-out and when access is
  refused. The keyboard is told not to learn it, and the window is protected from
  screenshots.
- After a lost answer, a retry reuses the same idempotency key. Every change reloads
  the list from the server.

## Listing corrections

"Report incorrect listing information" sits under a listing and works with or
without an account. A signed-in member finds their reports under "My listing
corrections" in the Account tab. Anyone else checks one with its receipt, on the
listing or through "Check a listing report" below sign-in.

The receipt is a secret that reads and answers its report. The app makes it, keeps
it in memory only and never saves, logs or links it. The window is protected from
screenshots and the recent-apps preview while a receipt is on screen, and copying
it marks the clipboard entry sensitive. So a receipt that was not copied is gone
when the app closes.

The receipt is also what stops a repeat from making a second report. It stays
the same until the server gives a clear answer, even if the words change in
between; the server then says the first version had arrived.

## Editing a listing

"Edit listing details" appears on a listing, and on an approved claim under
"Listings and claims", when the member's own claim lets them edit it. The server
saves a change only for an owner or admin of the verified organization that holds
the listing. The form has the name, hours, access requirements, website and phone.
As on the web, it has no address: addresses change through location review.

Unsaved text stays in memory, and leaving the editor asks before it is lost. If the
listing changed after it was opened, the app shows what is published beside what was
typed and sends nothing until the person chooses.

The same form has the services at the listing: their hours, closures, access
details and eligibility requirements. Three rules keep it safe:

- The app rewrites only the parts the person changed. A value it cannot read is
  shown as kept and sent back as published. A profile of an unknown version is
  not editable and is not sent.
- The server answers invalid service details with 500 and no field names, so
  `ServiceDraft.kt` checks the same rules as `packages/shared/src/resource-profile.ts`
  before sending. Change both together.
- The server dates what changed or was reconfirmed, and confirms it for 30 days.
  After a conflict, a service both sides changed is taken whole from one of them.

## Saved listings and searches

A listing and a search for public resources have a Save button. "Saved items" in the
Account tab lists both, opens them, removes them and turns daily alerts on or off.
The lists are read from the server and held in memory for the signed-in member only.
A saved search keeps a ZIP, or a point rounded to about 1 km: a county's, or, as on
the web, the approximate position the person searched near, which the screen says
before they save. A search around a saved point is never cached on the phone. Alerts
arrive as notifications, described below.

## Notifications and links

"Notifications" in the Account tab lists the member's notifications, with filters
for unread, read and archived ones, and marks and archives them. The number on the tab is the
unread count. From there "Email and phone notifications" adds, confirms and removes
an email address and turns notifications on for this phone.

### Where a path leads

`links/AppLinks.kt` is the only place that turns a path into a screen. It knows a
closed list. `packages/mobile-contracts/fixtures/app-links.json` has the same list
for both apps, and `AppLinksTest` runs every line of it.

- A link from outside opens a listing, a request or a group on the address in
  `patchworkWebOrigin`. It only opens the screen. Every other page of the website
  goes on to the browser.
- A tapped notification tells the app only its ID. The app looks it up in the
  signed-in member's own list and takes the screen from there. If it is not there,
  or was for another account, the app shows the list and says so.
- A target this version does not know is offered in the browser, on the app's own
  web address.
- Someone who is signed out signs in first and then lands on the target. A group
  link or notification for one member never opens for another.
- If another screen is open, the app asks before leaving it, because something
  typed there may be lost.

Android opens these links in the app only after it has checked the domain. See
[App links](../../docs/operations/native-app-links.md). No domain is set up yet.

### Notifications on the phone

They come through Firebase Cloud Messaging, and there is **no Firebase project yet**.
A build gets one from four properties, all or none:

| Property | Value in the Firebase console |
| --- | --- |
| `patchworkFirebaseProjectId` | Project ID, the same as `NOTIFICATION_FCM_PROJECT_ID` on the server |
| `patchworkFirebaseApplicationId` | App ID, `1:…:android:…` |
| `patchworkFirebaseApiKey` | API key. Limit it to this app and to the Firebase Installations and FCM Registration APIs |
| `patchworkFirebaseSenderId` | Project number |

They are public in every APK, not secrets. The app has no `google-services.json` and
does not use its plugin. A build without the values says that it cannot show phone
notifications and never starts Firebase.

`notifications/PushInstallation.kt` keeps which member turned notifications on, in an
encrypted file outside backups. Its rules:

- Only the member's own press starts it. Android asks for permission then, not before.
- Signing out, closing the account or signing in with another account ends it. The
  app first switches off the receiver that Google's messages come in through. That
  needs no connection. Then it forgets the member and deletes the token. If the token
  cannot be deleted now, the app tries again at each start.
- At sign-out the app also asks the server to remove the phone, for at most five
  seconds. Sign-out goes on without an answer. The server removes the phone with the
  session too.
- When the server refuses a session, nothing arrives until the same member signs in
  again. When a session just runs out after its hour, notifications go on, as the
  server intends. The sign-in form says so and has a button to stop them.
- The app registers again at each start and when it gets a new token.
- "On" means registered. The app repeats what the server says about sending
  (`deliveryAvailable`) and never promises that a notification arrives.

While the app is open it shows its own general sentence instead of the message's text.

What `com.google.firebase:firebase-messaging` 26.0.3 adds:

- about 3.4 MB in the debug APK, before any shrinking;
- the permissions to receive messages (`com.google.android.c2dm.permission.RECEIVE`) and
  to keep the phone awake while one is handled (`WAKE_LOCK`). `POST_NOTIFICATIONS` is
  the app's own;
- data for Google, only after the member turned notifications on: an ID for this copy
  of the app, a push token, the app's name and version, the Android version, phone model
  and brand, where the app was installed from, and the versions of the Firebase
  libraries. Google also sees the general text of each message. The app deletes the ID and
  token when notifications are turned off;
- parts of Google Play services that are not open source. About lists their terms.

Analytics, automatic start and the export of delivery figures are off in the manifest.

The tests use a stand-in for the phone and never contact Google. What only a real phone
can show is listed in [the steps for the beta](../../docs/notification-delivery.md#checking-android-phones-in-the-beta).

## Reports, blocks and restricted states

`safety/` holds one report dialog and one block dialog, shown by `SafetyHost` in
the shell. A screen adds `RecordSafety(uri)`, `ReportButton(uri)` or
`BlockButton(did, name)`.

- What a member writes in a report stays in memory. It is cleared when they
  close the report, after it was sent, and at sign-out.
- A block replaces the `Member`, which clears every member screen. A block
  without an answer does the same, because it may stand, and its key is kept for
  the retry. Put a view model in `member.kept` only when it must outlive this.
- The server cannot list blocks or undo one. The Safety screen says so.
- `GET /status` tells whether changes are paused. The app asks when it comes to
  the front and after a change is refused for that reason. A pause ends on screen
  only when the server says so.
- When the policies need new consent, the member screens are cleared until the
  person accepts them.
- The server tells a member that their account is limited or under review only by
  refusing an action, and today only in groups.

## Moderation

`moderation/` shows the safety review queue, one case with its audit trail, and
the switch that pauses all of Patchwork. The Account tab lists it when the
session's `role` is `moderator`, `admin` or `super_admin`. The server decides: a
403 on any call clears the screen.

- `ModerationApi.kt` has the rules. `CaseState.after` repeats
  `applyModerationTransition`; both run the table in
  `moderation-transitions.json`.
- A decision names the version of the case the moderator saw. If the case changed
  since, the server answers 409 and changes nothing. The screen then shows the
  other decision or says that a new report came in. It never sends the old
  decision by itself.
- After a lost answer the same `Decision` goes out again with its key, or the
  audit trail tells whether it was recorded. The API keeps a 500 for its key, so
  after one the app only offers to look.
- `UnlockGate` asks for the phone's own unlock before a decision, a pause or a
  resume, if the last one was more than five minutes ago. It protects a phone that
  lies open. It proves nothing to the server. A phone without a screen lock can
  only read.
- A pause also needs a sign-in from the last five minutes, which the server
  checks. After every command the app reads the state again and shows only that.
- Everything stays in memory and goes when the screen closes, except the time of
  the last unlock, which goes when the person signs out. The windows are left out
  of screenshots.

## Listing review

`listingreview/` lets moderators and admins decide listing corrections,
organizations' claims to listings, and facts copied from provider websites. It
has the same access rule, unlock and memory rules as `moderation/`.

- Opening an item reads it again. A correction and a fact have a revision, and a
  claim has its status. If that changed, the screen says so and clears the
  decision, but keeps the written reason. It never sends the old decision by
  itself.
- An applied correction names the version of the listing that the reviewer
  loaded. If the listing changed, it must be loaded again.
- `FactItem.refusal` repeats `directoryReviewTransition`; both run the table in
  `listing-review-transitions.json`. There is no control that accepts several
  facts, because each one has to be compared with its source.
- The server refuses people who belong to the organization concerned, and the
  screen shows that reason. It does not know who collected a fact, so the screen
  asks collectors to leave the decision to another reviewer.
- After a lost answer the same `Decision` can go out again with its key. Only
  claims are replayed by key. For the others the app reads the item again and
  looks for its own decision. A closed correction leaves the list, so the app
  then says that it cannot tell.
- A state, field or value this version does not know gets no decision.

`SourceReview.kt` and `SourceReviewPanel.kt` add the changes from public sources
to the same screen.

- The list is read one page at a time, because thousands can wait. Reading an
  item again goes through the pages where it can be and stops where it would be.
- "Now" is the listing's source data at the last comparison, not what is
  published. The screen says so and links to the listing.
- `SourceItem.contact` holds what applying would change. Apply is offered only
  for the server's contact-only kind, and only when the app can show every value
  that would change.
- The server compares the listing and the source once more before it applies a
  change. When it refuses, the app reads the item again, keeps the reason and
  clears the choice.
- Neither decision is replayed by key. After a lost answer, a change that left
  the list was decided by this person or by someone else, and the app says that
  it cannot tell.
- Linked services open in the service details list. Closing it returns to the
  change's place in the list.

## Verification review

`EvidenceReview.kt` and `EvidenceReviewPanel.kt` in `listingreview/` let the same
people decide applications for verification, appeals, evidence files and exact
addresses. It is a second screen on the same view model, so the unlock, the
confirmation and the handling of lost answers are those of the listing review.

- An exact address is decoded only for the open request (`ListingReviewApi.address`).
  The list, `toString()` and error texts never have it, and it is not on the map.
- A file opens only when it is `clean`. Each opening asks for a new link, and
  `attachments/` draws the file from memory. Nothing is written to the phone, so
  nothing is left to delete at the next start.
- Decisions about applications and addresses name the case's `updatedAt`, and
  decisions about files name the file's status. The server refuses them when that
  changed. An older API refuses these fields, so deploy the API before the app.
- The server answers an approval of an address with `quarantined` when a needed
  verification is missing. The app says that the address was not approved.
- The app offers no decision about the reviewer's own case. The server has no
  such rule.
- File decisions are not replayed by key. After a lost answer the app may only be
  able to say that it cannot tell.

## Invitations, provider links and donations

`admintools/` has the other tools of the web's administrators. One view model
serves all three lists, with the unlock, the confirmation window and the memory
rules of `moderation/`.

- Signup invitations are offered to `admin` and `super_admin`. Donations and the
  link for a provider are offered to moderators as well. The link is on the page of
  a listing that no organization manages, and is read only after it is opened.
- The server shows a new address once. The app holds it in memory, and drops it
  when the screen closes, the person signs out, or its entry in the list no longer
  works. It leaves the app only through the Copy and Share buttons. The app sends
  nothing to a provider.
- None of these routes replays a change by its key. A second request to make an
  address makes a second one, so the app never sends one again by itself. After a
  lost answer it reads the list, marks new entries, and says that the address is
  lost.
- The server accepts a second suspension but keeps the first reason and records
  nothing. The app sees that from the reason in the answer and says so.
- Opening a decision about donations reads the number of monthly gifts again. The
  request names no version, so the server cannot notice a change made after that.
- `PAYMENTS_UNAVAILABLE` and `SIGNUP_INVITATIONS_UNAVAILABLE` mean that the server
  runs without the service. That is not shown as an empty list.

## Pinned libraries

Gradle checks the SHA-256 of the WebRTC library against
`gradle/verification-metadata.xml` before it uses it. That library handles exact
locations and comes from a small publisher. Every other library is trusted there, so
adding or updating one needs nothing.

When the build stops with "Dependency verification failed" for `io.github.webrtc-sdk`,
the version or the file has changed. To accept a new version:

1. Check that somebody has decided on the update, and update ADR-0007 with it.
2. Download the new `.aar`, `.module` and `.pom` from Maven Central and run
   `sha256sum` on them.
3. Replace the version and the three checksums in the file.
4. Renew the WebRTC notices, as "Licenses" below says.

If the version did not change, do not copy the new checksum. The file is then not the
one that was reviewed. Find out why first.

To pin another library, exclude its group in the `trust` line as well, and add its
files the same way.

## Licenses

"Open source licenses" on the About screen lists what the app is built from
(`about/LicensesPanel.kt`). `LicensesTest` fails when a library in the release build
has no entry there, or when the WebRTC notices are for another version than the one
that is built. A new library gets an entry only after you have read its license.

`assets/licenses/webrtc.txt` holds WebRTC's license, its patent grant and the
licenses of the code built into the library. The publisher ships none of this in the
`.aar`, so renew the file by hand when the version changes:

1. The release notes of `webrtc-sdk/android` for the tag `v<version>` name the
   `webrtc-sdk/webrtc` commit the library was built from. Take `LICENSE`, `PATENTS`,
   `NOTICE` and the `LICENSE` files under `modules/third_party/` and
   `common_audio/third_party/` at that commit.
2. `tools_webrtc/libs/generate_licenses.py` there names the license file of each
   third-party library. `DEPS` names the repository and revision of each folder; a
   folder without its own entry comes from `src/third_party`.
3. Check what is in the new library with `strings` on `jni/arm64-v8a/*.so`, and read
   the fork's new source files for other licenses. WebRTC's script does not know
   about the fork's additions.
4. Keep one `# name` paragraph before each text. Change the version in the first two
   paragraphs, and in the name in `LicensesPanel.kt`.

## Adding a screen for members

1. Put the feature in its own package, with its copy in
   `res/values/strings_<feature>.xml` and `res/values-es/strings_<feature>.xml`.
2. Add a `MemberScreen` to `memberScreens` in `member/MemberArea.kt`, under the
   line for its feature. It then appears in the Account tab for signed-in members
   only. Pass `shown` to list it for some of them.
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
