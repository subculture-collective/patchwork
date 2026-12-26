# Mobile wire fixtures, slice 1

The #261 extension adds `discovery-resources`, `discovery-volunteers`,
`discovery-organizations` (legacy), `discovery-organizations-page` and
`discovery-organization-profile`. `native-discovery-wire-contracts.test.ts`
binds them to production query/organization services. The Android decoder/HTTP
journey tests consume these fixtures; a separate PostgreSQL test verifies bounded
organization pages and legacy response compatibility. All examples are fictional
public data. Device qualification remains separate from these contract checks.

`listing-detail`, `listing-detail-expired` and `listing-detail-no-address` (#464)
are `GET /query/directory-resource` answers: a current public address, one whose
evidence has expired (kept, and shown with `publicListing.sourceRetrievedAt`),
and one the server withholds (no `exactPublicAddress`; the approximate point is
not an address). The same test binds them to the production resource presenter.

`listing-detail-services` and `listing-detail-reviewed-services` (#470) add the
provider's `serviceProfile` and a reviewed `reviewedServiceProfile`, bound the
same way. `service-details-cases` is a table of one service, an instant and
answers, with the schedule, next opening and eligibility result each gives.
`packages/shared/src/resource-profile.mobile-cases.test.ts` checks it against
the shared functions the web app uses, and the Android unit tests run the same
table, so a change to the rules fails both until the apps agree.

`scheduling-proposed`, `scheduling-windows`, `scheduling-confirmed`,
`scheduling-cancelled` and `scheduling-refusals` (#298) are answers of the
coordination scheduling handler, recorded and checked by
`coordination-wire-contracts.postgres.test.ts`. Their window is the hour New York
repeats on a night in 2099. `startAt` and `endAt` are compared as sent.

Addresses [#247](https://github.com/subculture-collective/patchwork/issues/247).
These bundled JSON files can be copied into Swift/Kotlin test resources without
a JavaScript runtime or generated client SDK. This directory is fixture-only;
it is not another npm workspace or a replacement server contract.

## Authority and verification

`services/api/src/mobile-wire-contracts.test.ts` compares the golden feed
examples to `PostgresProjectionQueryService.queryFeed` and its production
`queryProjected` presenter. It supplies a deterministic SQL-page double, not a
database. Error examples come from current query validation and `toPublicError`.
Existing PostgreSQL/HTTP suites remain the proof of database filtering and
route authorization. No fixture contains an actual account or private location.

```sh
rtk proxy node scripts/test.mjs unit services/api/src/mobile-wire-contracts.test.ts
rtk proxy npm run typecheck -w @patchwork/api
```

The JSON Schema fragments describe this reader-facing slice, not the complete
API or AT record lexicons. The same test validates fixtures against the schema,
rejects malformed required fields and allows additive fields/unknown state
strings. Schema evolution must be checked against actual server responses.

## Route inventory

| Surface | Current boundary | Fixture/limit |
| --- | --- | --- |
| Public discovery | `GET /query/feed`; `page`, `pageSize`, `dataset`, post/category/status/search and optional selected-area filters | This slice covers feed responses and invalid page input; global Latest does not require GPS |
| Map/directory/profile reads | `/query/map`, `/query/directory`, `/query/volunteers`, public organization/resource detail routes | Later slices add their own current handler examples; feed is not a complete map/resource contract |
| AT login | `POST /oauth/login`, `GET /oauth/callback`, `/auth/session`, `/auth/refresh`; native `/auth/native/start` and `/auth/native/exchange` | Browser completion uses cookies; native completion uses the verifier-bound #248 handoff and explicit bearer sessions |
| Authenticated member commands | Existing post/lifecycle, coordination, groups and bounded `/chat/*` handlers | Session-derived authority and command idempotency remain server concerns; this slice does not grant mutation permission |
| Notifications | `/notifications` and browser subscriptions at `/notifications/push` | Phones register at `/notifications/installations` (see below), not `/push/register` |
| Errors | Stable `error.code` and safe `message`; optional `details` and `requestId` vary by handler | Match known codes to localized text; unknown codes use a safe localized fallback |

Route paths are relative to the configured API base, including any deployment
`/api` prefix. `/chat/initiate` and `/push/register` from the old scaffold are
not current routes. Public HTTP response models are separate from versioned AT
repository record schemas; do not publish response/ranking fields into an AT post.

## Case inventory and consumer rules

- `feed-global`: synthetic offer without public coordinates or distance; nullable
  freshness. Do not invent a marker for an unlocated record.
- `feed-area`: synthetic county-scoped offer with a server-canonical county
  point, approximate precision and known freshness. ZIPs are strings, preserving
  leading zeroes; a county ID is not a ZIP or a personal point.
- `feed-empty`: an empty successful page is distinct from an error or offline.
- `feed-legacy`: explicit compatibility variant without `postType`, origin,
  timestamps or freshness. Missing post type defaults to request; missing origin
  defaults to visitor-created, never synthetic. This is not an old-server run.
- `feed-additive`: explicit future-reader variant with extra fields and an
  unknown status. Preserve identity/displayable data and disable unsupported
  actions; never coerce an unknown status to open or completed.
- `error-invalid-query`, `error-auth`, `error-internal`: current safe envelopes
  with/without a request ID. Diagnostic exception text is not a public message.
- `error-maintenance`: the 503 that a paused write gets while the service is in
  maintenance; `http/api-lifecycle.test.ts` compares the running server's answer
  to it. Public reads are not paused, but a reader still treats this code as
  maintenance wherever it arrives.

Swift tests should bundle these files, decode through `Codable` DTOs and assert
optionals, nullable freshness, empty pages and an explicit unknown-state case.
Kotlin tests should use their selected serializer with unknown keys ignored,
nullable/defaulted optional properties and a raw-string/unknown state mapping.
Strict enum decoding must not turn a new server status into an app crash.
Neither platform may infer authority from record origin or a decoded status.

Native decoding is documented here, not claimed as passed: the native app/test
projects are created by #249/#250. Their first screen slices must consume these
same files. Extend fixtures and production-boundary assertions per feature;
do not regenerate goldens blindly when a server change breaks the comparison.

## Language preferences and server-owned copy (#259)

`account-preferences-en` and `account-preferences-es` are current
`GET /account/preferences` and successful `PUT /account/preferences` response
bodies. PUT accepts `{ preferences: <that canonical object> }`, requires the
current session and idempotency header, and retains web CSRF rules.
`account-preferences-unsupported` contains a rejected PUT body and expected
error code; rejection leaves the stored Spanish preference unchanged.
The PostgreSQL mobile-language suite compares actual handler responses to
these fixtures and checks persistence across service instances.

`language` is the interface/notification language, currently `en` or `es`.
It is independent of device region, date/number formatting, timezone and
`Accept-Language`. PUT persists the supported choice. After success, switch
the app's bundled resources and refetch `/notifications` without retaining an
old-language response; invalidate any cached server-copy screens. Do not
retranslate already authored member text. Offline language choice can affect
bundled interface copy, but changing the account preference requires connectivity.
Do not queue a silent preference write or assume offline changes reached the server.

Notification lists and email/browser-push delivery already use the recipient's
stored preference. The delivery worker reads language at send time, including
for intents created before a preference change. #259 tests that boundary with
English/Spanish and an unrelated device transport locale. Future native APNs/FCM
workers must use that same preference/rendering boundary; this change does not
add native delivery providers, which #294/#295 own.

`native-error-fallback` defines a portable unknown-code example and the semantic
resource key `common.requestFailed`, with existing English/Spanish copy. Native
readers should match supported stable codes to bundled message keys and use
this localized key for all unknown codes, ignoring untrusted `error.message`.
The contract check binds the fallback copy to the maintained web catalogs;
actual native screen/error rendering is qualified in #255/#256 and feature
slices. Never display diagnostic prose just because the code is unfamiliar.

Verification for this slice: 13 focused preference/notification/fixture unit
tests and 12 disposable PostgreSQL onboarding/durable-delivery/HTTP-contract
tests passed, plus the API typecheck. Providers are deterministic test doubles;
these checks do not claim APNs/FCM, live email or physical-device delivery.

## Android sign-in fixtures (#258)

`native-auth-session` describes the bounded bearer exchange response; its token
is a synthetic test value. `native-auth-policy` describes a current account that
needs versioned consent. `native-auth-wire-contracts.test.ts` binds them to the
production handoff and onboarding services. The Android HTTP/auth tests read
these same files in a deterministic caller journey. They do not qualify real
provider login or device callback delivery.

## Account creation (#306)

`POST /auth/signup` needs no session. Send no `Origin`, cookie, `Authorization`,
`Referer` or `Sec-` header, or the answer is 403 `CSRF_ORIGIN_INVALID`. Turn
off redirects and automatic retries.

| Fixture | Use |
| --- | --- |
| `signup-request-code` | Request with an invite code. No other fields are allowed. |
| `signup-request-invitation` | Request with the 43-character token from a `/signup?invite=` link instead |
| `signup-created` | 201 response |
| `signup-errors` | Every error code with its status |

`accountMayExist` marks the answers that can arrive after the account was
created. Treat them, any other 5xx and a missing answer as unknown: do not
resend, and offer sign-in with the same handle. If the first attempt did create
the account, trying again with the same code gets `INVALID_INVITE_CODE` or
`HANDLE_ALREADY_EXISTS`.

`signup-wire-contracts.test.ts` runs the real route against these fixtures with
a fake account server. Three codes that need a database come from the services
behind the route.

## Travel planner (#494)

`POST /travel/plan` needs no session, and the app sends none. `travel-requests`
holds the two bodies the Android app sends and the area the server takes a starting
point in. `travel-plan` is the answer. `travel-refusals` lists the status and code
of each refusal the app explains. A rate limit (429 `RATE_LIMITED`) comes from the
server in front of this handler and has no fixture.
`services/api/src/http/mobile-travel-contracts.test.ts` binds them to the real
handler and service, with a fake database and router.

## Member capabilities (#385)

All reads and writes below require a session. Native callers send a bearer
token. A missing session returns 401 with `AUTHENTICATION_REQUIRED`.

| Method and path | Wire expectations |
| --- | --- |
| POST /at/aid-posts | Send an Idempotency-Key and a county record with countryCode and countyId. Omit coordinates. The 201 response in `authoring-post.json` includes the server's county point. |
| GET /at/aid-posts?uri=… | URL-encode the AT URI. The result has the same uri, cid and record envelope. Missing uri returns 400 INVALID_COMMAND. |
| GET /coordination/mine | `connection-mine.json` shows the signed-in member's counterpart, nullable completedAt and the legacy request default for missing post type. Treat unfamiliar statuses as unknown and avoid inferring allowed actions. |
| GET /chat/conversations | An empty list is a successful response with a conversations array. |
| GET /chat/messages?conversationId=… | `connection-messages.json` shows a one-message page with nullable receipt and redaction fields. Pass nextCursor as before with the same limit until nextCursor is null. A zero cursor returns 400 INVALID_CHAT_CURSOR. |

Run `node scripts/test.mjs unit services/api/src/http/mobile-member-contracts.test.ts services/api/src/http/api-server-routing.test.ts`.
The first suite uses real HTTP handlers and presenters with fake session resolution,
AT storage, SQL results and idempotency storage. The second checks the published
route list. These tests cover the server contract only. Native decoding, live
OAuth, durable retries and device behavior need separate tests. Historical
`/chat/initiate` and `/push/register` remain excluded.

## Publishing and changing a post (#267)

`post-requests.json` holds records an app sends to `POST /at/aid-posts`: one with a
ZIP and one with a county. `post-lifecycle.json` is the `GET /aid/post/lifecycle`
answer for the post in `authoring-post.json`. `post-refusals.json` lists the status
and code of each refusal an app explains. For `providerUnavailable` the outcome is
not known: retry with the same Idempotency-Key and the same body.
`services/api/src/http/mobile-post-contracts.test.ts` binds them to the real handlers.

Run `node scripts/test.mjs unit services/api/src/http/mobile-post-contracts.test.ts`.

## Private files (#282)

`attachment-list.json` has every status `GET /attachments` can return, including an
upload that was never finished. `attachment-authorized.json`, `attachment-uploaded.json`,
`attachment-access.json` and `attachment-deleted.json` are the answers to one upload, one
opening and one deletion. `attachment-refusals.json` lists the status and code of each
refusal an app explains. Tokens and signatures are fictional.
`services/api/src/http/mobile-attachment-contracts.test.ts` binds them to the real handler.

These routes take no Idempotency-Key. After a lost answer, read the list. Retry with the
same upload permission, which works only once.

## Verification (#480)

`verification-mine.json` is a member's own record: applications in several states, a
denied appeal with its answer, and two exact-address requests.
`verification-application-submitted.json`, `verification-appeal-submitted.json` and
`verification-address-requested.json` answer one change each.
`verification-refusals.json` lists the status and code of each refusal the clients tell
apart. `services/api/src/verification-wire-contracts.postgres.test.ts` binds them to the
real handlers and database:

```sh
node scripts/test-database.mjs verification-wire
```

## Group membership (#271)

All need a session. `group-mine` (GET /groups for an ordinary member),
`group-join-requests` (GET /groups/join-requests) and `group-details`
(GET /groups/details) are the reads. A moderator's join-request list also holds
other people's applications, so a member screen keeps only its own
`requesterDid`. `group-join-withdrawn` answers POST /groups/join-decisions and
is the same for a repeat with the same Idempotency-Key.

`group-unavailable` is the one answer for a private, missing, closed or blocked
public group, and for leaving after being removed. `group-owner-departure` and
`group-invitation-expired` are the other refusals the apps explain.

`mobile-group-contracts.test.ts` binds these to the real handler, group service
and idempotency executor over SQL-page doubles. The PostgreSQL group suites
remain the proof of the queries.

For owners and moderators (#275), `group-admin-mine` is GET /groups for an owner,
with `outgoingInvitations`, and `group-invitation-created` answers
POST /groups/invitations. The invitation token is returned once: never store or
log it. `group-admin-refusals.json` lists the status and code of each refusal an
app explains, and the same test produces every one from the real service.

## Organizations (#466)

The `resource-claim-*` and `stewardship-*` fixtures are the responses the
Android app decodes for listing claims and reconfirmation.
`services/api/src/stewardship-wire-contracts.postgres.test.ts` binds them to the
real organization handler and services. `stewardship-refusals.json` lists the
status and code of each refusal. Run `npm run test:integration -- stewardship`.

The `organization-*`, `identity-resolve` and `identity-handles` fixtures are the
responses the apps decode on the organizations screen.
`services/api/src/organization-wire-contracts.postgres.test.ts` binds them to the
real organization handler and service. Identity lookups use fixed answers.
`organization-refusals.json` lists the status and code of each refusal. A wrong,
used or someone else's invitation token are all `INVITATION_NOT_ACCEPTABLE`. A
private and a missing organization are both `ORGANIZATION_MEMBERSHIP_REQUIRED`.
The invitation token is returned once: never store or log it.

Run `npm run test:integration -- organization`.

## Listing corrections (#472)

| Fixture | Use |
| --- | --- |
| `correction-requests` | Bodies for POST /resource-corrections (submit), /status and /respond (`withReceipt`, or `asMember` with the report id) |
| `correction-submitted` | 201 response. A repeat with the same receipt and words gets the same id. |
| `correction-status` | Response to POST /status |
| `correction-mine` | A member's own reports, GET /resource-corrections |
| `correction-responded` | Response to POST /respond |
| `correction-refusals` | Status and code of each refusal |

Reporting works with or without a session. A request that carries one needs
current policy consent. No route reads an `Idempotency-Key`: the app makes the
receipt (64 hex characters), and the same receipt with the same words creates
one report. The same receipt with other words is `SUBMISSION_CONFLICT`. The
receipt is a secret that reads and answers its report: never store or log it.
`mobile-correction-contracts.test.ts` binds these to the real handler and service
over SQL doubles.

## Saved listings and searches (#488)

All need a session. `saved-discovery` is the `GET /account/saved-discovery` answer:
resources (one no longer listed has no `name`) and searches, including one saved
on the web around a point. `saved-discovery-inputs` holds the bodies an app sends
with `PUT` to the same path; a search keeps a ZIP, or a point with two decimals.
`saved-discovery-changes` holds the answers to saving, `DELETE` and
`PUT /account/saved-discovery/alerts`, and the refusals an app explains.
`services/api/src/http/mobile-saved-contracts.test.ts` binds them to the real
handler and service over SQL-row doubles.

## Your own directory listings (#667)

All need a session. `own-listing-requests` holds what an app sends to
`/at/directory-resources`: `publish` is the `POST` body, `save` the `PUT` body and
`remove` the `DELETE` body. `own-listing-published` answers the `POST` (201),
`own-listing` answers `GET ?uri=` and `own-listing-saved` answers the `PUT`.
`DELETE` answers 204 with no body. The server rounds the position to the stated
precision before it writes the public record, so an answer can hold another position than
the request. `own-listing-refusals` lists the status and code
of each refusal an app explains. Changes need an `Idempotency-Key`: the same key
with the same body gets the first answer again, and with another body after a
publication it is `IDEMPOTENCY_KEY_REUSED`. A new listing's address comes from the key,
and an address the safety check held stays hidden, so after a refusal the next try takes
a new key.
`services/api/src/http/mobile-own-listing-contracts.test.ts` binds them to the real
handler, service, record client and idempotency executor.

## Client imports

Web and TypeScript mobile code import wire types and browser-safe values from
`@patchwork/shared/client`. Add named exports to `packages/shared/src/client.ts`
and use `export type` for types. The shared package root also loads server
configuration. Keep environment access, checkpoint storage and database clients
in server code. The web build maps `@patchwork/at-lexicons` to its validators
so clients can validate records without loading the Node file reader.

Run `npm run test:unit -- client-boundary` from the repository root to check
the mobile entry point, wire schemas and validators and to exercise the
rejected imports. The web build checks the application graph before tree shaking.

### Private connection readback

Use `connection-mine.json` and `connection-messages.json` for an active participant.
After completion, `connection-closed.json` keeps the counterpart and completion time.
Only active connections can open direct chat. Refresh coordination after a retry.
A block in either direction removes the pair's offers and connections from the list.
The conversation list omits inaccessible threads. A saved message URL or cursor
returns HTTP 409 after a block, as in `connection-inaccessible.json`. The request ID
varies per response. Clear the thread, cursor, draft and pending retry on loss of access.

## Volunteer profile (#266)

`volunteer-profile` is the `GET /at/volunteer-profile?uri=…` response body for
its owner. `volunteer-profile-save` is the matching `PUT` body, and
`volunteer-profile-conflict` is the HTTP 400 body for a save whose
`expectedCid` is no longer current. `mobile-volunteer-contracts.test.ts` binds
all three to the profile record client and command service. The server rounds the
position of the service area to its stated precision.

A save replaces the whole record. Read the current profile, change what the
member edited and send back the fields the app does not show. No route returns
a member's own profile without its URI; find it in `/query/volunteers` by
`authorDid`.

## Offers, asks and pickups (#270)

All need a session. The answers are for two fictional accounts: an owner with a
request for groceries, and a helper.

| Fixture | Use |
| --- | --- |
| `coordination-post` | `GET /query/aid-post` for the request |
| `coordination-owner`, `coordination-responder` | `GET /coordination/mine` for each side. The owner's pickup has two places and one is taken. |
| `coordination-offer-sent`, `coordination-offer-accepted` | `POST /coordination/offers` and an accepting `POST /coordination/offer-decisions` |
| `coordination-pickup-saved` | `POST /coordination/pickups` with `set-capacity` |
| `coordination-suggestions` | `POST /coordination/matches` |
| `coordination-refusals` | Status and code of each refusal an app explains |

App rules:

- Read `/coordination/mine` again after every change, refused or not, and show
  what it says. A repeated Idempotency-Key brings back the first answer, which
  may no longer be true.
- If the answer to a change got lost, retry with the same key and body. After a
  refusal, use a new key.
- An offer to a pickup without a free place is stored and waits. The server
  refuses to accept it (`PICKUP_FULL`). Only the owner sees the places.
- The counterpart's identity is in `connections`, and only after acceptance.
- A suggested volunteer is anonymous, and no route sends them a request. Say so.
  A suggested resource has the address of its public listing. Do not show `score`.

`services/api/src/coordination-wire-contracts.postgres.test.ts` binds them to the
real handlers and services on PostgreSQL. Run
`node scripts/test-database.mjs coordination-wire`.

## Inbox and accepted connections (#274)

All need a session. The IDs match across these files.

| Fixture | Use |
| --- | --- |
| `inbox-mine` | `GET /coordination/mine` for the owner while the connection is active |
| `inbox-connection-completed` | The owner's `POST /coordination/connections` with `complete` |
| `inbox` | The owner's `GET /inbox` afterwards |
| `inbox-read` | `POST /inbox/read` for the first entry |

App rules:

- `GET /inbox` sends the newest 100 entries and has no cursor. `unread` counts
  only the entries it sent.
- `actionUrl` is a path on the website. Follow only the paths the app knows.
- Read `/coordination/mine` before completing or cancelling a connection, and
  again afterwards.

The same PostgreSQL test as above binds them.

## Outcomes (#299)

All need a session.

| Fixture | Use |
| --- | --- |
| `outcome-recorded` | The owner's `POST /outcomes` for a completed connection, with a safety flag (201) |
| `outcomes-mine` | The owner's `GET /outcomes/mine` afterwards |
| `outcome-refusals` | Status and code for each reason an outcome is refused |

App rules:

- An outcome is allowed only on a `completed` connection, once for each
  participant. There is no route to change it.
- A block, whoever made it, does not refuse an outcome, and
  `GET /coordination/mine` keeps the completed connection. It leaves out blocked
  connections in any other state, and all offers between the two.
- Closing or deleting an account removes its connections, so an outcome for one
  answers `missing`.
- `GET /outcomes/mine` returns only what the caller recorded. The other
  participant never sees it.
- A `safety-concern` tag opens a moderator case with the outcome and rating. The
  case has no comment and no participant DIDs.
- After a lost answer, keep the key and read `/outcomes/mine`. A changed
  outcome needs a new key.

The same PostgreSQL test as above binds them.

## Chat with an accepted connection (#277)

All need a session. The member is `did:plc:alice`. The IDs match across these files,
and the connection is the one in `inbox-mine`.

| Fixture | Use |
| --- | --- |
| `chat-opened` | `POST /chat/conversations` with `{"kind":"direct","connectionId":…}` |
| `chat-conversations` | `GET /chat/conversations` afterwards |
| `chat-messages` | `GET /chat/messages`: one read, one removed and one new message |
| `chat-sent` | `POST /chat/messages` |
| `chat-read` | `POST /chat/read` |
| `chat-removed` | `POST /chat/messages/redactions` for the member's own message |
| `chat-reported` | `POST /chat/reports` |
| `chat-refusals` | Status and code of each refusal an app explains |

App rules:

- `lastReadSequence` in the answer to opening a conversation is always 0. Read it
  from the list.
- `POST /chat/read` marks every message up to the one it names. Name one only when
  all unread messages before it were shown.
- Use the Idempotency-Key as `clientMessageId` and keep both until the server gives
  a clear answer. `IDEMPOTENCY_KEY_REUSED` means that an earlier version of the
  text arrived.
- The first six refusals mean that the member has no access any more. Clear the
  messages and the unsent text, and do not say which side caused it.
- `body` is null once a message was removed. The server can read messages, so do
  not call the chat end-to-end encrypted.

`mobile-member-contracts.test.ts` binds them to the real handler and service over
SQL doubles.

## Chat in group rooms and about join requests (#283)

The requests are the same as above, with these differences. The member is
`did:plc:alice`. The group, room and request are the ones in `group-mine` and
`group-join-requests`.

| Fixture | Use |
| --- | --- |
| `chat-room-opened` | `POST /chat/conversations` with `{"kind":"group","roomId":…}` |
| `chat-group-conversations` | `GET /chat/conversations`: a room and the member's own request to join |
| `chat-room-messages` | `GET /chat/messages`: authors who closed their account, left, and are still there |
| `chat-group-refusals` | Status and code for each way access to a room or a request's conversation ends |

App rules:

- The server makes the conversation about a request together with the request. Open
  it with the `conversationId` from `GET /groups/join-requests`, which is null once
  the request is decided or has expired.
- For a conversation about a request, the server answers `GROUP_NOT_FOUND` to
  everyone who is not the applicant, the owner or a moderator. It means the same as
  the `CHAT_` codes: clear the messages and the unsent text. Show the same sentence
  for all of these codes, because this one tells an ordinary member that there is a
  request.
- `authorDid` is null when that person closed their account.
- A room keeps its messages for people who join later. Tell members so.
- An inbox item of the type `chat` has the conversation's kind in `metadata.kind`.
  Do not open a kind you do not know.

`group-chat-wire-contracts.postgres.test.ts` binds them to the real handler and
service over PostgreSQL. It makes every refusal happen.

## Account export and closure (#303)

`account-export` is the `GET /account/export` answer, `account-closed` the answer
to both `POST /account/deactivate` (body `{}`) and `POST /account/delete` (body
`{"confirmDeletion":true}`), and `account-closure-refusals` the status and code of
each refusal. The export holds private data: do not cache, back up or log it.

A repeat of an accepted closure can answer with `status` alone. The closure also
ends the session, so after a lost answer the next request gets 401. That does not
prove that the account is closed. Repeat with the same Idempotency-Key, or check
the session: if it still works, the account is open.

`account-privacy-handler.postgres.test.ts` compares the field names, exclusions and
refusals with the real handler and service.

## Map files (#573)

`map-files` is the website's `/map-files.json`: the current map archive and the
folder with the boundary files, both as paths on the website. The website's build
writes it and nobody needs to sign in. `apps/web/src/config.test.ts` compares the
fixture with the code that writes it.

- Read it each time a map opens, because the archive's name changes with its content.
  Do not build the name into the app.
- Boundary files are `states.json` and, for each state's two-digit FIPS code,
  `<code>-county.json` and `<code>-zip.json`. A phone may keep them for a day and
  then has to ask whether they changed.
- Refuse a path that does not start with a single `/`, so the map cannot be sent to
  another site.

## Request map (#293)

`request-map` is the `GET /query/map` answer: how many requests and offers match,
and how many are in each published ZIP or county. It takes the filters of
`/query/feed`. `mobile-wire-contracts.test.ts` compares it with the real handler, and
`query-service.postgres.test.ts` compares its fields with the real query.

- `postalCode` and `countyId` name the published area. Draw that area. The cell's
  own point and radius are not the place of any person.
- A cell without a ZIP has a county only. Requests with neither are in
  `requestCount` and not in `locatedRequestCount`.
- `truncated` means that there are more areas than the answer holds.

## Map of places (#307)

`resource-map` is the `GET /query/resource-map` answer: the approved public
addresses in the asked view, with the filters of `/query/directory`.
`mobile-wire-contracts.test.ts` compares it with the real handler, and
`query-service.postgres.test.ts` compares its fields with the real query.

- `mapZoom`, `west`, `east`, `south` and `north` are required. `west` may be greater
  than `east`, across the date line.
- `total` counts all matches. `mapped` counts those with an approved address in the
  view. The others have no point here, and an app must not make one up.
- The server never leaves out a cell. It makes the cells larger instead.
- A cell is one place, several places at one address, or several addresses. The last
  kind has no `members`. The first two name at most 20, so `count` can be higher.
- Approvals end. Draw only the newest answer, and do not store it.

## Exact-location session (#253)

| Fixture | Use |
| --- | --- |
| `location-session-relay` | `GET /location/session`, and `POST /location/consent` once both agreed, with relay settings |
| `location-session-direct` | The same without a relay. Only the website gets a session like this. |
| `location-refusals` | `relayUnavailable`: the answer to an app's `POST /location/consent` when the server has no relay |

App rules (ADR-0007 has the rest):

- `session` is `null` until both people have agreed. After it ends, the proofs are `null`
  and `iceServers` and `iceTransportPolicy` are missing.
- Without `iceServers`, or with a policy other than `relay`, do not connect. Show the same
  state as for `relayUnavailable`. No consent was stored in that case.
- Pass `iceServers` on as it is. Keep it in memory only, never log it, and drop it with the
  proofs.
- Give up 25 seconds after the connection starts, then call `/location/revoke`. The server
  accepts one answer per session, so starting again needs a new one.

`exact-location-synthetic-caller.test.ts` binds them to the real handler and service.

## Phone registration (#291)

`POST /notifications/installations` registers the phone for the signed-in
account. `DELETE` on the same path removes it. Both need the bearer session and
current policy consent. Neither needs a CSRF token.

| Fixture | Use |
| --- | --- |
| `notification-installation-apns` | iOS request. `environment` is `sandbox` or `production` and must match the build's push entitlement. The token is lowercase hex. |
| `notification-installation-fcm` | Android request. It has no `environment`. |
| `notification-installation-registered` | 201 response to either request |
| `notification-installation-removal`, `notification-installation-removed` | Request to remove one phone and its response. An empty object `{}` removes every phone of the account. |
| `notification-installation-conflict` | 409 response when another account holds the token |

`deliveryAvailable` is `true` only if this server can send to the phone's own
platform and, on iOS, to its `environment`. The server needs FCM credentials for
Android and an APNs key for iOS. A 201 response means the token is stored. Do not tell the member that notifications work
because of it. `GET /notifications/channels` lists the account's phones under
`phones`, each with its own `deliveryAvailable`.

App rules:

- Generate `installationId` as a random UUID (version 4) for this purpose only.
  Do not derive it from the device. Treat it like a password: whoever has it can
  move this phone to their account. Do not log it. Keep it out of backups and
  device transfers, because a second phone with the same ID replaces the first.
- Unknown fields are refused, so do not send a device model or advertising ID.
- Register after every sign-in, whenever the system gives a new token, and when
  the app opens with a valid session. Registration belongs to the session that
  made it last, and it ends 30 days after the last one.
- Register only after the member turned on push in their preferences. Otherwise
  the answer is 409 `PUSH_OPT_IN_REQUIRED`.
- Send a new `Idempotency-Key` for each registration, and reuse it only to retry
  the same request. A key from before a sign-out gets 409 `IDEMPOTENCY_KEY_REUSED`.
- Send `DELETE /auth/session` on sign-out even if the session has expired. The
  answer is then 401, and the registration still ends. If the phone is offline,
  keep the token until the request gets through, or the phone stays registered.
- On `INSTALLATION_OWNERSHIP_CONFLICT`, get a new token from the system and
  register again. This can happen when the app lost its installation ID while
  another account was still registered on the phone.

`notification-installations.test.ts` runs the real handler against these
fixtures. `native-installations.postgres.test.ts` covers rotation, account
switching, sign-out and deactivation on PostgreSQL. Neither contacts APNs or FCM.

## Notifications and links (#301)

| Fixture | Use |
| --- | --- |
| `notification-list`, `notification-list-archived` | `GET /notifications` with `filter=all` or `filter=archived`. `nextCursor` is missing on the last page. |
| `notification-changes` | Answers to `/notifications/read`, `/notifications/read-all` and `/notifications/archive` |
| `notification-channels` | `GET /notifications/channels`: `none` for a new account, `active` with a confirmed address and two phones |
| `notification-email` | Answers to adding, confirming and removing an email address |
| `notification-refusals` | The refusals an app must explain |
| `app-links` | Every path that opens a screen, and paths that must not |

`mobile-notification-contracts.test.ts` binds them to the real handler and service.

App rules:

- Both apps test every line of `app-links`. `links` may come from outside the app. `notifications`
  are the server's own targets and only count when they come from `GET /notifications`.
  `browser` never opens a screen from an outside link.
- A push message carries a notification ID. Look that ID up in the signed-in member's list
  and open the target you find there. Never open anything the message itself names. There is
  no request for one notification, so page through the list and then the archive.
- A link only opens a screen. It must not sign in, accept, join, send or change anything.
- The confirmation mail links to `/notifications?emailToken=…` on the website. That address
  stays in the browser; an app may offer a field for the pasted link.

## Editing the services at a listing (#490)

| Fixture | Use |
| --- | --- |
| `listing-detail-full-services` | A published listing whose `serviceProfile` uses every field of the schema |
| `listing-edit-services-request` | `PUT /organizations/public-resource` that changes one service, reconfirms another and adds a third |
| `listing-edit-services-published` | The `serviceProfile` published for it. `NOW` and `NOW+30d` stand for the save time and 30 days later. |
| `listing-edit-refusals` | `editServicesChanged` and `editServicesListingChanged` share one code: read the listing again. `editBadReconfirmation` names a service that is not in the profile. |

Send `serviceProfile` only when the member changed service details; the server
keeps the published ones without it. Invalid input gets 500 with no field names,
so check it before sending. `stewardship-wire-contracts.postgres.test.ts` binds
these to the real handler and services.

`discovery-resources-nearby` (#476) is the directory answer for a resource with a
public approximate point. The app measures distance from it, because the
directory sends none; `feed-area` covers the `distanceKm` the feed does send.

## Safety queue and pausing Patchwork (#474)

| Fixture | Use |
| --- | --- |
| `moderation-queue` | `GET /moderation/queue`. It has no pages. `POST /moderation/state` answers with one of its items as `item`. |
| `moderation-decided` | Answer to `POST /moderation/policy/apply` |
| `moderation-audit` | `POST /moderation/audit` after that decision. `idempotencyKey` is the header the sender used, so an app can find its own decision after a lost answer. |
| `moderation-conflict` | 409 when `expectedUpdatedAt` is not the case's current `updatedAt`. Nothing was changed. |
| `moderation-transitions` | Every state a case can be in and where each action leads. `null` means that the server refuses. A state is `[queueStatus, visibility, appealState]`. Closing an appeal as rejected also makes the content visible. |
| `moderation-pause-request` | `POST /maintenance/declare` |
| `maintenance-override` | `GET /maintenance` while an environment setting keeps the pause on |
| `moderation-refusals` | Refusals of these routes |

`service-status-running` and `service-status-paused` also have the shape of
`GET /maintenance`. The answers to a pause and a resume leave out
`environmentOverride`, so read the state again afterwards. The API stores each
answer to a POST, so send a new `Idempotency-Key` for every read.

`moderation-wire-contracts.postgres.test.ts` binds these to the real worker,
gateway and maintenance service. `moderation.mobile-cases.test.ts` binds the
transitions, and the Android unit tests run the same table.

## Reviewing corrections, claims and service details (#484)

| Fixture | Use |
| --- | --- |
| `listing-review-corrections` | `GET /resource-corrections/review?page=1`. The third item came through a link to a provider: `provider_answer.patch` holds what they changed, and a `contact` without `phone` removes the number. |
| `listing-review-claims` | `GET /organizations/resource-claims` for a reviewer. Everyone else gets `reviewer: false` and only their own claims. |
| `listing-review-services` | `GET /admin/source-refresh/directory-evidence/services` |
| `listing-review-evidence` | `POST /admin/source-refresh/directory-evidence` for one service. `review` is the last decision, and its states count instead of those in `assertion.evidence`. `collectedBy` says who collected the fact: `you`, another `account`, a `source` with its name, or `null` when nobody recorded it. The server refuses a decision on a fact the reviewer collected. |
| `listing-review-requests` | Bodies of the decisions |
| `listing-review-decided` | Their answers |
| `listing-review-refusals` | Refusals of these routes |
| `listing-review-transitions` | Every state of a fact and why the server refuses each decision. `null` means that it accepts. |

Corrections and facts are decided on a revision, and a repeated request gets 409
even with the same `Idempotency-Key`. Claims are replayed by key and have no
revision; the server only checks their status.

`listing-review-wire-contracts.postgres.test.ts` binds these to the real handlers
and services. `listing-review.mobile-cases.test.ts` binds the transitions, and the
Android unit tests run the same table.

## Reviewing changes from public sources (#496)

| Fixture | Use |
| --- | --- |
| `source-review-pending` | `GET /admin/source-refresh/candidates?status=pending&page=1`, one item of each kind. A new listing has no `before`; a listing missing from the source has no `before`, `after` or `evidence`. |
| `source-review-resolved` | The same with `status=resolved`: a dismissed change with its reason, and one replaced by a newer reading |
| `source-review-requests` | Bodies of the two decisions |
| `source-review-decided` | Their answers |
| `source-review-refusals` | Refusals of these routes |

Dismissing names the `updatedAt` that was seen. Applying names only the change,
because the server compares the listing and the source itself. Neither is
replayed by `Idempotency-Key`.

`source-review-wire-contracts.postgres.test.ts` binds these to the real handlers
and service.

## Reviewing verification evidence and exact addresses (#492)

| Fixture | Use |
| --- | --- |
| `evidence-review-queue` | `GET /verification/review`: open applications, approvals that end within 30 days, their evidence with the state of each file, and open appeals |
| `evidence-review-addresses` | `GET /verification/exact-address/review`: requests that wait or are quarantined, with the address |
| `evidence-review-requests` | Bodies of the decisions, including `POST /attachments/review` |
| `evidence-review-decided` | Their answers. `addressHeld` answers an approval while the organization or the listing has no active verification: status 200, but the address was quarantined and not approved. |
| `evidence-review-refusals` | Refusals of these routes |

`expectedUpdatedAt` and `expectedStatus` are optional. With them the server
refuses a decision about a case that changed after it was read. Decisions under
`/verification` are replayed by `Idempotency-Key`; `/attachments/review` is not.
The exact address must not reach a list, a log or saved state.

`evidence-review-wire-contracts.postgres.test.ts` binds these to the real handlers
and services.

## Gifts (#481, #482)

| Fixture | Use |
| --- | --- |
| `support-tiers` | `GET /support/tiers` with giving switched on. The apps read only `paymentsEnabled`. |
| `support-tiers-off` | The same with giving switched off |
| `account-support` | `GET /account/support`: past gifts, monthly gifts and one recipient that can be managed |
| `account-support-empty` | The same for a member who has not given |

The apps show no tier name or recognition setting, and they never call
`/support/checkout` or `/support/portal`. A status they do not know is shown as
unknown. `mobile-support-contracts.test.ts` binds these to the real handler and
service. All gifts are fictional.

## Invitations, provider links and donations (#497, #498)

| Fixture | Use |
| --- | --- |
| `admin-tools-invitations` | `GET /admin/signup-invitations`: a new, a used, a revoked and an expired invitation |
| `admin-tools-invitation-created` | The answer (201) to a new invitation. `url` appears only here. |
| `admin-tools-provider-links` | `GET /resource-corrections/links`, one link of each status |
| `admin-tools-provider-link-created` | The answer to a new link. `token` appears only here, and the app builds `/confirm-listing#token=…` from it. |
| `admin-tools-payment-recipients` | `GET /moderation/payment-recipients`: suspended, active and in setup |
| `admin-tools-requests` | Bodies of the changes |
| `admin-tools-decided` | Their answers. `alreadySuspended` answers a second suspension: status 200, but the first reason stays and nothing is recorded. |
| `admin-tools-refusals` | Refusals of these routes. `invitationsOff` and `paymentsOff` come from a server without the service. |

No route here reads `Idempotency-Key`. A repeated create makes a second
invitation or link. The codes are secrets: they must not reach a log or saved
state.

`admin-tools-wire-contracts.postgres.test.ts` binds these to the real handlers and
services. It compares the two answers for a missing service with the source of the
entry point.
