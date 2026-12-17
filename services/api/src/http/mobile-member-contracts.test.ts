import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage } from 'node:http';
import type { Pool, PoolClient } from 'pg';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { aidPostSchema } from '@patchwork/at-lexicons';
import { AidPostCommandService } from '../records/aid-post-command-service.js';
import { CoordinationService } from '../coordination-service.js';
import { DurableChatService } from '../durable-chat-service.js';
import { authenticateRequest } from './authenticated-request.js';
import { createChatHandler } from './chat-handler.js';
import { createCoordinationHandler } from './coordination-handler.js';
import { createIdempotentMutation } from './idempotent-mutation.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    '../../../../packages/mobile-contracts/fixtures/' + name + '.json', import.meta.url,
), 'utf8'));
const post = fixture('authoring-post');
const actor = 'did:plc:alice';
const helper = 'did:plc:bob';
const conversationId = '11111111-1111-4111-8111-111111111111';
const time = '2026-07-10T12:00:00.000Z';
const headers = { authorization: 'Bearer member' };
const connection = {
    connection_id: 'connection-1', offer_id: 'offer-1', request_uri: post.uri,
    requester_did: actor, helper_did: helper, status: 'active', current_status: 'assigned',
    accepted_at: time, completed_at: null as string | null, updated_at: time,
};

const query = vi.fn(async (sql: string, params: unknown[]) => {
    if (sql.includes('FROM coordination_connections connection')) return { rows: [connection] };
    if (sql.includes('SELECT connection_id, offer_id')) return { rows: [connection] };
    if (sql.includes('SELECT * FROM chat_conversations')) {
        return { rows: [{ kind: 'direct', status: 'active', connection_id: connection.connection_id, conversation_id: conversationId }] };
    }
    if (sql.includes('FROM chat_messages m')) {
        const rows = [2, 1].filter(n => params[2] === null || n < Number(params[2]));
        return { rows: rows.map(sequence => ({
            sequence, message_id: 'message-' + sequence, conversation_id: conversationId,
            author_did: helper, body: 'On my way.', status: 'active', created_at: time, redacted_at: null,
        })) };
    }
    return { rows: [], rowCount: 0 };
});
const pool = { query } as unknown as Pool;
const authenticate = (request: IncomingMessage) => authenticateRequest(request, {
    resolveSession: async () => ({ did: actor }),
    resolveRole: async () => 'user',
});
const executeIdempotent = createIdempotentMutation({ execute: (_, effect) => effect({ query } as unknown as PoolClient) });

