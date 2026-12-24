# Android public discovery and cache

Implements the code portion of #261. The phone Browse surface offers requests,
offers, public resources, volunteers and organizations without requiring an
account. Search, category/status, demo/community filters, next/previous pages,
public details, provenance and unavailable/empty/loading states use native
English/Spanish resources. Member-authored content stays in its source language.

## Public API contract

The client uses only anonymous `GET` requests to `/query/feed`,
`/query/directory`, `/query/volunteers`, `/organizations`,
`/organizations/profile` and `/query/directory-resource`. Its HTTP client has
no cookies, bearer header, redirect following or shared HTTP cache. Organization
profiles can open linked public resources while retaining the selected dataset.
No member commands, chat, applications or private profiles use this cache.

Requests/offers use the existing feed `postType` filter. Category and status
filters follow each route's own vocabulary; volunteer status means availability.
Resource directory defaults, including its exclusion of libraries unless the
library category is selected, follow the current server API. Every list page is
bounded to 20 rows; future/unknown status values have an explicit unavailable
label, without inventing an actionable state. Missing legacy post type defaults
to request, and missing legacy origin to visitor-created.

This slice adds optional bounded server pagination to `GET /organizations`.
Supplying `page`, `pageSize` or `dataset` selects this response:

```json
{
  "organizations": [],
  "total": 0,
  "page": 1,
  "pageSize": 20,
  "hasNextPage": false
}
```

Page numbers are 1–100000, page sizes 1–100 and datasets `all`, `community` or
`demo`. Search text is at most 120 characters. Filtering/counts/pagination stay
in PostgreSQL with stable name/ID ordering. Callers that omit all three new
parameters retain the existing `{ organizations: [...] }` response, including
the web client's search-only requests. Native callers require this server
addition before live qualification; an older unpaged response produces an
explicit unavailable state rather than a partial or invented page.

Source and demo labels remain visible on cards and details. Public-source records
carry the non-participation/endorsement disclaimer, source name/URL and source
timestamps when present. A source timestamp does not establish current service
availability. Resource contact/hours/eligibility and public volunteer descriptions,
areas, capabilities and languages come from the public response. Exact addresses,
personal points, raw diagnostic messages and unknown response fields are omitted.

## Filters and area search

Resources filter by service, program, category, verification status and
libraries, with a distance for ZIP and position searches. Requests and offers
filter by type, category, urgency, age (`freshnessHours`) and status, and start
on open ones. Applied filters show as chips that come off singly or together.
The service and program lists copy `packages/shared/src/resource-services.ts`;
a unit test fails when they differ.

A ZIP is a five-character string, preserving leading zeroes. A county can be
entered with its state name (for example Cook County, Illinois);
ambiguous/unsupported input fails before a request is sent. Selecting both ZIP
and county is rejected.

## The phone's position

Search asks for `ACCESS_COARSE_LOCATION` only, after the person presses "Use my
location". The app also declares `ACCESS_FINE_LOCATION`, which only exact-location
sharing asks for (see `apps/android/README.md`). Search reads the platform `LocationManager` once
(a fix up to five minutes old, or a new one within 15 seconds), rounds it to two
decimals and holds it in the view model only. A search by position skips the
cache for reading and writing, because the request address contains the
position. The position is dropped when the person searches by ZIP or county,
clears the area, or the process ends. Refusal, location off, no fix, a timeout
and airplane mode are each explained, and ZIP search still works.

