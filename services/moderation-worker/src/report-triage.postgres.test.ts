import { once } from 'node:events';
import { afterEach, expect, it, vi } from 'vitest';

afterEach(() => { vi.unstubAllEnvs(); });

const start = async () => {
    vi.resetModules();
    const worker = await import('./index.js');
    const server = worker.createModerationServer().listen(0, '127.0.0.1');
    await once(server, 'listening');
    const address = server.address();
    if (!address || typeof address === 'string')
        throw new Error('missing address');
    return {
        async request(path: string, body?: object) {
            const response = await fetch(
                `http://127.0.0.1:${address.port}/moderation/${path}`,
                {
                    method: body ? 'POST' : 'GET',
                    headers: {
                        authorization: 'Bearer test-service-credential',
                        'x-patchwork-actor-did': 'did:plc:moderator',
                        'content-type': 'application/json',
                    },
                    ...(body ? { body: JSON.stringify(body) } : {}),
                },
            );
            expect(response.status).toBe(200);
            return (await response.json()) as {
                item: unknown;
                total: number;
                results: { subjectUri: string }[];
            };
        },
        async close() {
            server.close();
            await once(server, 'close');
            await worker.closeModerationRuntime();
        },
    };
};

it.each(['upheld', 'rejected'])(
    'retains %s decisions through concurrent evidence, replay and HTTP restart',
    async (outcome) => {
        // Reversing the decision takes its mark away; upholding it keeps the mark.
        const visibility = outcome === 'rejected' ? 'visible' : 'delisted';
        vi.stubEnv('NODE_ENV', 'test');
        vi.stubEnv('ATPROTO_SERVICE_DID', 'did:example:moderation-test');
        vi.stubEnv('DATABASE_URL', process.env.TEST_DATABASE_URL);
        vi.stubEnv('MODERATION_SERVICE_TOKEN', 'test-service-credential');
        const subjectUri = `at://did:plc:alice/app.patchwork.aid.post/triage-${outcome}`;
        let worker = await start();
        const report = (reportId: string) =>
            worker.request('queue/enqueue', {
                subjectUri,
                reportId,
                reason: 'spam',
            });
        const act = (action: string) =>
            worker.request('policy/apply', {
                action,
                subjectUri,
                reason: 'Reviewed reports',
                occurredAt: new Date().toISOString(),
                idempotencyKey: `${outcome}-${action}`,
            });
        try {
            const [first, replay] = await Promise.all([
                report('one'),
                report('one'),
            ]);
            expect(first).toEqual(replay);
            expect(first.item).toMatchObject({
                reportCount: 1,
                queueStatus: 'queued',
            });
            await Promise.all([report('two'), act('delist')]);
            expect(
                (await worker.request('state', { subjectUri })).item,
            ).toMatchObject({
                reportCount: 2,
                queueStatus: 'resolved',
                visibility: 'delisted',
            });
            await act('open-appeal');
            expect((await report('three')).item).toMatchObject({
                appealState: 'pending',
                visibility: 'delisted',
                needsTriage: false,
            });
            await act('start-appeal-review');
            expect((await report('four')).item).toMatchObject({
                appealState: 'under-review',
                visibility: 'delisted',
                needsTriage: false,
            });
            await act(`resolve-appeal-${outcome}`);
            await Promise.all([report('five'), report('six'), report('five')]);
            await worker.close();
            worker = await start();
            expect(await report('one')).toEqual(first);
            const queue = await worker.request('queue');
            expect(
                queue.results.filter(
                    (item: { subjectUri: string }) =>
                        item.subjectUri === subjectUri,
                ),
            ).toEqual([
                expect.objectContaining({
                    reportCount: 6,
                    needsTriage: true,
                    queueStatus: 'resolved',
                    appealState: outcome,
                    visibility,
                }),
            ]);
            expect((await worker.request('audit', { subjectUri })).total).toBe(
                4,
            );
            expect((await act('reopen')).item).toMatchObject({
                queueStatus: 'queued',
                needsTriage: false,
                appealState: outcome,
                visibility,
            });
            const audit = await worker.request('audit', { subjectUri });
            expect(audit.total).toBe(5);
            expect(audit.results).toContainEqual(
                expect.objectContaining({
                    action: 'reopen',
                    actorDid: 'did:plc:moderator',
                }),
            );
        } finally {
            await worker.close();
        }
    },
);
