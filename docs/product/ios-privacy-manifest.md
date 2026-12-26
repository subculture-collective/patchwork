# iOS privacy manifest

`apps/ios/Patchwork/PrivacyInfo.xcprivacy` is the file Apple requires before it
accepts an upload. It says which data the app collects and why the app uses
certain system functions.

The list of collected data is a reading of the code on 2026-12-24. **A person has
to confirm it before the first upload.** The [privacy
policy](../legal/privacy-policy.md) is a draft that nobody has approved, and it
differs from the code in the places marked below. This page does not change it.

Every entry in the manifest says the same three things: the data is linked to the
person, it is not used for tracking, and the only purpose is running the app.
There is no tracking and no tracking domain. The app has no analytics, no
advertising, no crash reporting and no advertising identifier.

## Collected data

"Collected" means what Apple means by it: the data leaves the phone and someone
can still read it after the request is answered. "Closed" means that the person
deactivated or deleted their Patchwork account. Names in the first column are the
manifest's, without the `NSPrivacyCollectedDataType` prefix.

| Kind of data | Where in the app | What the server keeps, and for how long | Privacy policy |
| --- | --- | --- | --- |
| `Name` | Volunteer profile: display name | Public record and a copy, until removed or closed | §2.1 |
| `EmailAddress` | Create account; volunteer profile contact email; the address for notifications; a provider's contact that a moderator types for a confirmation link | The account server keeps the sign-up address while that account exists; closing Patchwork does not delete it. The contact email and the notification address are private, until removed or closed. A provider's contact is private, until a year after its link expires | **Not in the policy:** no email address among the data in §2 |
| `PhoneNumber` | Volunteer profile (no field: a number set on the website is sent back unchanged); a listing's phone in the listing editor or on a directory listing the person publishes; a provider's contact, as above | Profile number: private, until removed or closed. Listing phone: published with the listing. Provider's contact: as above | **Not in the policy** |
| `PhysicalAddress` | Verification, ask to show an exact address: street address and coordinates that the person types | Kept until closed, whatever the answer. Public only while approved | §2.3 covers approved addresses. **Not in the policy:** waiting and refused requests, and how long they are kept |
| `CoarseLocation` | ZIP or county in a post; a volunteer's area; a saved search (ZIP, or a point rounded to about 1 km); search near me and trip planning (same rounding); the typed position of a directory listing the person publishes (same rounding) | Post, profile and directory listing: public, until removed or closed. Saved search: until removed or closed. A search or trip is used for one request, but web server logs may keep a search's address line | **Differs:** §2.3 speaks only of "geo-sharing" and a setting to turn it off. It says nothing about ZIP or county in posts, saved searches or trips |
| `Contacts` | Connections, group and organization members, invitations, blocks. The phone's address book is never read | Until the person leaves or closes. A block lasts a year, a group at most a year from its creation | §2.2 names groups and connections. **Not in the policy:** how long a block lasts while the account is open |
| `EmailsOrTextMessages` | Chat in a connection, a group room or a join request | Up to 365 days. A sender can remove a message for 24 hours; closing removes the text | §2.2 and §5 |
| `PhotosorVideos` | Files on a post and verification evidence, chosen or photographed | Up to 365 days, less when the post is resolved or the application is refused, revoked or expired, or on closing | §2.2 and §5. **Not in the policy:** the 365-day limit |
| `OtherUserContent` | Posts, offers and notes, helper numbers, time windows, groups, volunteer profile details, preferences (with "no permanent address"), outcomes and comments, reports, listing mistakes, claims, listing edits, directory listings the person publishes, application text and PDF files, moderators' reasons, also for suspending or restoring donations | Public records until deleted or closed. Outcomes and time windows: 365 days. Reports: 2 years, or 7 days after closing. Listing mistake reports: 2 years. Decisions about donations: 7 years. Claims and applications: until closed | §2.2. **Differs:** §5 gives 7 days for resolved casework, reports are kept 2 years. **Not in the policy:** listing mistake reports, claims, listing edits |
| `SearchHistory` | Saved searches keep the search words and area; searching sends them | Saved: until removed or closed. Other searches are not stored by the API, but web server logs may keep them | **Not in the policy** |
| `UserID` | DID and handle | Session data until closed; public records carry the DID for as long as they exist | §2.1 and §5 |
| `DeviceID` | Notifications on this phone, only after the person turns them on: the token that Apple gives this app, and a random ID that the app makes for its installation | The token, a hash of the token and a hash of the random ID, linked to the account and its session. Deleted when the person turns notifications off, signs out or closes the account, when Apple says the token is gone, or after 30 days without the app | §4.4 and §5. **Not in the policy:** the random ID and the 30 days |
| `SensitiveInfo` | "Accessibility needs" when asking for suggested helpers, which can tell that someone has a disability | In the stored answer of that request, which the server deletes after 7 days | **Not in the policy** |
| `OtherUsageData` | What was marked as read, when the session was last used, which policy versions were accepted | Until closed or the session expires | **Not in the policy**, apart from log data in §2.4 |
| `OtherDiagnosticData` | Every request: the IP address in server logs | The API logs the address when a request hits the rate limit; web servers keep access logs. Nothing in the code sets how long logs are kept | §2.4 and §5 (30 days) |

