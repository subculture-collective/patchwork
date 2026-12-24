# Map files for the native apps

The styles, fonts and licenses the Android map packages (#293). The iOS app can
use the same files (#292). [ADR-0006](../../docs/architecture/adr/0006-native-map-rendering.md)
has the reasons.

| File in `assets/` | Content |
| --- | --- |
| `map/style-{light,dark}-{en,es}.json` | MapLibre styles for one appearance and language, with the web map's colors in light |
| `map/overlays.json` | Colors of the areas and numbers an app draws on top |
| `map/state-bounds.json` | West, south, east and north of each state, to know which boundary files the screen needs. Alaska's west is below -180 |
| `map/Noto Sans *.pbf` | Letters for the labels: Latin and punctuation only |
| `licenses/*.txt` | Licenses the apps must show |

A style names its archive `pmtiles://ARCHIVE`. Replace that with the full address
from the website's `/map-files.json`. Letters are read from `asset://map/`.

`src/build.mjs` writes everything in `map/` except the letters. Do not edit those
files. After a change to the script, the web palette or `@protomaps/basemaps`:

```sh
node packages/mobile-map/src/build.mjs
npx vitest run packages/mobile-map
```

The test fails when a file is out of date, points to another site, uses a font that
is not packaged, or has text or lines with too little contrast.

The letters come from [protomaps/basemaps-assets](https://github.com/protomaps/basemaps-assets)
at commit `028c18f713baecad011301ff7a69acc39bcc2ae7`. To make them again, save
`fonts/Noto Sans {Regular,Medium,Italic}/RANGE.pbf` for the ranges `0-255`,
`256-511`, `512-767` and `8192-8447` as `Noto Sans Regular-RANGE.pbf` and so on in one
folder, and run the script with `--glyphs FOLDER`.

Land cover is not drawn, because its source (ESA WorldCover) needs its own credit.