A signed-in member who saves a search for public resources near the phone keeps
that two-decimal point with their account, as the web app does (#488). The screen
says so beside the Save button. Searches around a saved point skip the cache too.

The server orders results and matches the words. It sends a distance for
requests and offers searched from a point, but none for resources, so the app
measures those from the searched point with the web app's formula.

Gradle bundles the repository's maintained Census 2020 postal, county and name
indexes directly as generated assets. There is no second editable geography
copy. ZIP feed filtering uses `postalCode`; county feed searches and resource
area searches use the public area's representative point and a bounded radius.
They are nearby searches, not county-boundary membership tests or personal
coordinates. Volunteer/organization APIs have no area filter, so those controls
are absent there.

## The map

Requests and offers can be shown on a map (#293). It uses the list's filters, and
the counts come from `/query/map`. The map starts with states. Choosing one shows
its counties, choosing a county shows its ZIPs, and choosing a ZIP filters the
list. The buttons under the map do the same as a tap, so the map is not needed for
any of it.

- **What it draws.** Published states, counties and ZIPs only, with each number at
  the area's published reference point. It draws no request, person or position.
  In a search by the phone's position or a saved point, it shows all areas and says so.
- **What it reads.** Each time it opens, it reads `/map-files.json` from the web
  app's site and accepts only paths on that site. Its HTTP client then reads the
  archive and the boundary files and nothing else. It sends no cookies or phone
  details, and follows no redirects.
- **What the site learns.** The archive ranges and boundary files it is asked for
  show which part of the country someone looks at.
- **What the phone keeps.** MapLibre keeps up to 50 MB of the map on disk in the
  app's private files. The app does not store the place or the zoom.
- **Memory.** Boundary files are loaded for the states on screen and dropped when
  the state leaves it.
- **When it fails.** If the map cannot start, or draws nothing within 20 seconds,
  the page says so and keeps the area buttons and the list. A server that ignores
  byte ranges counts as a failure, because the whole archive would be downloaded.

The archive is not available offline.

### Places

Public resources have the same List and Map switch (#307), and Home links to the
map. `/query/resource-map` answers with the approved public addresses in the view.
The server alone decides which places have one.

- **What it draws.** A circle for each address in the server's latest answer. Several
  addresses close together are one circle with their number, and choosing it zooms
  in. Places without an approved address are in the list only.
- **When an approval ends.** The circle goes with the next read. The map reads again
  after each move, and when it comes back to the screen. A new search, a failed read
  or leaving the map removes all circles. The answer is never stored.
- **Places at one address.** They open as a list of at most 20. The app reads each of
  them again for its source and checks, and leaves out those the server no longer has.
- **What is not shown.** The page says how many places are in the view and how many
  more match. Every circle is also a button under the map.
- **Search this area.** It searches the list around the middle of the map, rounded to
  about 1 km, as far as the corner of the view. The API searches up to 250 km, so the
  button is off for a wider view.
- **What the server learns.** Each read sends the edges of the view and the filters.
  A ZIP or county search sends that area's published reference point, as the list does.
  The phone's position and a saved search's point are not sent or drawn.
- **When it fails.** Without a base map, the buttons and the list still work. If the
  places cannot be read, the page says so and offers to try again.

## Bounded offline behavior

Only explicit `PublicCard`/`PublicPage` fields are serialized into
`cacheDir/public-discovery-v1`. Raw HTTP JSON is never persisted. Cache keys hash
the API base, route and all applied query/page/dataset parameters; searches by
position are not cached. Public fields
are limited to at most 20 pages of 256 KiB each (5 MiB total). The latest write
is retained while older pages are evicted. Temporary writes are atomic within
this cache and synchronized across requests; a storage failure cannot turn a
successful online response into an error.

A snapshot is usable only before 24 hours from its original fetch time.
Clock rollback, future timestamps, corrupt/oversized records and expired entries
are rejected; expired/corrupt records are deleted when read. Network/service
failure can show a valid snapshot with an explicit stale banner and original
fetch time. Fallback never refreshes the timestamp or silently returns an empty
success. Missing/expired cache yields a localized error. Invalid user queries
and missing resources are not hidden by cached success. Responses over 512 KiB
are rejected before decoding; native organization pagination avoids downloading
an entire catalog. Fresh public detail reads remain separate from stale lists.

The OS may clear this public cache. There is no offline outbox, automatic write,
translation service, private content cache or simulated successful member action.
Dates use the device's regional settings/timezone independently of app UI
language, as required by the native localization foundation.

## Verification and limits

On the development host, 2026-11-16 UTC, the deterministic tests cover:

- All server-owned feed goldens and new resource/volunteer/organization examples,
  legacy defaults, additions and unknown states.
- The named anonymous HTTP discovery journey, stale maintenance/error fallback,
  24-hour expiry, byte/count bounds, query isolation, and private-field canaries.
- ZIP/county lookup, leading zeroes, invalid input before network access,
  server-owned pagination and linked-resource dataset propagation.
- Production presenter/handler fixtures and optional organization pagination in
  disposable PostgreSQL, including stable disjoint pages and legacy web responses.

Final local checks passed: 13 discovery unit tests plus the configuration test
in each of Debug and Staging, Debug lint, both app APKs, instrumentation APK
compilation, 22 server unit/HTTP/fixture tests, four disposable PostgreSQL tests,
the API typecheck, 20 localization tests, resource validation and diff checks.
Review found the unbounded organization response and lost linked-resource
dataset; both were fixed and receive focused regression coverage.

The compiled UI suite adds public list/detail navigation, demo/stale labels,
unknown states, search/page controls without location permission, and distinct
loading/empty/maintenance screens. Shell localization layout tests inject their
own static discovery content so layout probes do not depend on HTTP timing.

The shared emulator crashed with SIGSEGV during the sign-in slice in this same
session. Its prescribed diagnostic retry also exited on signal 11 after boot;
no further device attempts were made. This PR remains a draft until its native
UI suite and interactive public-discovery/offline/language journey pass on an
acquired stable device. HTTP/unit/build results are separate from that gate.
No physical phone, real member journey, deployment or release signing is claimed.

Run the focused checks from the repository root:

```sh
rtk proxy env JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 \
  ANDROID_HOME=~/Android/Sdk apps/android/gradlew -p apps/android \
  --no-daemon --max-workers=1 -Dorg.gradle.jvmargs=-Xmx768m \
  :app:testDebugUnitTest :app:testStagingUnitTest :app:lintDebug \
  :app:assembleDebug :app:assembleStaging :app:assembleDebugAndroidTest
rtk proxy npx vitest run services/api/src/native-discovery-wire-contracts.test.ts \
  services/api/src/mobile-wire-contracts.test.ts services/api/src/http/organization-handler.test.ts
rtk proxy node scripts/test-database.mjs services/api/src/native-discovery-paging.postgres.test.ts \
  services/api/src/organization-service.postgres.test.ts
rtk proxy npm run typecheck -w @patchwork/api
rtk proxy python3 -B scripts/check_android_localization.py
```

After acquiring a stable device, run `:app:connectedDebugAndroidTest` with its
current `ANDROID_SERIAL`. Use the returned `agent-device` command for interactive
launches, input, settings and screenshots. No provider credentials are needed
for this anonymous public-discovery slice.
