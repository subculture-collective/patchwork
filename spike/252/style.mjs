// Writes the three spike styles from the web map's own colours. usage: node style.mjs OUT_DIR
import { readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
const root = new URL('../../', import.meta.url);
const modules = process.env.NODE_MODULES ?? new URL('node_modules', root).pathname;
const { layers, namedFlavor } = await import(pathToFileURL(createRequire(modules + '/x.js').resolve('@protomaps/basemaps')));
const archive = process.argv[3];
const out = process.argv[2];

// The web palette is not exported, so read it from its source.
const theme = readFileSync(new URL('apps/web/src/components/map/basemap-theme.ts', root), 'utf8');
const paper = Object.fromEntries([...theme.matchAll(/^ {4}(\w+): '(#\w{6})',$/gm)].map(m => [m[1], m[2]]));

const zips = JSON.parse(readFileSync(new URL('packages/at-lexicons/src/postal-index.json', root)));
// Invented request counts for eight Chicago ZIPs, placed at the published representative points.
const counts = { 60608: 4, 60622: 2, 60647: 7, 60618: 3, 60637: 12, 60644: 1, 60302: 5, 60201: 2 };
const point = (lat, lng, properties) => ({ type: 'Feature', properties, geometry: { type: 'Point', coordinates: [lng, lat] } });
const features = list => ({ type: 'geojson', data: { type: 'FeatureCollection', features: list } });
// Invented resources, not real places.
const places = [[41.8827, -87.6433], [41.9101, -87.6777], [41.8315, -87.6278], [41.7948, -87.5917], [41.9402, -87.6536]];

// Not drawn by the web map, or needing a sprite or another credit (landcover is ESA WorldCover, CC BY 4.0).
const dropped = new Set(['landcover', 'pois', 'roads_shields', 'roads_oneway', 'address_label']);
function basemap(flavor, lang) {
    return layers('protomaps', flavor, { lang }).filter(l => !dropped.has(l.id)).map(l => {
        const { 'icon-image': _i, 'icon-size': _s, ...layout } = l.layout ?? {};
        return { ...l, layout };
    });
}
function style(flavor, lang, dark, overlays) {
    const green = dark ? '#7fd1b2' : '#12664f', grey = dark ? '#8fa396' : '#78877c', ink = dark ? '#e8efe9' : '#172019', halo = dark ? '#101512' : '#fffdf7';
    const font = ['Noto Sans Medium'];
    const geo = file => ({ type: 'geojson', data: `__BASE__/geography/census2020/${file}.json` });
    return {
        version: 8,
        glyphs: 'asset://{fontstack}-{range}.pbf',
        sources: {
            protomaps: { type: 'vector', url: `pmtiles://__BASE__/tiles/${archive}` },
            ...(overlays && {
                states: geo('states'), counties: geo('__STATE__-county'), zips: geo('__STATE__-zip'),
                counts: features(Object.entries(counts).map(([id, count]) => point(zips[id][0], zips[id][1], { id, count }))),
                resources: features(places.map(([lat, lng], i) => point(lat, lng, { id: `resource-${i}` }))),
            }),
        },
        layers: [
            ...basemap(flavor, lang),
            // Web zooms 7 and 10 are 6 and 9 here: Leaflet counts 256 px tiles, MapLibre 512 px.
            ...(overlays ? [
                { id: 'state-fill', type: 'fill', source: 'states', maxzoom: 6, paint: { 'fill-color': green, 'fill-opacity': 0.09 } },
                { id: 'state-line', type: 'line', source: 'states', maxzoom: 6, paint: { 'line-color': green, 'line-width': 1 } },
                { id: 'county-fill', type: 'fill', source: 'counties', minzoom: 6, paint: { 'fill-color': green, 'fill-opacity': 0.05 } },
                { id: 'county-line', type: 'line', source: 'counties', minzoom: 6, paint: { 'line-color': grey, 'line-width': 1.5 } },
                { id: 'zip-fill', type: 'fill', source: 'zips', minzoom: 9, filter: ['in', ['get', 'id'], ['literal', Object.keys(counts)]], paint: { 'fill-color': green, 'fill-opacity': 0.24 } },
                { id: 'zip-line', type: 'line', source: 'zips', minzoom: 9, paint: { 'line-color': green, 'line-width': 0.6 } },
                { id: 'zip-count', type: 'symbol', source: 'counts', minzoom: 9, layout: { 'text-field': ['to-string', ['get', 'count']], 'text-font': font, 'text-size': 16, 'text-allow-overlap': true }, paint: { 'text-color': ink, 'text-halo-color': halo, 'text-halo-width': 2 } },
                { id: 'resource-pin', type: 'circle', source: 'resources', minzoom: 9, paint: { 'circle-radius': 7, 'circle-color': '#b5532a', 'circle-stroke-color': halo, 'circle-stroke-width': 2 } },
            ] : []),
        ],
    };
}
const light = { ...namedFlavor('light'), ...paper }, dark = namedFlavor('dark');
for (const [name, value] of Object.entries({
    'spike-base': style(light, 'en', false, false), 'spike-light-en': style(light, 'en', false, true), 'spike-dark-es': style(dark, 'es', true, true),
})) writeFileSync(`${out}/${name}.json`, JSON.stringify(value));
console.log(Object.keys(paper).length, 'web colours');
