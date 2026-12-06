import { describe, expect, it } from 'vitest';
import { createSourceRegistry, parsePausedSources, resolveSource, sourceRegistry } from './source-registry.js';
import { parseSourceRunnerArguments, runtimeAdapters } from './source-runner-cli.js';

describe('source registry and operator boundary', () => {
    it('rejects unknown publishers instead of treating imported endpoints as runnable', () => {
        expect(() => resolveSource('va-public-offices')).toThrow('qualified adapter');
        expect(() => resolveSource('../cpl')).toThrow();
    });
    it('validates complete-feed bounds and bounded retry policy', () => {
        const cpl = resolveSource('cpl');
        for (const change of [{ minRows: 101 }, { maxAttempts: 4 }, { maxBytes: 64 * 1024 * 1024 + 1 }, { publication: 'automatic' }]) {
            expect(() => createSourceRegistry([{ ...cpl, ...change }])).toThrow();
        }
        expect(() => createSourceRegistry([cpl, cpl])).toThrow('Duplicate');
    });
    it('registers HRSA with its own adapter and whole-collection byte bound', () => {
        expect(resolveSource('hrsa-national')).toMatchObject({ adapter: 'hrsa-health-centers', enabled: true,
            publication: 'review-only', maxBytes: 32 * 1024 * 1024 });
        expect(parseSourceRunnerArguments(['--source=hrsa-national', '--output=/tmp/evidence', '--mode=persist']))
            .toMatchObject({ mode: 'persist', source: { id: 'hrsa-national' } });
        expect([...runtimeAdapters.keys()].sort()).toEqual([...new Set([...sourceRegistry.values()].map(source => source.adapter))].sort());
    });
    it('only permits pausing known sources', () => {
        expect([...parsePausedSources(' cpl,cpl ')]).toEqual(['cpl']);
        expect(() => parsePausedSources('unknown')).toThrow();
    });
    it('requires explicit mode and rejects duplicate or unknown CLI flags', () => {
        expect(parseSourceRunnerArguments(['--source=cpl', '--output=/tmp/evidence', '--mode=preview']))
            .toMatchObject({ list: false, mode: 'preview', source: { id: 'cpl' } });
        expect(parseSourceRunnerArguments(['--list'])).toEqual({ list: true });
        for (const args of [[], ['--source=cpl', '--output=/tmp'], ['--list', '--mode=persist'],
            ['--source=cpl', '--source=cpl', '--output=/tmp', '--mode=persist'],
            ['--source=cpl', '--output=/tmp', '--mode=apply']]) {
            expect(() => parseSourceRunnerArguments(args)).toThrow();
        }
    });
});
