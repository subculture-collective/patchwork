# ADR-0006: Draw the native maps with MapLibre Native

- Status: Accepted; drawn on an Android emulator and an iOS simulator, not on a phone
- Date: 2026-12-24
- Decision source: time-boxed spike for [#252](https://github.com/subculture-collective/patchwork/issues/252)
- Builds on: [ADR-0005](0005-separate-native-mobile-apps.md), [postal geography](../postal-geography.md)
- Used by: #292 and #293 (request map), #305 and #307 (resource pins)
- Spike code, never merged: [`c6826a4e`](https://github.com/subculture-collective/patchwork/tree/c6826a4e2dd9ffeca58cfc787de7ddac7670cd88)

## Context

The web map draws one versioned PMTiles archive of the United States with
Leaflet and `protomaps-leaflet`, and lays Census boundary files over it. The
native apps need the same map without a WebView, a tile service from another
company, or a second copy of the geography.

The archive is 432,669,020 bytes with vector tiles for zoom 0 to 10. A client
must read small byte ranges of it. The question was whether a pinned MapLibre
Native SDK can do that on both platforms, draw the ZIP, county and resource
layers over it, credit the sources and stay within reasonable memory.

## Decision

1. Use MapLibre Native, with exact versions.

   | Platform | Package | Version |
   | --- | --- | --- |
   | Android | `org.maplibre.gl:android-sdk-opengl` | 13.8.1 |
   | iOS | `https://github.com/maplibre/maplibre-gl-native-distribution`, product `MapLibre` | 7.1.0 |

   Do not use a version range or Maven's "latest", which points to a
   prerelease. Android 13.8.1 needs API 23 and iOS 7.1.0 needs iOS 15.5; the
   apps already require newer systems.
2. On Android, use the OpenGL ES package. The default `android-sdk` draws with
   Vulkan. It is larger, used more memory while a map was open, and its manifest
   requires Vulkan, so Google Play would hide the app from phones without it.
3. Read the existing archive in place through `pmtiles://https://…`. Do not
   convert it, copy it into the apps or add a tile server.
4. Keep one style per appearance and language as MapLibre style JSON. Generate
   it in this repository and use the same files in both apps.
5. Load boundary files by URL as GeoJSON sources, only for the states on
   screen. Never load all ZIP files. On both platforms a boundary file that
   cannot be loaded must not take the basemap away.
6. Show the credit text next to the map at all times, and list the SDK's
   licences in the app.
7. Keep the list as the complete alternative to the map. The SDKs do not
   expose areas, counts or pins to screen readers.

## Licences and credits

Both SDKs use the BSD 2-Clause licence. Their binaries also contain other
libraries, such as FreeType, HarfBuzz and Boost. Each app needs an open source
licences screen with the SDK's licence and its `LICENSES.core.md`.

This text must be visible on the map without a tap, in every language:

> © OpenStreetMap contributors · Protomaps · Boundaries: US Census Bureau, 2020

It must lead to `https://www.openstreetmap.org/copyright`. The SDK's ⓘ button is
not enough: it hides the credit until someone taps it, which the
[OpenStreetMap guidelines](https://osmfoundation.org/wiki/Licence/Attribution_Guidelines)
do not accept. It also lists only the credit inside the archive, which names
OpenStreetMap and not the Census boundaries.

The basemap style comes from `@protomaps/basemaps` (BSD 3-Clause, design CC0).
The Noto Sans glyphs use the SIL Open Font License, which must be in the
licences screen too.

Neither SDK's source contains telemetry. The iOS package declares no tracking
and no collected data. On iOS, always create the map with a style: without one
it asks `demotiles.maplibre.org` for a default. The Android package adds
`ACCESS_FINE_LOCATION` and `ACCESS_WIFI_STATE` to the app; the map works without
them. Remove `ACCESS_WIFI_STATE` with `tools:node="remove"`. Keep
`ACCESS_FINE_LOCATION`: since #289 the app declares it itself for exact-location
sharing, and the map must not ask for it.

## Converting the web style

| Web map | Native map |
| --- | --- |
| Paint and label rules in `basemap-theme.ts` | `layers()` from `@protomaps/basemaps` 5.7.2 with the same colours, written to style JSON |
| Leaflet zoom, 256-pixel tiles | MapLibre zoom, 512-pixel tiles: **always one less** |
| States below 7, counties 7 to 9, ZIPs from 10 | States below 6, counties 6 to 9, ZIPs from 9 |
| Browser fonts | Glyph files in the app, `asset://{fontstack}-{range}.pbf`, the same names on both platforms |
| No icons or road shields | None, so no sprite is needed |
| English labels only | One style per language; the spike drew English and Spanish |
| No dark map | Protomaps' dark colours, which need tuning |

- **Glyphs.** Nine files (three weights of Noto Sans, Latin and punctuation)
  take about 800 KB, or 470 KB compressed. The tiles also hold names in other
  scripts. A missing glyph range is logged, and the rest of the map still draws.
- **Dark colours.** Place names were hard to read on the default dark style.
  The product issues must choose colours that pass a contrast check.
- **Land cover.** The spike left out the `landcover` layer. That data comes from
  ESA WorldCover under CC BY 4.0 and would need its own credit.

## Boundaries, counts and pins

States, counties and ZIPs are GeoJSON sources with a URL. The SDK downloads and
parses them in native code, so Android's Java heap stayed at 12 MB or less.
Counts are a text layer on the published ZIP reference points, and approved
public places are a circle layer. A tap at the reference point of ZIP 60637
returned that ZIP.

| File | Size |
| --- | --- |
| All states | 0.5 MB |
| All counties, 56 files | 4.6 MB |
| All ZIPs, 56 files | 66.3 MB |
| Largest ZIP file, Texas | 4.6 MB |
| Illinois ZIPs | 2.0 MB |

Illinois ZIPs, counties, counts and pins added about 47 MB to the memory of the
basemap alone. Texas used 11 to 21 MB more than Illinois. The national set is
14 times the size of the Texas file, so an app must drop a state's source when
it leaves the screen.

## Requests

The first view of Chicago took 12 to 15 range requests and 458 to 518 KB: the
header, the metadata, the two directory levels and six or seven tiles. The SDK
can ask for the same directory more than once while the first answer is on its
way. It keeps the directories in memory and the tiles in a 50 MB cache on disk.

iOS sent 14 range requests for 458 KB on the first view. Four of them repeated
a range. After the app was started again, the same area needed no tile request.
The boundary files were requested again each time, because the web server sends
them with `no-store`. The spike's style named the state, county and ZIP files
together, and the SDK loaded all three at every zoom, also where a zoom limit
hid the layer. An app must therefore add only the source of the level on screen.

**Without range support** there is no map. The SDK ignores the `200` status and
downloads the whole file for each request. The Android runs show two complete
downloads and then an empty background, and iOS did the same. With the national
archive that would be 865 MB. On Android the SDK logged an error, but neither
the "map failed" nor the "tile failed" listener was called. On iOS the map had
not become idle after 25 seconds; the spike did not record whether its failure
listener was called. The apps therefore need two protections:

- a time limit after which the map is replaced by the "map unavailable" state
  and the source is removed;
- a check before each release that the archive address answers
  `Range: bytes=0-126` with `206`. Production did on 2026-12-24.

**Offline**, after the map screen was closed and opened again, areas that were
already seen were drawn from the cache. New areas stay empty, or show enlarged
tiles of a lower zoom, and call the tile listener with an error. The boundary
files were missing offline, because the web server sends them with `no-store`.

iOS drew the basemap from the cache, even after the app was started again. It
also drew the counts and the pins, which were part of the style and not files to
load. The boundary lines were missing. In about 25 seconds the SDK asked
for each of the three boundary files 15 times, and the map never became idle.

So "idle" cannot tell the app whether a map works: a map with a good basemap may
never reach it. The time limit must wait for the basemap, and a missing boundary
file needs its own message. Take the source away after a failure, so the SDK
stops asking, and offer a button to try again.

MapLibre's offline packs do not support PMTiles, so the apps must not promise an
offline map.

The apps also cannot know the archive's address. Its name contains the file's
hash, and today only the web build knows it. An installed app keeps its build
for months, so the address must come from the server at run time.

## Accessibility

On Android the map is one element, described as "Showing a Map created with
MapLibre", plus the ⓘ button. The spike found no elements for areas, counts,
labels or pins.

On iOS the map is an element labelled "Map" with the value "Zoom 11x". It holds
two buttons: "Compass", with the value "north", and "About this map". Nothing
describes the areas, counts or pins, although the map showed eight counts and
five pins at that moment. The credit is there as text only because the app
itself puts it under the map. Both apps therefore need the same alternative:

- Give the map a translated description of the area that is shown.
- Offer every area, count and place in the list, with the same filters.
- Offer buttons for actions that otherwise need a pinch or a drag.
- Do not make any information or action available only on the map.

## Size

| | Added to one phone | Compressed |
| --- | --- | --- |
| Android, arm64, OpenGL ES | 11.1 MB | 3.9 MB |
| Android, arm64, Vulkan | 13.1 MB | 4.6 MB |
| iOS | 8.8 MB | 3.4 MB |

These are the sizes of the native libraries in the packages. Android adds about
0.8 MB of classes before shrinking. Ship an app bundle: an APK with all four
processor types carries all four libraries. The iOS package is a 167 MB
download for each clean build.

## What was measured

All runs used public Census files, invented counts and places, and a 1.8 MB
extract of Chicago from the same Protomaps build as production. The extract has
the same two directory levels as the national archive. A server inside the test
sent the production headers.

Android ran on an API 35 x86_64 emulator with software graphics. Memory is the
total PSS of the app in MB, after the map became idle.

| State | OpenGL ES | Vulkan |
| --- | --- | --- |
| Before the map | 62 | 62 |
| Basemap | 99 | 127 |
| Illinois ZIPs, counts and pins | 146 | 176 |
| Texas ZIPs | 167 | 206 |
| Map closed | 96 | 115 |
| Seconds to idle, basemap first load | 4.9 | 5.2 |

Both columns used the emulator option `-gpu lavapipe`. With other options the
same package differed by up to 27 MB in one state. While a map was open, OpenGL ES
used less than Vulkan in every run. These numbers leave out GPU memory, which
an emulator does not report.

<img src="images/0006-android-zip.jpg" width="270" alt="Android: Chicago with ZIP boundaries, eight invented counts, five invented places and the credit line">

**The emulator setting that CI uses now hides all text.** With
`-gpu swiftshader_indirect`, the OpenGL ES package drew everything except place
names and counts. `queryRenderedFeatures` still reported them, so the test
passed. The same build drew all text with `swangle_indirect` and with
`lavapipe`, and the Vulkan package drew it with every setting tried. An
[open MapLibre fix](https://github.com/maplibre/maplibre-native/pull/4625)
describes the same symptom on that software renderer. Map tests must use
`swangle_indirect` and compare pixels where text belongs.

Runs: [first Android run](https://github.com/subculture-collective/patchwork/actions/runs/51561291152),
[four Android combinations](https://github.com/subculture-collective/patchwork/actions/runs/51563315653).
Their screenshots and reports are kept for 30 days.

iOS ran on an iPhone 17 simulator with iOS 26.2. Memory is the app's physical
footprint in MB, after the map became idle. It was 21 MB before the map. Each
row is a new start of the app. Do not compare these numbers with the Android
table: the two systems count memory differently.

| State | Memory | Seconds to idle |
| --- | --- | --- |
| Basemap, first load | 69 | 4.8 |
| Illinois ZIPs, counts and pins | 103 | 1.6 |
| Counties | 80 | 1.3 |
| States | 75 | 1.0 |
| Texas ZIPs, no basemap in the extract there | 86 | 1.3 |
| Illinois ZIPs, dark, Spanish | 112 | 1.6 |

All place names and counts were drawn, and a tap at the reference point of ZIP
60637 returned that ZIP. The dark style was as hard to read as on Android.

<img src="images/0006-ios-zip.jpg" width="270" alt="iOS: Chicago with ZIP boundaries, eight invented counts, five invented places and the credit line">

Run: [iOS](https://github.com/subculture-collective/patchwork/actions/runs/51584198065).
GitHub shows it as failed. Two of its four tests hold the stages without range
support and offline. The map never became idle there, so the tests got no report
to read. All other stages passed.

## Consequences

- #292 and #293 use these versions, the shared style files and the zoom limits
  above.
- Two changes on the server come first: a way for the apps to read the current
  archive address, and versioned boundary files that a phone may cache.
- Someone must update both packages together and look at the rendered map again,
  because each platform has its own renderer.
- An open MapLibre issue reports
  [crashes on the old Adreno 304 GPU](https://github.com/maplibre/maplibre-native/issues/5199)
  with OpenGL ES. If tests on phones show such crashes, change the package to
  `android-sdk`; the app's code stays the same.

## Not proven

- Any physical phone: speed, battery, GPU memory and driver faults.
- The national archive read by a native app. Its headers and range answer were
  checked by hand, and only the extract was drawn.
- Slow or unstable mobile networks.
- The size of a store download.
- TalkBack or VoiceOver used by a person.
- iOS versions other than 26.2.
