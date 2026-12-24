import { existsSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { assets, files, overlays, style } from './build.mjs';

interface Layer {
    id: string;
    paint?: Record<string, unknown>;
    layout?: Record<string, unknown>;
}

const luminance = (hex: string) => {
    const [red, green, blue] = [1, 3, 5].map(at => {
        const value = parseInt(hex.slice(at, at + 2), 16) / 255;
        return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * red! + 0.7152 * green! + 0.0722 * blue!;
};
const contrast = (one: string, other: string) => {
    const [light, dark] = [luminance(one), luminance(other)].sort((a, b) => b - a);
    return (light! + 0.05) / (dark! + 0.05);
};

describe('map files for the apps', () => {
    it('are the ones this repository generates', () => {
        for (const [file, text] of Object.entries(files())) {
            expect(readFileSync(new URL(file, assets), 'utf8'), `${file}: run node packages/mobile-map/src/build.mjs`)
                .toBe(text);
        }
    });

    it('read nothing from the network except the map archive', () => {
        for (const text of Object.values(files())) expect(text).not.toMatch(/https?:/);
        expect(style('light', 'en').sources).toEqual({ protomaps: { type: 'vector', url: 'pmtiles://ARCHIVE' } });
    });

    it('package every font the labels use', () => {
        const fonts = new Set(JSON.stringify(style('dark', 'es')).match(/Noto Sans [A-Z]\w+/g));
        expect(fonts.size).toBe(3);
        for (const font of fonts) {
            expect(existsSync(new URL(encodeURIComponent(`${font}-0-255.pbf`), assets))).toBe(true);
        }
    });

    it.each(['light', 'dark'] as const)('can be read in %s colours', appearance => {
        const { area, county, text, halo } = overlays[appearance];
        const layers = style(appearance, 'en').layers as Layer[];
        const color = (id: string, property: string) =>
            layers.find(layer => layer.id === id)!.paint![property] as string;
        const earth = color('earth', 'fill-color');
        for (const { id, paint, layout } of layers) {
            if (!layout?.['text-field']) continue;
            const label = paint!['text-color'] as string;
            expect(contrast(label, paint!['text-halo-color'] as string), id).toBeGreaterThanOrEqual(4.5);
            if (!id.startsWith('water')) expect(contrast(label, earth), id).toBeGreaterThanOrEqual(4.5);
        }
        expect(contrast(text, halo)).toBeGreaterThanOrEqual(7);
        for (const line of [area, county]) expect(contrast(line, earth)).toBeGreaterThanOrEqual(3);
    });
});
