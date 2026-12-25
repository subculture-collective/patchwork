import { createHash, randomUUID } from 'node:crypto';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { Pool } from 'pg';
import { afterAll, beforeEach, describe, expect, it } from 'vitest';
import { CoordinationSchedulingService } from './coordination-scheduling-service.js';
import { AccountPrivacyService } from './account-privacy-service.js';

const databaseUrl = process.env.TEST_DATABASE_URL;
const requester = 'did:plc:schedule-requester';
const helper = 'did:plc:schedule-helper';
const outsider = 'did:plc:schedule-outsider';
const requestUri = `at://${requester}/app.patchwork.aid.post/schedule`;
const connectionId = '11111111-1111-4111-8111-111111111123';
const hash = (value: string) => createHash('sha256').update(value).digest('hex');

describe('CoordinationSchedulingService PostgreSQL boundary', () => {
    const pool = new Pool({ connectionString: databaseUrl });
    const baseline = new Date('2026-07-01T12:00:00.000Z');

    beforeEach(async () => {
        await pool.query(`TRUNCATE notification_delivery_attempts,
            notification_intents, coordination_window_events,
            coordination_windows, activity_inbox_items,
            coordination_connections, coordination_offers, user_blocks,
            account_deactivations, moderation_queue_items, request_workflows
            RESTART IDENTITY CASCADE`);
        await pool.query(
            `INSERT INTO request_workflows (post_uri,requester_did,current_status,create_command_id,created_at,updated_at)
             VALUES ($1,$2,'assigned','schedule-workflow',$3,$3)`,
            [requestUri, requester, baseline],
        );
        const offerId = '11111111-1111-4111-8111-111111111122';
        await pool.query(
            `INSERT INTO coordination_offers (offer_id,request_uri,requester_did,offerer_did,status,offered_at,expires_at,updated_at)
             VALUES ($1,$2,$3,$4,'accepted',$5,$6,$5)`,
            [offerId, requestUri, requester, helper, baseline, new Date('2026-07-08T12:00:00Z')],
        );
        await pool.query(
            `INSERT INTO coordination_connections (connection_id,offer_id,request_uri,requester_did,helper_did,status,accepted_at,updated_at)
             VALUES ($1,$2,$3,$4,$5,'active',$6,$6)`,
            [connectionId, offerId, requestUri, requester, helper, baseline],
        );
    });

    afterAll(async () => pool.end());

    it('rolls back failed schedule receipts and replays a decision on one connection', async () => {
        const single = new Pool({ connectionString: databaseUrl, max: 1, connectionTimeoutMillis: 1500 });
        const service = new CoordinationSchedulingService(single);
        const executor = new PostgresIdempotencyExecutor(single);
        const proposal = {
            connectionId, startAt: '2026-07-10T10:00:00-05:00',
            endAt: '2026-07-10T11:00:00-05:00', timezone: 'America/Chicago',
        };
        const decision = { connectionId, action: 'accept', expectedVersion: 1 };
        const keys = { propose: randomUUID(), decide: randomUUID() };
        const run = (action: keyof typeof keys, fail = false) => {
            const proposing = action === 'propose';
            const actorDid = proposing ? requester : helper;
            const body = proposing ? proposal : decision;
            return executor.execute({
                actorDid, method: 'POST', idempotencyKey: keys[action], body,
                pathname: proposing ? '/coordination/windows' : '/coordination/window-decisions',
            }, async client => {
                const result = proposing ?
                    await service.proposeInTransaction(client, actorDid, body, baseline) :
                    await service.decideInTransaction(client, actorDid, body, baseline);
                // The failed receipt UPDATE also rolls back this test-only constraint.
                if (fail) await client.query(`ALTER TABLE http_idempotency_commands
                    ADD CONSTRAINT reject_schedule_receipt CHECK (status_code IS NULL) NOT VALID`);
                return { statusCode: proposing ? 201 : 200, body: result };
            });
        };
        const snapshot = async () => (await single.query(`SELECT
            (SELECT json_agg(w) FROM coordination_windows w) AS windows,
            (SELECT json_agg(e ORDER BY event_id) FROM coordination_window_events e) AS history,
            (SELECT count(*)::int FROM notification_intents) AS intents,
            (SELECT count(*)::int FROM activity_inbox_items) AS inbox,
            (SELECT count(*)::int FROM http_idempotency_commands WHERE actor_did IN ($1,$2)) AS receipts`,
        [requester, helper])).rows[0];
        try {
            for (const action of ['propose', 'decide'] as const) {
                const before = await snapshot();
                await expect(run(action, true)).rejects.toMatchObject({ constraint: 'reject_schedule_receipt' });
                expect(await snapshot()).toEqual(before);
                const response = await run(action);
                const committed = await snapshot();
                expect(committed.receipts).toBe(before.receipts + 1);
                expect(committed.history).toHaveLength(action === 'propose' ? 1 : 2);
                expect(response.body).toMatchObject({ window: { status: action === 'propose' ? 'proposed' : 'confirmed' } });
                expect(await run(action)).toEqual(response);
                expect(await snapshot()).toEqual(committed);
            }
        } finally { await single.end(); }
    });

    it('persists propose, counter-propose, confirm, reminder, and cancellation with privacy-safe intent', async () => {
        const service = new CoordinationSchedulingService(pool);
        const proposed = await service.propose(requester, {
            connectionId,
            startAt: '2026-07-10T10:00:00-05:00',
            endAt: '2026-07-10T11:00:00-05:00',
            timezone: 'America/Chicago',
        }, baseline);
        expect(proposed.window).toMatchObject({ status: 'proposed', version: 1, startAt: '2026-07-10T15:00:00.000Z' });

        const restarted = new CoordinationSchedulingService(pool);
        const counter = await restarted.propose(helper, {
            connectionId,
            startAt: '2026-07-10T12:00:00-05:00',
            endAt: '2026-07-10T13:00:00-05:00',
            timezone: 'America/Chicago',
            expectedVersion: 1,
        }, new Date('2026-07-01T13:00:00Z'));
        expect(counter.window).toMatchObject({ proposerDid: helper, recipientDid: requester, version: 2 });
        await expect(restarted.decide(requester, { connectionId, action: 'accept', expectedVersion: 2 }, new Date('2026-07-01T14:00:00Z')))
            .resolves.toMatchObject({ window: { status: 'confirmed', version: 3 } });
        await expect(restarted.runSweep(new Date('2026-07-10T16:01:00Z')))
            .resolves.toEqual({ expired: 0, reminders: 1 });
        await expect(restarted.decide(helper, { connectionId, action: 'cancel', expectedVersion: 3 }, new Date('2026-07-10T16:02:00Z')))
            .resolves.toMatchObject({ window: { status: 'cancelled', version: 4 } });

        const notifications = await pool.query(`SELECT metadata, title, body, action_url FROM notification_intents ORDER BY created_at`);
        const serialized = JSON.stringify(notifications.rows);
        expect(serialized).not.toMatch(/latitude|longitude|streetAddress|message/i);
        expect(serialized).not.toContain('2026-07-10T17:00:00');
        expect(notifications.rows.length).toBeGreaterThanOrEqual(4);
        expect(notifications.rows.every(row => row.action_url === `/scheduling?connection=${connectionId}`)).toBe(true);
        await expect(new AccountPrivacyService(pool).exportFor(requester))
            .resolves.toMatchObject({
                data: {
                    coordination: {
                        windows: [expect.objectContaining({
                            connectionId,
                            status: 'cancelled',
                            timezone: 'America/Chicago',
                        })],
                    },
                },
            });
        await expect(restarted.list(outsider)).resolves.toEqual({ windows: [] });

        await new AccountPrivacyService(pool).deactivate(
            helper,
            'schedule-deactivate-after-export',
            new Date('2026-07-11T12:00:00Z'),
        );
        await expect(pool.query(`SELECT 1 FROM coordination_windows`))
            .resolves.toMatchObject({ rowCount: 0 });
    });

    it.each([
        ['declined', helper, [helper]],
        ['cancelled', requester, [requester]],
        ['cancelled', helper, [helper]],
        ['expired', null, [requester, helper]],
    ] as const)('after a window is %s (by %s), lets only %j propose again', async (status, closedBy, mayPropose) => {
        const service = new CoordinationSchedulingService(pool);
        const times = (day: number) => ({ connectionId, startAt: `2026-07-${day}T10:00:00-05:00`,
            endAt: `2026-07-${day}T11:00:00-05:00`, timezone: 'America/Chicago' });
        for (const next of [requester, helper]) {
            await pool.query('TRUNCATE coordination_windows, notification_intents CASCADE');
            await service.propose(requester, times(10), baseline);
            if (status === 'cancelled') {
                await service.decide(helper, { connectionId, action: 'accept', expectedVersion: 1 }, baseline);
                await expect(service.propose(next, { ...times(11), expectedVersion: 2 }, baseline))
                    .rejects.toMatchObject({ code: 'SCHEDULE_NOT_PROPOSABLE' });
                await service.decide(closedBy, { connectionId, action: 'cancel', expectedVersion: 2 }, baseline);
            } else if (status === 'declined') {
                await service.decide(closedBy, { connectionId, action: 'decline', expectedVersion: 1 }, baseline);
            } else {
                await service.runSweep(new Date('2026-07-09T12:00:00Z'));
            }
            const allowed = (mayPropose as readonly string[]).includes(next);
            const closed = (await service.list(next)).windows[0]!;
            expect(closed).toMatchObject({ status, canPropose: allowed });
            const version = closed.version as number;
            const again = service.propose(next, { ...times(12), expectedVersion: version }, new Date('2026-07-09T13:00:00Z'));
            if (!allowed) {
                await expect(again).rejects.toMatchObject({ code: 'COUNTER_PROPOSAL_FORBIDDEN' });
                continue;
            }
            const other = next === requester ? helper : requester;
            await expect(again).resolves.toMatchObject({ window: { id: closed.id, status: 'proposed', version: version + 1,
                proposerDid: next, recipientDid: other, startAt: '2026-07-12T15:00:00.000Z', canPropose: false } });
            await expect(service.propose(other, { ...times(13), expectedVersion: version }, new Date('2026-07-09T13:00:00Z')))
                .rejects.toMatchObject({ code: 'STALE_SCHEDULE' });
            const history = await pool.query('SELECT action, previous_status FROM coordination_window_events ORDER BY event_id');
            expect(history.rows.slice(-2)).toEqual([expect.objectContaining({ action: status }),
                { action: 'proposed', previous_status: status }]);
            const sent = await pool.query(`SELECT 1 FROM notification_intents
                WHERE recipient_did = $1 AND notification_type = 'schedule_proposed' AND deduplication_key LIKE $2`,
            [other, `schedule:${String(closed.id)}:${version + 1}:%`]);
            expect(sent.rowCount).toBe(1);
        }
    });

    it('rejects stale versions, timezone/DST mismatches, blocks, deactivation, and inactive connections', async () => {
        const service = new CoordinationSchedulingService(pool);
        await expect(service.propose(requester, {
            connectionId,
            startAt: '2026-11-01T01:30:00-05:00',
            endAt: '2026-11-01T02:30:00-05:00',
            timezone: 'America/Chicago',
        }, baseline)).rejects.toMatchObject({ code: 'TIMEZONE_OFFSET_MISMATCH' });

        await service.propose(requester, {
            connectionId,
            startAt: '2026-07-10T10:00:00-05:00',
            endAt: '2026-07-10T11:00:00-05:00',
            timezone: 'America/Chicago',
        }, baseline);
        await expect(service.decide(helper, { connectionId, action: 'accept', expectedVersion: 99 }))
            .rejects.toMatchObject({ code: 'STALE_SCHEDULE' });
        await pool.query(`INSERT INTO user_blocks (command_id,blocker_did,subject_did,created_at) VALUES ('schedule-block',$1,$2,NOW())`, [helper, requester]);
        await expect(service.list(requester)).resolves.toEqual({ windows: [] });
        await pool.query(`DELETE FROM user_blocks`);
        await pool.query(`INSERT INTO account_deactivations (did_hash,command_id,result,requested_at,retention_until) VALUES ($1,'schedule-deactivate','{}',NOW(),NOW()+INTERVAL '30 days')`, [hash(helper)]);
        await expect(service.decide(helper, { connectionId, action: 'accept', expectedVersion: 1 }))
            .rejects.toMatchObject({ code: 'PARTICIPANT_DEACTIVATED' });
    });
});
