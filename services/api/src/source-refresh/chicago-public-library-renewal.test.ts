import { beforeEach, describe, expect, it, vi } from 'vitest';

const renew = vi.hoisted(() => vi.fn());
const persistPreview = vi.hoisted(() => vi.fn());
const evidence = vi.hoisted(() => ({
    manifest: { rawSha256: 'a'.repeat(64), retrievedAt: '2026-12-07T09:30:00.000Z' },
    catalog: { sources: { cpl: { retrievedAt: '2026-12-07' } }, resources: [] },
    paths: {},
}));
vi.mock('../db/public-resource-renewal.js', () => ({ renewPublicResourceEvidence: renew }));
vi.mock('./source-refresh-service.js', () => ({ SourceRefreshService: class { persistPreview = persistPreview; } }));
vi.mock('./source-runner.js', async importOriginal => ({
    ...await importOriginal<typeof import('./source-runner.js')>(),
    // The job lock, heartbeat and quarantine have PostgreSQL tests; this runs only the persist stage.
    runSourceJob: async (options: { persist: (evidence: unknown, preview: unknown) => Promise<unknown> }) =>
        ({ status: 'persisted', evidence, persisted: await options.persist(evidence, { candidates: [] }) }),
}));

const { runCplSourceRefresh } = await import('./chicago-public-library-run.js');
const { persistAndRenewRefresh } = await import('./source-runner.js');
const pool = {} as never;
const now = new Date('2026-12-07T09:30:00.000Z');

beforeEach(() => {
    renew.mockReset();
    persistPreview.mockReset();
});

describe('daily CPL evidence renewal', () => {
    it('renews evidence from the fresh catalog after persisting the review queue', async () => {
        persistPreview.mockResolvedValue({ runId: 'run', candidates: 5, replayed: true });
        renew.mockResolvedValue({ renewed: 77, counts: { renew: 77, review: 4 }, kept: [{ resourceUri: 'cpl-15' }] });
        await expect(runCplSourceRefresh({ pool, outputDir: '/unused', now: () => now })).resolves.toMatchObject({
            status: 'persisted', runId: 'run', candidates: 5, replayed: true,
            renewed: 77, renewalCounts: { renew: 77, review: 4 },
        });
        expect(renew).toHaveBeenCalledWith(pool, evidence.catalog, { apply: true, now });
        expect(persistPreview.mock.invocationCallOrder[0]).toBeLessThan(renew.mock.invocationCallOrder[0]!);
    });

    it('fails the job when renewal fails, so the attempt is recorded as failed', async () => {
        persistPreview.mockResolvedValue({ runId: 'run', candidates: 0, replayed: true });
        renew.mockRejectedValue(new Error('A listing changed during renewal; nothing was renewed.'));
        await expect(runCplSourceRefresh({ pool, outputDir: '/unused' })).rejects.toThrow('changed during renewal');
    });

    it('does not renew evidence when the review queue was not persisted', async () => {
        const renewStep = vi.fn();
        await expect(persistAndRenewRefresh(() => Promise.reject(new Error('persist failed')), renewStep))
            .rejects.toThrow('persist failed');
        expect(renewStep).not.toHaveBeenCalled();
    });
});
