import { Server } from 'node:http';
import { afterEach, expect, it, vi } from 'vitest';
import { createApiServer, startApiServer } from '../index.js';
import { PostgresProjectionQueryService } from '../query-service.js';

const { pool, schedule } = vi.hoisted(() => ({
    pool: { query: vi.fn(), end: vi.fn() },
    schedule: vi.fn(() => ({ stop: vi.fn(async () => {}) })),
}));
vi.mock('../db/discovery-events.js', async importOriginal => ({
    ...(await importOriginal<typeof import('../db/discovery-events.js')>()),
    createPostgresPool: () => pool,
}));
vi.mock('../db/retention-scheduler.js', () => ({
    startRetentionScheduler: schedule,
}));
vi.mock('../query-service.js', async importOriginal => ({
    ...(await importOriginal<typeof import('../query-service.js')>()),
    assessProjectionReadiness: () => ({ ready: true }),
}));

afterEach(() => {
    vi.unstubAllEnvs();
    vi.restoreAllMocks();
    vi.clearAllMocks();
});

it('isolates HTTP configuration and closes each listener independently', async () => {
    vi.stubEnv('API_DATA_SOURCE', 'fixture');
    vi.stubEnv('API_PUBLIC_ORIGIN', 'https://patchwork.test');
    const open = async (did: string) => {
        vi.stubEnv('ATPROTO_SERVICE_DID', did);
        const server = await createApiServer();
        expect(server.listening).toBe(false);
        await new Promise<void>(resolve =>
            server.listen(0, '127.0.0.1', resolve),
        );
        const address = server.address();
        if (!address || typeof address === 'string')
            throw new Error('Missing TCP address');
        const get = (path: string) =>
            fetch(`http://127.0.0.1:${address.port}${path}`);
        return { server, get };
    };
    const a = await open('did:example:first');
    const b = await open('did:example:second');
    try {
        expect(schedule).not.toHaveBeenCalled();
        expect(await (await a.get('/contracts')).json()).toEqual(
            await (await b.get('/contracts')).json(),
        );
        expect(await (await a.get('/health/ready')).json()).toMatchObject({
            did: 'did:example:first',
            status: 'ok',
        });
        expect((await a.get('/auth/session')).status).toBe(404);
        await a.server.dispose();
        expect(a.server.listening).toBe(false);
        expect(await (await b.get('/health/ready')).json()).toMatchObject({
            did: 'did:example:second',
            status: 'ok',
        });
        expect(await (await b.get('/missing')).json()).toMatchObject({
            error: { code: 'UNSUPPORTED_ROUTE' },
        });
    } finally {
        await Promise.all([a.server.dispose(), b.server.dispose()]);
    }
});

it('starts each configured job once and stops all jobs before ending the pool', async () => {
    vi.stubEnv('ATPROTO_SERVICE_DID', 'did:example:startup');
    vi.stubEnv('API_PUBLIC_ORIGIN', 'https://patchwork.test');
    vi.stubEnv('API_DATA_SOURCE', 'postgres');
    vi.stubEnv('API_DATABASE_URL', 'postgres://localhost/patchwork_test');
    pool.query
        .mockResolvedValueOnce({
            rows: [new Proxy({}, { get: () => 'present' })],
        })
        .mockResolvedValue({
            rows: [{ active: false, updated_at: new Date() }],
        });
    vi.spyOn(
        PostgresProjectionQueryService.prototype,
        'getFreshness',
    ).mockImplementation(async () => {
        throw new Error('freshness unavailable');
    });
    await expect(createApiServer()).rejects.toThrow('freshness unavailable');
    expect(pool.end).toHaveBeenCalledOnce();
    expect(schedule).not.toHaveBeenCalled();
    pool.end.mockClear();
    pool.query.mockResolvedValueOnce({
        rows: [new Proxy({}, { get: () => 'present' })],
    });
    vi.spyOn(
        PostgresProjectionQueryService.prototype,
        'getFreshness',
    ).mockResolvedValue({
        latestCursor: null,
        projectedAt: null,
        lagSeconds: null,
    });
    const listen = vi.spyOn(Server.prototype, 'listen').mockReturnThis();
    const server = await startApiServer();
    expect(listen).toHaveBeenCalledOnce();
    expect(schedule).toHaveBeenCalledTimes(8);
    await Promise.all([server.dispose(), server.dispose()]);
    expect(pool.end).toHaveBeenCalledOnce();
    for (const { value } of schedule.mock.results) {
        expect(value.stop).toHaveBeenCalledOnce();
        expect(value.stop).toHaveBeenCalledBefore(pool.end);
    }
});
