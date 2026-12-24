import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { DEFAULT_MAP_TILE_URL, mapFiles, resolveMapTileUrl } from './config.js';

describe('web config', () => {
    it('defaults map tiles in dev and requires them in production', () => {
        const versionedUrl = `/tiles/us.${'a'.repeat(64)}.pmtiles`;
        expect(resolveMapTileUrl({}, false)).toBe(DEFAULT_MAP_TILE_URL);
        expect(
            resolveMapTileUrl({ VITE_MAP_TILE_URL: versionedUrl }, true),
        ).toBe(versionedUrl);
        expect(() => resolveMapTileUrl({}, true)).toThrow(
            'VITE_MAP_TILE_URL is required in production builds.',
        );
        expect(() =>
            resolveMapTileUrl(
                { VITE_MAP_TILE_URL: 'https://tiles.example/us.pmtiles' },
                true,
            ),
        ).toThrow('same-origin, content-addressed');
    });

    it('tells the apps where the map files are', () => {
        const fixture = JSON.parse(
            readFileSync(
                new URL(
                    '../../../packages/mobile-contracts/fixtures/map-files.json',
                    import.meta.url,
                ),
                'utf8',
            ),
        );
        expect(
            mapFiles(
                resolveMapTileUrl({ VITE_MAP_TILE_URL: fixture.archive }, true),
            ),
        ).toEqual(fixture);
    });
});