describe('mobile member HTTP contracts', () => {
    const server = createServer();
    let origin: string;
    beforeAll(async () => {
        vi.stubEnv('NODE_ENV', 'test');
        vi.stubEnv('ATPROTO_SERVICE_DID', 'did:example:patchwork-test');
        vi.stubEnv('API_DATA_SOURCE', 'fixture');
        vi.stubEnv('API_PUBLIC_ORIGIN', 'https://patchwork.test');
        const { createAidPostHandler } = await import('../index.js');
        const service = new AidPostCommandService(async () => ({
            create: async record => ({ uri: post.uri, cid: post.cid, record: aidPostSchema.parse(record) }),
            get: async uri => ({ ...post, uri }),
            update: vi.fn(), delete: vi.fn(),
        }));
        const coordination = new CoordinationService(pool);
        vi.spyOn(coordination, 'runExpirySweep').mockResolvedValue({
            offersExpired: 0, connectionsExpired: 0, inboxDeleted: 0, feedbackDeleted: 0,
        });
        const handlers = [
            createAidPostHandler(authenticate, async () => service, executeIdempotent, { executeRemote: (_, effect) => effect() }),
            createCoordinationHandler({ authenticate, executeIdempotent, service: coordination }),
            createChatHandler({ authenticate, executeIdempotent, service: new DurableChatService(pool) }),
        ];
        server.on('request', (request, response) => {
            const url = new URL(request.url ?? '/', origin);
            if (!handlers.some(handle => handle(request, response, url))) response.writeHead(404).end();
        });
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('No test port');
        origin = 'http://127.0.0.1:' + address.port;
    }, 30000);
    afterAll(async () => {
        vi.unstubAllEnvs();
        await new Promise<void>(resolve => server.close(() => resolve()));
    });

    it.each([
        ['GET', '/at/aid-posts'], ['POST', '/at/aid-posts'],
        ['GET', '/coordination/mine'], ['GET', '/chat/conversations'], ['GET', '/chat/messages'],
    ])('requires a session for %s %s', async (method, path) => {
        const response = await fetch(origin + path, { method });
        expect(response.status).toBe(401);
        expect(await response.json()).toMatchObject({ error: { code: 'AUTHENTICATION_REQUIRED', message: expect.any(String) } });
    });

    it('publishes and reads a county post without optional coordinates', async () => {
        const url = origin + '/at/aid-posts';
        const created = await fetch(url, {
            method: 'POST', body: JSON.stringify({ ...post.record, location: { countryCode: 'US', countyId: '17031' } }),
            headers: { ...headers, 'content-type': 'application/json', 'idempotency-key': 'mobile-create-001' },
        });
        expect(created.status).toBe(201);
        expect(await created.json()).toEqual(post);
        const read = await fetch(url + '?uri=' + encodeURIComponent(post.uri), { headers });
        expect(read.status).toBe(200);
        expect(await read.json()).toEqual(post);
        const missing = await fetch(url, { headers });
        expect(missing.status).toBe(400);
        expect(await missing.json()).toMatchObject({ error: { code: 'INVALID_COMMAND' } });
    });

    it('renders the session counterpart and passes through new status values', async () => {
        const url = origin + '/coordination/mine?actorDid=' + helper;
        const response = await fetch(url, { headers });
        expect(response.status).toBe(200);
        expect(await response.json()).toEqual(fixture('connection-mine'));
        query.mockResolvedValueOnce({ rows: [] }).mockResolvedValueOnce({ rows: [{ ...connection, status: 'future' }] });
        expect(await (await fetch(url, { headers })).json()).toMatchObject({ connections: [{ status: 'future' }] });
    });

    it('returns completed coordination and denies blocked message retries without reading messages', async () => {
        const completed = '2026-07-10T13:00:00.000Z';
        query.mockResolvedValueOnce({ rows: [] }).mockResolvedValueOnce({
            rows: [{ ...connection, status: 'completed', completed_at: completed, updated_at: completed }],
        });
        expect(await (await fetch(origin + '/coordination/mine', { headers })).json()).toEqual(fixture('connection-closed'));
        const original = query.getMockImplementation()!;
        query.mockClear();
        query.mockImplementation(async (sql, params) => sql.includes('FROM user_blocks')
            ? { rows: [], rowCount: 1 } : original(sql, params));
        try {
            for (const suffix of ['', '&before=2']) {
                const response = await fetch(origin + '/chat/messages?conversationId=' + conversationId + suffix, { headers });
                expect(response.status).toBe(409);
                const body = await response.json() as { error: { requestId: string } };
                expect(body.error.requestId).toEqual(expect.any(String));
                body.error.requestId = 'connection-blocked';
                expect(body).toEqual(fixture('connection-inaccessible'));
            }
            expect(query.mock.calls.some(([sql]) => sql.includes('FROM chat_messages m'))).toBe(false);
        } finally {
            query.mockImplementation(original);
        }
    });

    it('reads conversations and follows the message cursor to the last page', async () => {
        const list = await fetch(origin + '/chat/conversations', { headers });
        expect(list.status).toBe(200);
        expect(await list.json()).toEqual({ conversations: [] });
        const url = origin + '/chat/messages?conversationId=' + conversationId + '&limit=1';
        const first = await fetch(url, { headers });
        expect(first.status).toBe(200);
        const page = await first.json() as { nextCursor: number };
        expect(page).toEqual(fixture('connection-messages'));
        const last = await fetch(url + '&before=' + page.nextCursor, { headers });
        expect(await last.json()).toMatchObject({ messages: [{ sequence: 1 }], nextCursor: null });
        const invalid = await fetch(url + '&before=0', { headers });
        expect(invalid.status).toBe(400);
        expect(await invalid.json()).toMatchObject({ error: { code: 'INVALID_CHAT_CURSOR' } });
    });
});
