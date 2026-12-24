import type { IncomingMessage, Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { PostgresIdempotencyExecutor } from './idempotency-store.js';
import { createProviderMutation } from './idempotent-mutation.js';
import { createModerationGateway, type ModerationGateway } from './moderation-gateway.js';

/** The API's gateway and idempotency store against the real moderation worker. */
describe('moderation decisions through the gateway', () => {
    const databaseUrl = process.env.TEST_DATABASE_URL;
    const pool = new Pool({ connectionString: databaseUrl });
    const executeProvider = createProviderMutation(new PostgresIdempotencyExecutor(pool));
    const subjectUri = 'at://did:example:author/app.patchwork.aid.post/gateway-conflict';
    let server: Server;
    let gateway: ModerationGateway;
    let closeRuntime: () => Promise<void>;

    beforeAll(async () => {
        process.env.NODE_ENV = 'test';
        process.env.DATABASE_URL = databaseUrl;
        process.env.ATPROTO_SERVICE_DID = 'did:example:moderation-test';
        process.env.MODERATION_SERVICE_TOKEN = 'test-service-credential';
        const worker = await import('../../../moderation-worker/src/index.js');
        closeRuntime = () => worker.closeModerationRuntime();
        server = worker.createModerationServer();
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('missing address');
        gateway = createModerationGateway({
            baseUrl: `http://127.0.0.1:${address.port}`,
            serviceToken: 'test-service-credential',
        });
    });

    beforeEach(async () => {
        await pool.query('TRUNCATE http_idempotency_commands');
        await pool.query('TRUNCATE moderation_audit_records, moderation_queue_items CASCADE');
        await gateway.command({
            path: '/moderation/queue/enqueue',
            actorDid: 'did:example:reporter',
            body: {
                reportId: 'gateway-report',
                subjectUri,
                reason: 'user-report:spam',
                requestedAt: '2026-12-24T08:00:00.000Z',
            },
        });
    });

    afterAll(async () => {
        await new Promise<void>(resolve => server.close(() => resolve()));
        await closeRuntime();
        await pool.end();
    });

    const decide = (actorDid: string, key: string, body: Record<string, unknown>) =>
        executeProvider(
            {
                method: 'POST',
                url: '/moderation/policy/apply',
                headers: { 'idempotency-key': key },
            } as unknown as IncomingMessage,
            actorDid,
            { subjectUri, reason: 'Checked by hand', ...body },
            commandBody =>
                gateway.command({ path: '/moderation/policy/apply', actorDid, body: commandBody }),
            'idempotencyKey',
        );

    const first = {
        action: 'delist',
        occurredAt: '2026-12-24T08:01:00.000Z',
        expectedUpdatedAt: '2026-12-24T08:00:00.000Z',
    };
    const second = {
        action: 'suspend-visibility',
        occurredAt: '2026-12-24T08:02:00.000Z',
        expectedUpdatedAt: '2026-12-24T08:00:00.000Z',
    };

    it('passes the refusal and the current case on, and repeats both answers', async () => {
        const accepted = await decide('did:example:first', 'first-key', first);
        expect(accepted).toMatchObject({ statusCode: 200, body: { item: { visibility: 'delisted' } } });

        const refused = await decide('did:example:second', 'second-key', second);
        expect(refused).toMatchObject({
            statusCode: 409,
            body: {
                error: { code: 'MODERATION_CASE_CHANGED' },
                item: { visibility: 'delisted', updatedAt: '2026-12-24T08:01:00.000Z' },
            },
        });

        await expect(decide('did:example:first', 'first-key', first)).resolves.toEqual(accepted);
        await expect(decide('did:example:second', 'second-key', second)).resolves.toEqual(refused);
        const audit = await pool.query('SELECT 1 FROM moderation_audit_records');
        expect(audit.rowCount).toBe(1);
    });

    it('still gives the first result when the API lost the worker answer', async () => {
        await decide('did:example:first', 'first-key', first);
        await pool.query('TRUNCATE http_idempotency_commands');
        await expect(decide('did:example:first', 'first-key', first)).resolves.toMatchObject({
            statusCode: 200,
            body: { item: { visibility: 'delisted' } },
        });
    });

    it('applies an action without a version as before', async () => {
        await decide('did:example:first', 'first-key', first);
        const { expectedUpdatedAt: _seen, ...unversioned } = second;
        await expect(decide('did:example:second', 'web-key', unversioned)).resolves.toMatchObject({
            statusCode: 200,
            body: { item: { visibility: 'suspended' } },
        });
    });

    it.each([7, null, '', 'yesterday'])('refuses the unreadable version %j', async version => {
        await expect(
            decide('did:example:first', 'bad-key', { ...first, expectedUpdatedAt: version }),
        ).resolves.toMatchObject({
            statusCode: 400,
            body: { error: { code: 'INVALID_CASE_VERSION' } },
        });
    });
});
