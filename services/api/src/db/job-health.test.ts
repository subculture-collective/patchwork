import type { Pool } from 'pg';
import { expect, it, vi } from 'vitest';
import { createApiServer } from '../index.js';
import { observeJob, renderJobHealth } from './job-health.js';

it('keeps HTTP available while a blocked sweep ages past two intervals', async () => {
    vi.stubEnv('API_DATA_SOURCE', 'fixture');
    vi.stubEnv('ATPROTO_SERVICE_DID', 'did:example:monitor');
    vi.stubEnv('API_PUBLIC_ORIGIN', 'https://patchwork.test');
    const server = await createApiServer();
    const row = { name: 'notification', age: 1, interval_ms: 1000, attempt: 100, duration_seconds: 0.1, failures: 0 };
    const query = vi.fn(async () => ({ rows: [row] }));
    const pool = { query } as unknown as Pool;
    let release!: () => void;
    const blocked = new Promise<void>(resolve => { release = resolve; });
    const sweep = observeJob(pool, {
        name: row.name, intervalMs: 1000, enforce: () => blocked, onError: vi.fn(),
    }, new AbortController().signal)();
    try {
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('Missing address');
        expect(await renderJobHealth(pool)).toMatch(/job_stale.*} 0/);
        row.age = 3;
        expect(await renderJobHealth(pool)).toMatch(/job_stale.*} 1/);
        expect((await fetch(`http://127.0.0.1:${address.port}/health/ready`)).status).toBe(200);
        expect(query).toHaveBeenCalledTimes(3);
    } finally {
        release();
        await sweep;
        await server.dispose();
        vi.unstubAllEnvs();
    }
    expect(query).toHaveBeenCalledTimes(4);
});
