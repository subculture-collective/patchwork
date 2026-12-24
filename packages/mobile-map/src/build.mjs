// Writes the map files both apps package: `node packages/mobile-map/src/build.mjs`.
// `--glyphs DIR` also trims the font files again, from the files named in README.md.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { layers, namedFlavor } from '@protomaps/basemaps';

const root = new URL('../../../', import.meta.url);
export const assets = new URL('../assets/map/', import.meta.url);

// The web palette is not exported, so read it from its source.
const theme = readFileSync(new URL('apps/web/src/components/map/basemap-theme.ts', root), 'utf8');
const paper = Object.fromEntries([...theme.matchAll(/^ {4}(\w+): '(#\w{6})',$/gm)].map(match => [match[1], match[2]]));

/** What the apps draw themselves on top of the base map. */
export const overlays = {
    light: { area: '#12664f', county: '#78877c', text: '#172019', halo: '#fffdf7' },
    dark: { area: '#7fd1b2', county: '#8fa396', text: '#e8efe9', halo: '#101512' },
};

const flavors = {
    light: {
        ...namedFlavor('light'),
        ...paper,
        // Two web label colours are too pale for small text.
        ocean_label: '#2f5a55',
        country_label: '#626a62',
    },
    // The web app has no dark map. Same order of emphasis: land recedes, labels and areas carry the map.
    dark: {
        ...namedFlavor('dark'),
        background: '#141916',
        earth: '#1b211d',
        water: '#20353a',
        park_a: '#1f2b23',
        park_b: '#22322a',
        boundaries: '#6f7d74',
        ocean_label: '#a9cbc6',
        city_label: '#e8efe9',
        city_label_halo: '#101512',
        subplace_label: '#b9c6bd',
        subplace_label_halo: '#101512',
        state_label: '#a7b5ab',
        state_label_halo: '#101512',
        country_label: '#a7b5ab',
        roads_label_minor: '#a7b5ab',
        roads_label_minor_halo: '#101512',
        roads_label_major: '#b9c6bd',
        roads_label_major_halo: '#101512',
    },
};

// Not drawn by the web map, or needing icons or another credit (landcover is ESA WorldCover, CC BY 4.0).
const dropped = new Set(['landcover', 'pois', 'roads_shields', 'roads_oneway', 'address_label']);

/**
 * One name per label, as on the web: the app's language, then English, then the local name if it
 * is written in Latin letters. The apps package Latin letters only.
 */
const name = lang => ['coalesce',
    ...new Set([lang, 'en']).values().map(code => ['get', `name:${code}`]),
    ['case', ['has', 'script'], '', ['get', 'name']]];
const plainName = (value, lang) => !Array.isArray(value) ? value
    : value[0] === 'case' && JSON.stringify(value).includes('pgf:name') ? name(lang)
    : value.map(part => plainName(part, lang));

export const style = (appearance, lang) => ({
    version: 8,
    glyphs: 'asset://map/{fontstack}-{range}.pbf',
    // The app puts the archive's address here, from `/map-files.json`.
    sources: { protomaps: { type: 'vector', url: 'pmtiles://ARCHIVE' } },
    layers: layers('protomaps', flavors[appearance], { lang }).filter(layer => !dropped.has(layer.id)).map(layer => {
        const { 'icon-image': _image, 'icon-size': _size, ...layout } = layer.layout ?? {};
        if (layout['text-field']) layout['text-field'] = plainName(layout['text-field'], lang);
        return { ...layer, layout };
    }),
});

/** West, south, east, north of each state. A state across the date line has a west below -180. */
export const stateBounds = () => {
    const states = JSON.parse(readFileSync(new URL('apps/web/public/geography/census2020/states.json', root), 'utf8'));
    return Object.fromEntries(states.features.map(({ properties, geometry }) => {
        const points = geometry.coordinates.flat(geometry.type === 'MultiPolygon' ? 2 : 1);
        const crosses = points.some(([lng]) => lng > 150) && points.some(([lng]) => lng < -150);
        const box = points.reduce(([west, south, east, north], [lng, lat]) => {
            const x = crosses && lng > 0 ? lng - 360 : lng;
            return [Math.min(west, x), Math.min(south, lat), Math.max(east, x), Math.max(north, lat)];
        }, [Infinity, Infinity, -Infinity, -Infinity]);
        return [properties.id, box.map((value, side) => (side < 2 ? Math.floor : Math.ceil)(value * 100) / 100)];
    }));
};

export const files = () => ({
    ...Object.fromEntries(['light', 'dark'].flatMap(appearance => ['en', 'es'].map(lang =>
        [`style-${appearance}-${lang}.json`, JSON.stringify(style(appearance, lang)) + '\n']))),
    'overlays.json': JSON.stringify(overlays, null, 2) + '\n',
    'state-bounds.json': JSON.stringify(stateBounds()).replaceAll('],', '],\n') + '\n',
});

// Letters with accents, the two apostrophes used in Hawaiian and Navajo names, dashes, quotes, bullet, ellipsis.
const kept = code => code < 0x180 || [0x2bb, 0x2bc, 0x2013, 0x2014, 0x2018, 0x2019, 0x201c, 0x201d, 0x2022, 0x2026].includes(code);

function varint(bytes, at) {
    let value = 0;
    for (let shift = 0; ; shift += 7) {
        const byte = bytes[at++];
        value += (byte & 127) * 2 ** shift;
        if (byte < 128) return [value, at];
    }
}
const encoded = value => value < 128 ? [value] : [(value % 128) | 128, ...encoded(Math.floor(value / 128))];
/** The fields of a protobuf message, as [number, whole field, content]. */
function* fields(bytes) {
    for (let at = 0; at < bytes.length;) {
        const start = at;
        let key, size;
        [key, at] = varint(bytes, at);
        [size, at] = varint(bytes, at);
        const content = (key & 7) === 2 ? bytes.subarray(at, at += size) : size;
        yield [key >> 3, bytes.subarray(start, at), content];
    }
}
/** The same glyph file with only the letters in [kept]. */
function trimmed(bytes) {
    const [[, , stack]] = fields(bytes);
    const parts = [...fields(stack)].filter(([number, , glyph]) =>
        number !== 3 || kept([...fields(glyph)].find(([id]) => id === 1)[2]));
    const body = Buffer.concat(parts.map(([, whole]) => whole));
    return Buffer.concat([Buffer.from([10, ...encoded(body.length)]), body]);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
    mkdirSync(assets, { recursive: true });
    for (const [file, text] of Object.entries(files())) writeFileSync(new URL(file, assets), text);
    const source = process.argv[process.argv.indexOf('--glyphs') + 1];
    if (process.argv.includes('--glyphs')) {
        for (const weight of ['Regular', 'Medium', 'Italic']) {
            for (const range of ['0-255', '256-511', '512-767', '8192-8447']) {
                const file = `Noto Sans ${weight}-${range}.pbf`;
                writeFileSync(new URL(encodeURIComponent(file), assets), trimmed(readFileSync(`${source}/${file}`)));
            }
        }
    }
}
