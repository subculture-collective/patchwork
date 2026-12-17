import { aidPostSchema } from '@patchwork/at-lexicons';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { Pool } from 'pg';
import { afterAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { PostgresLifecycleRepository } from './db/lifecycle-repository.js';
import { AidPostCommandService, type AidPostClient } from './records/aid-post-command-service.js';
import { AuthoringReceiptService } from './authoring-receipts.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createAccountRequestsHandler } from './http/account-requests-handler.js';
import { authenticateRequest } from './http/authenticated-request.js';
import { PublicHttpError } from './http/error-response.js';
import { PostgresRetentionService } from './db/retention-service.js';

const databaseUrl = process.env.TEST_DATABASE_URL;
describe('durable authoring receipts', () => {
    const pool = new Pool({ connectionString: databaseUrl });
    const service = new AuthoringReceiptService(pool);
    const executor = new PostgresIdempotencyExecutor(pool);
    const owner = 'did:plc:receiptowner';
    const other = 'did:plc:receiptother';
    const uri = `at://${owner}/app.patchwork.aid.post/request`;
    const command = { actorDid: owner, method: 'POST', pathname: '/at/aid-posts', idempotencyKey: 'receipt-create', body: {} };
    const response = { statusCode: 201, body: { uri, cid: 'cid-new', record: { title: 'Groceries tomorrow', status: 'open', description: 'Public description' } } };
    beforeEach(async () => {
        await pool.query('TRUNCATE operational_audit_events, aid_authoring_receipts, http_idempotency_commands, request_workflows, indexer_aid_post_projections, account_deactivations CASCADE');
    });
    afterAll(async () => pool.end());
    const create = () => executor.execute(command, async () => response);
    const project = async (cid: string) => {
        await pool.query(`INSERT INTO indexer_aid_post_projections (
            uri, collection, cid, revision, author_did_hash, title, description, category, urgency, status,
            searchable_text, latitude, longitude, precision_km, record_created_at, record_updated_at, source_cursor, source_event_id, projected_at)
            VALUES ($1, 'app.patchwork.aid.post', $2, 'rev', repeat('a',64), 'Groceries tomorrow', 'Description', 'food', 'low', 'open',
            'groceries', 41.88, -87.63, 3, NOW(), NOW(), 1, 'receipt-event', NOW())
            ON CONFLICT (uri) DO UPDATE SET cid = EXCLUDED.cid`, [uri, cid]);
    };
    it('repairs an interrupted remote create after restart without overwriting conflicts', async () => {
        const { record } = JSON.parse(await readFile(new URL('../../../packages/mobile-contracts/fixtures/authoring-post.json', import.meta.url), 'utf8'));
        record.location = { countryCode: "US", countyId: "17031" };
        const intent = { ...command, body: record };
        const records = new Map<string, Awaited<ReturnType<AidPostClient['get']>>>();
        const client: AidPostClient = {
            async create(value, key) {
                const uri = `at://${owner}/app.patchwork.aid.post/${key}`;
                if (records.has(uri)) throw new Error('already exists');
                const result = { uri, cid: 'source', record: aidPostSchema.parse(value) };
                records.set(uri, result);
                return result;
            },
            async get(uri) { return records.get(uri)!; },
            update: vi.fn(), delete: vi.fn(),
        };
        const publish = () => new AidPostCommandService(async () => client)
            .create('session', record, intent.idempotencyKey, owner);
        await expect(executor.executeRemote(intent, async () => {
            await publish();
            expect((await pool.query('SELECT status_code FROM http_idempotency_commands')).rows).toEqual([{ status_code: null }]);
            throw new Error('interrupted');
        })).rejects.toThrow('interrupted');
        const existing = [...records.values()][0]!;
        const original = existing.record;
        existing.record = { ...original, title: 'Another post' };
        const retry = () => new PostgresIdempotencyExecutor(pool).executeRemote(intent,
            async () => ({ statusCode: 201, body: await publish() }));
        await expect(retry()).rejects.toMatchObject({ code: 'REVISION_CONFLICT' });
        expect(existing.record.title).toBe('Another post');
        expect((await service.list(owner, new URLSearchParams())).total).toBe(0);
        existing.record = original;
        await retry();
        await retry();
        expect(records.size).toBe(1);
        expect((await service.list(owner, new URLSearchParams())).total).toBe(1);
        expect((await pool.query('SELECT * FROM request_workflows')).rowCount).toBe(1);
    });
    it('matches native owner fixtures through indexing, sync retry, conflict and deletion', async () => {
        await create();
        await pool.query("UPDATE aid_authoring_receipts SET source_written_at = '2026-07-10T12:00:00Z'");
        const check = async (state: string) => {
            const fixture = new URL(`../../../packages/mobile-contracts/fixtures/publication-${state}.json`, import.meta.url);
            expect(await service.list(owner, new URLSearchParams())).toEqual(JSON.parse(await readFile(fixture, 'utf8')));
            expect((await service.list(other, new URLSearchParams({ uri }))).total).toBe(0);
        };
        await project('older');
        await check('indexing');
        await project('cid-new');
        await check('projected');
        await pool.query("UPDATE request_workflows SET public_sync_state='failed', public_sync_error_code='REVISION_CONFLICT'");
        await check('conflict');
        await pool.query("UPDATE request_workflows SET public_sync_error_code='PDS_UNAVAILABLE'");
        await check('failed');
        await pool.query("UPDATE request_workflows SET public_sync_state='pending', public_sync_error_code=NULL");
        await check('sync-pending');
        await pool.query("UPDATE request_workflows SET public_sync_state='synced'");
        await check('projected');
        await executor.execute({ ...command, method: 'DELETE', body: { uri } }, async () => ({ statusCode: 204, body: null }));
        await check('deleted');
    });
    it('persists a minimal receipt and private workflow before projection, replaying without duplicates', async () => {
        await create();
        await executor.execute(command, async () => { throw new Error('must replay'); });
        expect((await service.list(owner, new URLSearchParams())).requests).toEqual([
            expect.objectContaining({ uri, title: 'Groceries tomorrow', publication: 'pending', status: 'open' }),
        ]);
        expect((await pool.query('SELECT requester_did, public_cid FROM request_workflows WHERE post_uri=$1', [uri])).rows)
            .toEqual([{ requester_did: owner, public_cid: 'cid-new' }]);
        expect((await service.list(other, new URLSearchParams({ uri }))).requests).toEqual([]);
        const receipt = (await pool.query('SELECT * FROM aid_authoring_receipts')).rows[0];
        expect(receipt).not.toHaveProperty('description');
        expect(receipt).not.toHaveProperty('latitude');
        // The account view outlives the short command replay window.
        await pool.query('DELETE FROM http_idempotency_commands');
        expect((await service.list(owner, new URLSearchParams())).total).toBe(1);
    });
    it('records an offer as an offer workflow and lists it with its post type', async () => {
        const offerUri = `at://${owner}/app.patchwork.aid.post/offer`;
        await executor.execute({ ...command, idempotencyKey: 'receipt-offer' }, async () => ({
            statusCode: 201, body: { uri: offerUri, cid: 'cid-offer', record: { title: 'Spare crib', status: 'open', postType: 'offer' } },
        }));
        expect((await pool.query('SELECT post_type FROM request_workflows WHERE post_uri=$1', [offerUri])).rows).toEqual([{ post_type: 'offer' }]);
        expect((await service.list(owner, new URLSearchParams({ uri: offerUri }))).requests).toEqual([
            expect.objectContaining({ uri: offerUri, postType: 'offer' }),
        ]);
        await create();
        expect((await pool.query('SELECT post_type FROM request_workflows WHERE post_uri=$1', [uri])).rows).toEqual([{ post_type: 'request' }]);
    });
    it('rejects a mid-flight status change and retries against the new revision', async () => {
        await create();
        const lifecycle = new PostgresLifecycleRepository(pool);
        const at: AidPostClient = {
            create: vi.fn(), delete: vi.fn(), update: vi.fn(),
            get: async () => ({
                uri, cid: 'cid-new',
                record: {
                    ...response.body.record, status: 'open', $type: 'app.patchwork.aid.post',
                    version: '1.0.0', category: 'food', urgency: 'medium',
                    createdAt: '2026-07-11T02:00:00.000Z',
                    location: { latitude: 41.88, longitude: -87.63, precisionKm: 1 },
                },
            }),
        };
        const posts = new AidPostCommandService(async () => at, undefined, lifecycle);
        const body = { uri, expectedCid: 'cid-new', updatedAt: '2026-07-11T02:01:00.000Z' };
        const read = at.get;
        at.get = async postUri => {
            await pool.query("UPDATE request_workflows SET current_status = 'resolved' WHERE post_uri = $1", [uri]);
            return read(postUri);
        };
        await expect(posts.reconcileStatus('session', body)).rejects.toMatchObject({
            code: 'REVISION_CONFLICT', retryable: true,
        });
        expect(await lifecycle.get(uri)).toMatchObject({
            publicSyncState: 'pending', currentStatus: 'resolved', publicCid: 'cid-new',
        });
        at.get = read;
        at.update = async (uri, _, record) => ({ uri, cid: 'cid-resolved', record: aidPostSchema.parse(record) });
        await posts.reconcileStatus('session', body);
        expect(await lifecycle.get(uri)).toMatchObject({
            publicSyncState: 'synced', publicStatus: 'resolved', publicCid: 'cid-resolved',
        });
    });
    it('converges on an unchanged PDS record across fresh reconciliation keys', async () => {
        await create();
        const lifecycle = new PostgresLifecycleRepository(pool);
        const at: AidPostClient = {
            create: vi.fn(), delete: vi.fn(), update: vi.fn(),
            get: async () => ({
                uri, cid: 'cid-new',
                record: {
                    ...response.body.record, status: 'open', $type: 'app.patchwork.aid.post',
                    version: '1.0.0', category: 'food', urgency: 'medium',
                    createdAt: '2026-07-11T02:00:00.000Z',
                    location: { latitude: 41.88, longitude: -87.63, precisionKm: 1 },
                },
            }),
        };
        const posts = new AidPostCommandService(async () => at, undefined, lifecycle);
        const body = { uri, expectedCid: 'cid-new', updatedAt: '2026-07-11T02:01:00.000Z' };
        for (const idempotencyKey of ['sync-first', 'sync-again']) {
            await executor.execute({
                ...command, pathname: '/at/aid-posts/status/reconcile', idempotencyKey, body,
            }, async () => ({ statusCode: 200, body: await posts.reconcileStatus('session', body) }));
            expect((await lifecycle.get(uri))?.publicSyncState).toBe('synced');
        }
        expect(at.update).not.toHaveBeenCalled();
        const audit = await pool.query(
            "SELECT 1 FROM operational_audit_events WHERE subject_uri = $1 AND action = 'request.public_status_synced'",
            [uri],
        );
        expect(audit.rowCount).toBe(1);
        await project('cid-old');
        expect((await service.list(owner, new URLSearchParams())).requests[0]?.publication).toBe('pending');
        await project('cid-new');
        expect((await service.list(owner, new URLSearchParams())).requests[0]?.publication).toBe('projected');
    });
    it('ignores a delayed reconciliation receipt after a newer checkpoint', async () => {
        await create();
        await executor.execute({
            ...command, pathname: '/at/aid-posts/status/reconcile', idempotencyKey: 'late-receipt',
        }, async () => ({
            statusCode: 200, body: { ...response.body, cid: 'cid-old' },
        }));
        expect(await service.projection(uri, 'cid-old')).toMatchObject({ sourceCid: 'cid-new' });
    });
    it('requires the current source version in the indexer before acknowledging publication', async () => {
        await create();
        await project('cid-old');
        expect((await service.projection(uri, 'cid-new')).state).toBe('pending');
        expect((await service.list(owner, new URLSearchParams())).requests[0]?.publication).toBe('pending');
        await project('cid-new');
        expect((await service.projection(uri, 'cid-new')).state).toBe('projected');
        expect((await service.list(owner, new URLSearchParams())).requests[0]?.publication).toBe('projected');
    });
    it('does not persist malformed or failed source acknowledgments', async () => {
        await expect(executor.execute(command, async () => ({ statusCode: 201, body: { ...response.body, uri: `at://${other}/app.patchwork.aid.post/request` } }))).rejects.toThrow('owner mismatch');
        expect((await pool.query('SELECT COUNT(*) FROM http_idempotency_commands')).rows[0].count).toBe('0');
        await executor.execute(command, async () => ({ statusCode: 503, body: { error: 'unavailable' } }));
        expect((await service.list(owner, new URLSearchParams())).total).toBe(0);
    });
    it('keeps deleted receipts out of account results even when a stale projection remains', async () => {
        await create(); await project('cid-new');
        await executor.execute({ ...command, method: 'DELETE', idempotencyKey: 'receipt-delete', body: { uri } }, async () => ({ statusCode: 200, body: { deleted: true } }));
        expect((await service.list(owner, new URLSearchParams())).total).toBe(0);
    });
    it('pages owned requests stably and includes legacy projected and unprojected workflows', async () => {
        await project('cid-old');
        await pool.query(`INSERT INTO aid_authoring_receipts (post_uri, owner_did, title, source_cid, public_status)
            SELECT 'at://' || $1 || '/app.patchwork.aid.post/' || n, $1, 'Request ' || n, 'cid', 'open' FROM generate_series(1, 21) n`, [owner]);
        await pool.query(`INSERT INTO request_workflows(post_uri, requester_did, current_status, create_command_id, created_at, updated_at)
            VALUES ($1, $2, 'open', 'receipt-legacy', NOW(), NOW())`, [uri + '-legacy', owner]);
        const first = await service.list(owner, new URLSearchParams());
        const second = await service.list(owner, new URLSearchParams({ page: '2' }));
        expect(first).toMatchObject({ total: 23, hasNextPage: true });
        expect(first.requests).toHaveLength(20);
        expect(second.requests).toHaveLength(3);
        expect(new Set([...first.requests, ...second.requests].map(row => row.uri)).size).toBe(23);
        expect((await service.list(owner, new URLSearchParams({ page: '3' }))).total).toBe(23);
        await expect(service.list(owner, new URLSearchParams({ page: '-1' }))).rejects.toMatchObject({ statusCode: 400 });
    });
    it('recovers recent pre-migration acknowledgments, but does not resurrect writes after an ambiguous deletion', async () => {
        await create();
        await pool.query('TRUNCATE aid_authoring_receipts, request_workflows CASCADE');
        const migration = await readFile(new URL('./db/migrations/0027_aid_authoring_receipts.sql', import.meta.url), 'utf8');
        await pool.query(migration);
        expect((await service.list(owner, new URLSearchParams())).total).toBe(1);
        await executor.execute({ ...command, method: 'DELETE', idempotencyKey: 'legacy-delete', body: { uri } }, async () => ({ statusCode: 204, body: null }));
        await pool.query('TRUNCATE aid_authoring_receipts, request_workflows CASCADE');
        await pool.query(migration);
        expect((await service.list(owner, new URLSearchParams())).total).toBe(0);
    });
    it('uses a newer authoring receipt instead of a stale workflow version and keeps pending status sync unconfirmed', async () => {
        await create(); await project('cid-new');
        await executor.execute({ ...command, method: 'PUT', idempotencyKey: 'edit-request' }, async () => ({
            ...response, statusCode: 200, body: { ...response.body, cid: 'cid-edited' },
        }));
        expect(await service.projection(uri, 'cid-new')).toMatchObject({ sourceCid: 'cid-edited', state: 'pending' });
        await project('cid-edited');
        await pool.query("UPDATE request_workflows SET public_sync_state = 'failed' WHERE post_uri=$1", [uri]);
        expect((await service.list(owner, new URLSearchParams())).requests[0]?.publication).toBe('pending');
    });

    it('enforces receipt retention', async () => {
        await create();
        await pool.query("UPDATE aid_authoring_receipts SET retention_until = NOW() - INTERVAL '1 day'");
        expect((await new PostgresRetentionService(pool).enforce(new Date())).authoringReceipts).toBe(1);
        expect((await pool.query('SELECT COUNT(*) FROM aid_authoring_receipts')).rows[0].count).toBe('0');
    });
    it('authenticates HTTP reads and ignores an attacker-supplied owner', async () => {
        await create();
        const handler = createAccountRequestsHandler(service, request => authenticateRequest(request, {
            resolveSession: async token => { if (token !== 'other') throw new PublicHttpError(401, 'SESSION_EXPIRED', 'Sign in again.'); return { did: other }; },
            resolveRole: async () => 'user',
        }));
        const server = createServer((req, res) => { if (!handler(req, res, new URL(req.url!, 'http://localhost'))) res.writeHead(404).end(); });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const address = server.address(); if (!address || typeof address === 'string') throw new Error('No address');
        const url = `http://127.0.0.1:${address.port}/account/requests?ownerDid=${owner}`;
        try {
            expect((await fetch(url)).status).toBe(401);
            const result = await fetch(url, { headers: { authorization: 'Bearer other' } });
            expect(result.headers.get('cache-control')).toBe('no-store');
            expect(await result.json()).toMatchObject({ requests: [], total: 0 });
            expect((await fetch(url, { method: 'POST' })).status).toBe(405);
        } finally { server.close(); await once(server, 'close'); }
    });
});
