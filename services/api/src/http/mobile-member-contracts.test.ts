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
import { IdempotencyError, type PostgresIdempotencyExecutor } from './idempotency-store.js';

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
const execute = vi.fn<PostgresIdempotencyExecutor['execute']>((_, effect) => effect({ query } as unknown as PoolClient));
const executeIdempotent = createIdempotentMutation({ execute });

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

    describe('one chat', () => {
        const messageId = '33333333-3333-4333-8333-333333333333';
        const chat = {
            kind: 'direct', status: 'active', conversation_id: conversationId, room_id: null, version: 1, closed_at: null,
            connection_id: '00000000-0000-4000-8000-000000000002', created_at: time, updated_at: time,
        };
        const message = { message_id: messageId, sequence: 3, conversation_id: conversationId, author_did: helper,
            body: 'On my way.', status: 'active', created_at: time, redacted_at: null as string | null };
        const none = { rows: [], rowCount: 0 };
        const found = { rows: [], rowCount: 1 };
        type Answer = { rows: unknown[]; rowCount?: number };
        const answers: [string, () => Answer][] = [
            ['SELECT * FROM chat_conversations WHERE connection_id', () => none],
            ['chat_conversations', () => ({ rows: [chat] })],
            ['MAX(m.sequence)', () => ({ rows: [{ last_sequence: '3', last_message_at: time, last_read_sequence: '1', unread: '1' }] })],
            ['ORDER BY m.sequence DESC', () => ({ rows: [
                { ...message, receipt_state: 'delivered' },
                { ...message, message_id: 'message-2', sequence: 2, body: null, status: 'redacted', redacted_at: time },
                { ...message, message_id: 'message-1', sequence: 1, author_did: actor, body: 'I am home until five.', receipt_state: 'read' },
            ] })],
            ['INSERT INTO chat_messages', () => ({ rows: [{ ...message, author_did: actor, body: 'See you soon.' }] })],
            ['SELECT 1 FROM chat_messages', () => none],
            ['UPDATE chat_messages', () => ({ rows: [{ ...message, author_did: actor, body: null, status: 'redacted', redacted_at: time }] })],
            ['SELECT * FROM chat_messages', () => ({ rows: [message] })],
            ['INSERT INTO abuse_reports', () => ({ rows: [{ report_id: 1 }] })],
        ];
        /** Answers from the first matching line of `changes`, then of `answers`, then as the other tests do. */
        const answering = async (changes: [string, () => Answer][], run: () => Promise<void>) => {
            const original = query.getMockImplementation()!;
            query.mockImplementation((async (sql: string, params: unknown[]) =>
                [...changes, ...answers].find(([part]) => sql.includes(part))?.[1]() ?? original(sql, params)) as typeof original);
            try { await run(); } finally { query.mockImplementation(original); }
        };
        const call = async (path: string, body?: unknown) => {
            const response = await fetch(origin + path, body
                ? { method: 'POST', body: JSON.stringify(body), headers: { ...headers, 'content-type': 'application/json', 'idempotency-key': 'mobile-chat-001' } }
                : { headers });
            return { status: response.status, body: await response.json() as Record<string, any> };
        };
        const thread = '/chat/messages?conversationId=' + conversationId;
        const text = { conversationId, clientMessageId: messageId, body: 'See you soon.' };
        const about = { conversationId, messageId };

        it('opens, reads, sends, removes and reports', () => answering([], async () => {
            const opened = await call('/chat/conversations', { kind: 'direct', connectionId: chat.connection_id });
            expect(opened).toEqual({ status: 201, body: fixture('chat-opened') });
            expect(await call('/chat/conversations')).toEqual({ status: 200, body: fixture('chat-conversations') });
            expect(await call(thread)).toEqual({ status: 200, body: fixture('chat-messages') });
            expect(await call('/chat/messages', text)).toEqual({ status: 201, body: fixture('chat-sent') });
            expect(await call('/chat/read', { conversationId, throughMessageId: messageId }))
                .toEqual({ status: 200, body: fixture('chat-read') });
            expect(await call('/chat/messages/redactions', about)).toEqual({ status: 200, body: fixture('chat-removed') });
            expect(await call('/chat/reports', { ...about, reason: 'other' })).toEqual({ status: 201, body: fixture('chat-reported') });
        }));

        it('refuses with the codes an app explains', async () => {
            const refused = async (name: string, path: string, body: unknown, ...changes: [string, () => Answer][]) =>
                answering(changes, async () => {
                    const answer = await call(path, body);
                    expect({ status: answer.status, code: answer.body.error?.code }, name).toEqual(fixture('chat-refusals')[name]);
                });
            await refused('blocked', thread, undefined, ['FROM user_blocks', () => found]);
            await refused('connectionEnded', thread, undefined,
                ['FROM coordination_connections connection', () => ({ rows: [{ ...connection, status: 'completed' }] })]);
            await refused('closed', thread, undefined, ['chat_conversations', () => ({ rows: [{ ...chat, status: 'closed' }] })]);
            await refused('missing', thread, undefined, ['chat_conversations', () => none]);
            await refused('deactivated', thread, undefined, ['FROM account_deactivations', () => found]);
            await refused('underReview', thread, undefined, ['FROM moderation_queue_items', () => found]);
            await refused('tooMany', '/chat/messages', text, ['SELECT 1 FROM chat_messages', () => found]);
            await refused('invalidMessage', '/chat/messages', { ...text, body: 'x'.repeat(2001) });
            await refused('notRemovable', '/chat/messages/redactions', about, ['UPDATE chat_messages', () => none]);
            await refused('notReportable', '/chat/reports', { ...about, reason: 'other' }, ['SELECT * FROM chat_messages', () => none]);
            execute.mockRejectedValueOnce(new IdempotencyError());
            await refused('changedText', '/chat/messages', text);
        });
    });
});
