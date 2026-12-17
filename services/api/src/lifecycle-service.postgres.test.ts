import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import { expect, it } from 'vitest';
import { PostgresLifecycleRepository } from './db/lifecycle-repository.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { LifecycleService } from './lifecycle-service.js';

it('rolls back registration and transition on receipt failure and replays on one connection', async () => {
    const pool = new Pool({
        connectionString: process.env.TEST_DATABASE_URL,
        max: 1,
        connectionTimeoutMillis: 1500,
    });
    const executor = new PostgresIdempotencyExecutor(pool);
    const service = new LifecycleService(new PostgresLifecycleRepository(pool));
    const actorDid = 'did:plc:lifecycleowner';
    const commandId = randomUUID();
    const postUri = `at://${actorDid}/app.patchwork.aid.post/${commandId}`;
    const body = { postUri, commandId, targetStatus: 'resolved' };
    const run = (fail = false) => executor.execute({
        actorDid, method: 'POST', pathname: '/aid/post/transition',
        idempotencyKey: commandId, body,
    }, async client => {
        const result = await service.transitionFromBody(body, {
            actorDid, role: 'user', capabilities: [],
        }, client);
        expect(result.statusCode).toBe(200);
        // PostgreSQL rejects a NUL character when storing the JSONB receipt.
        return fail ? { ...result, body: { invalid: '\u0000' } } : result;
    });
    const snapshot = async () => (await pool.query(`
        SELECT (SELECT current_status FROM request_workflows WHERE post_uri = $1) AS status,
               (SELECT count(*)::int FROM request_transition_events WHERE post_uri = $1) AS history,
               (SELECT count(*)::int FROM operational_audit_events
                 WHERE subject_uri = $1 AND action = 'request.transitioned') AS audits,
               (SELECT count(*)::int FROM http_idempotency_commands WHERE idempotency_key = $2) AS receipts
    `, [postUri, commandId])).rows[0];
    try {
        await expect(run(true)).rejects.toMatchObject({ code: '22P05' });
        expect(await snapshot()).toEqual({ status: null, history: 0, audits: 0, receipts: 0 });
        const first = await run();
        expect(first).toMatchObject({ statusCode: 200, body: { previousStatus: 'open', currentStatus: 'resolved' } });
        expect(await run()).toEqual(first);
        expect(await snapshot()).toEqual({ status: 'resolved', history: 1, audits: 1, receipts: 1 });
    } finally {
        await pool.end();
    }
});