Two more differences apply to several rows:

- §5 says AT Protocol records are controlled by the person's own server. For an
  account created in the app, that server is one Patchwork runs, and closing the
  Patchwork account leaves the public records and the email address there.
- §7 describes storage in a browser only. The app keeps a session, one draft, the
  language and copies of public lists on the phone.

## Not in the list

| Data | Why it is not listed |
| --- | --- |
| Exact position, in a location exchange | It goes from phone to phone over an encrypted channel. The server sees the messages that set up the connection, including network addresses, holds them in memory for at most five minutes, and refuses any that carry coordinates. No server has a relay yet, so nobody can use it |
| `PreciseLocation` otherwise | The phone's position for a search or a trip is rounded to two decimals first. The coordinates in an exact-address request are typed, describe a facility, and are counted under `PhysicalAddress` |
| Passwords | Apple has no data type for them. A sign-in password is typed on the account server's web page, never in the app. A new password is typed in the app and passed through the API to the account server; the API does not store it |
| `Health` | "Medical" is a category of a request, and what people write is counted as `OtherUserContent` |
| `PaymentInfo`, `PurchaseHistory` | The app takes no payment and starts none. "Support Patchwork" opens the website in the phone's browser, and "Your gifts" only shows what the server holds from gifts made there. The app sends none of it |

A person should check these judgements most carefully: `SensitiveInfo`,
`PreciseLocation` for a typed address, `Health`, `PurchaseHistory`, `Contacts`,
`OtherUsageData` and `OtherDiagnosticData`.

## System functions that need a reason

| Category | Reason | Used for |
| --- | --- | --- |
| `UserDefaults` | `CA92.1` | Settings and small notes that only this app reads |
| `FileTimestamp` | `C617.1` | Dates of the saved copies of public lists, inside the app's container |

`scripts/check_ios_privacy.py` runs in the iOS job. It fails when a file in
`apps/ios/Patchwork` uses a name from Apple's
[lists](https://developer.apple.com/documentation/bundleresources/describing-use-of-required-reason-api)
and the manifest has no reason for that category, and when the manifest has a
category that nothing uses. It also ties `DeviceID` to the call that asks Apple for
a push token. It does not check that a reason fits, and it cannot check the other
collected data: update that list by hand when the app starts to send
something new.

## Linked packages

Apple asks each package to declare its own use, so the app's manifest does not
repeat it. Both packages bring a manifest, and neither declares collected data or
tracking:

| Package | Reasons in its manifest |
| --- | --- |
| MapLibre 7.1.0 | `FileTimestamp` `C617.1`, `SystemBootTime` `35F9.1`, `UserDefaults` `CA92.1` |
| WebRTC 159.0.0 (`stasel/WebRTC`) | `FileTimestamp` `C617.1`, `SystemBootTime` `35F9.1` and `8FFB.1` |

These were read from the downloads that the project pins, with matching
checksums. The functions that each device binary imports from Apple's lists fall
in the categories it declares. Read them again when a version changes.
