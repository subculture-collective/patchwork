import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { authenticateRequest } from './http/authenticated-request.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createIdempotentMutation, createProviderMutation } from './http/idempotent-mutation.js';
import { createMaintenanceHandler } from './http/maintenance-handler.js';
import { createModerationGateway, type ModerationGateway } from './http/moderation-gateway.js';
import { MaintenanceModeService } from './maintenance-mode-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const queue = fixture('moderation-queue');
const audit = fixture('moderation-audit');
const refusals = fixture('moderation-refusals');
const [post] = queue.results;
const [decision] = audit.results;

/** The answers the Android app reads, from the real worker, gateway and maintenance service. */
describe('native moderation wire contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
    const executor = new PostgresIdempotencyExecutor(pool);
    const executeProvider = createProviderMutation(executor);
    let worker: Server;
    let gateway: ModerationGateway;
    let closeRuntime: () => Promise<void>;
    let signedInAt = new Date();
    let role: 'user' | 'moderator' = 'moderator';
    const services = [false, true].map(override => new MaintenanceModeService(pool, override));
    const servers = services.map(service => {
        const handle = createMaintenanceHandler({
            service,
            authenticate: request => authenticateRequest(request, {
                resolveSession: async () => ({ did: decision.actorDid, authenticatedAt: signedInAt.toISOString() }),
                resolveRole: async () => role,
            }),
            executeIdempotent: createIdempotentMutation(executor),
        });
        return createServer((request, response) => {
            if (!handle(request, response, new URL(request.url ?? '/', 'http://localhost'))) response.writeHead(404).end();
        });
    });
    const listen = async (server: Server) => {
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('missing address');
        return `http://127.0.0.1:${address.port}`;
    };
    let origins: string[];

    beforeAll(async () => {
        process.env.NODE_ENV = 'test';
        process.env.DATABASE_URL = process.env.TEST_DATABASE_URL;
        process.env.ATPROTO_SERVICE_DID = 'did:example:moderation-test';
        process.env.MODERATION_SERVICE_TOKEN = 'test-service-credential';
        const module = await import('../../moderation-worker/src/index.js');
        closeRuntime = () => module.closeModerationRuntime();
        worker = module.createModerationServer();
        gateway = createModerationGateway({ baseUrl: await listen(worker), serviceToken: 'test-service-credential' });
        origins = await Promise.all(servers.map(listen));
    });

    beforeEach(async () => {
        role = 'moderator';
        signedInAt = new Date();
        await pool.query('TRUNCATE http_idempotency_commands, platform_maintenance_audit');
        await pool.query(`UPDATE platform_maintenance_state SET active = FALSE, reason_codes = '{}',
            public_message = 'Patchwork is operating normally.', activated_at = NULL, resumed_at = NULL, version = 0`);
        for (const service of services) await service.refresh();
        await pool.query('TRUNCATE moderation_audit_records, moderation_queue_items CASCADE');
        for (const item of queue.results) {
            await gateway.command({
                path: '/moderation/queue/enqueue', actorDid: 'did:example:reporter',
                body: { reportId: item.queueId, subjectUri: item.subjectUri, reason: item.latestReason, requestedAt: item.requestedAt },
            });
            // The safety check of a submission writes these, and earlier decisions the rest.
            await pool.query(
                `UPDATE moderation_queue_items SET priority = $2, reason_codes = $3::jsonb, safe_preview = $4::jsonb,
                    queue_status = $5, visibility = $6, appeal_state = $7, needs_triage = $8, record_origin = $9 WHERE subject_uri = $1`,
                [item.subjectUri, item.priority, JSON.stringify(item.reasonCodes), JSON.stringify(item.safePreview),
                    item.queueStatus, item.visibility, item.appealState, item.needsTriage, item.recordOrigin],
            );
        }
    });

    afterAll(async () => {
        for (const server of [worker, ...servers]) await new Promise<void>(resolve => server.close(() => resolve()));
        await closeRuntime();
        await pool.end();
    });

    const command = (path: string, key: string, body: Record<string, unknown>) => executeProvider(
        { method: 'POST', url: path, headers: { 'idempotency-key': key } } as unknown as IncomingMessage,
        decision.actorDid, body,
        commandBody => gateway.command({ path, actorDid: decision.actorDid, body: commandBody }),
        path === '/moderation/policy/apply' ? 'idempotencyKey' : 'commandId',
    );
    const decide = (key: string, body: Record<string, unknown> = {}) => command('/moderation/policy/apply', key, {
        subjectUri: post.subjectUri, action: decision.action, reason: decision.reason,
        occurredAt: decision.occurredAt, expectedUpdatedAt: post.updatedAt, ...body,
    });
    const maintenance = (path: string, body?: unknown, server = 0) => fetch(`${origins[server]}${path}`, {
        method: body ? 'POST' : 'GET',
        headers: { authorization: 'Bearer moderator', 'content-type': 'application/json', 'idempotency-key': `key-${path.split('/').at(-1)}-${server}` },
        ...(body ? { body: JSON.stringify(body) } : {}),
    });
    const refused = async (response: Response, name: string) => {
        const body = await response.json() as { error: { code: string } };
        expect({ status: response.status, code: body.error.code }).toEqual(refusals[name]);
    };

    it('lists the queue and answers for one case', async () => {
        expect(await gateway.readQueue(decision.actorDid)).toEqual({ statusCode: 200, body: queue });
        expect(await command('/moderation/state', 'read-one', { subjectUri: post.subjectUri }))
            .toEqual({ statusCode: 200, body: { item: post } });
        const missing = await command('/moderation/state', 'read-two', { subjectUri: 'at://did:example:nobody/x/y' });
        expect({ status: missing.statusCode, code: (missing.body as { error: { code: string } }).error.code })
            .toEqual(refusals.caseMissing);
    });

    it('records a decision, lists it and refuses the next one from an old view', async () => {
        const decided = fixture('moderation-decided');
        expect(await decide(decision.idempotencyKey)).toEqual({ statusCode: 200, body: decided });
        expect(await command('/moderation/audit', 'read-audit', { subjectUri: post.subjectUri })).toEqual({ statusCode: 200, body: audit });
        const conflict = await decide('another-key', { action: 'restore-visibility', occurredAt: '2026-12-24T09:01:00.000Z' });
        expect({ status: conflict.statusCode, body: conflict.body }).toEqual(fixture('moderation-conflict'));
    });

    it('pauses, resumes and shows an environment override', async () => {
        const pause = fixture('moderation-pause-request');
        const paused = await maintenance('/maintenance/declare', pause);
        expect(paused.status).toBe(200);
        const { maintenance: state } = await paused.json() as { maintenance: Record<string, unknown> };
        expect(state).toMatchObject({ active: true, ...pause });
        // A pause and a resume answer without `environmentOverride`; a read has it.
        expect(Object.keys(state)).not.toContain('environmentOverride');
        const read = await (await maintenance('/maintenance')).json() as { maintenance: Record<string, unknown> };
        expect(Object.keys(read.maintenance).sort()).toEqual(Object.keys(fixture('service-status-paused').maintenance).sort());
        expect(read.maintenance).toEqual({ ...state, environmentOverride: false });
        const resumed = await (await maintenance('/maintenance/resume', {})).json() as { maintenance: Record<string, unknown> };
        expect(resumed.maintenance).toMatchObject({ active: false, reasonCodes: [] });

        const override = fixture('maintenance-override').maintenance;
        const overridden = await (await maintenance('/maintenance', undefined, 1)).json() as { maintenance: Record<string, unknown> };
        expect(overridden.maintenance).toMatchObject({
            active: override.active, environmentOverride: override.environmentOverride,
            reasonCodes: override.reasonCodes, publicMessage: override.publicMessage,
        });
        await refused(await maintenance('/maintenance/resume', {}, 1), 'override');
    });

    it('refuses an old sign-in and a member without the role', async () => {
        signedInAt = new Date(Date.now() - 6 * 60 * 1000);
        await refused(await maintenance('/maintenance/declare', fixture('moderation-pause-request')), 'signInNotRecent');
        role = 'user';
        await refused(await maintenance('/maintenance'), 'accessDenied');
    });
});
