import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage } from 'node:http';
import type { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { ResourceCorrectionService } from '../resource-correction-service.js';
import { authenticateRequest } from './authenticated-request.js';
import { createResourceCorrectionHandler } from './resource-correction-handler.js';

// The correction requests the native apps send and the responses they decode,
// through the real handler and service over SQL-page doubles.
const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    '../../../../packages/mobile-contracts/fixtures/' + name + '.json', import.meta.url,
), 'utf8'));
const { submit, respond } = fixture('correction-requests');
const refusals = fixture('correction-refusals');
const submitted = fixture('correction-submitted');
const waiting = fixture('correction-status').correction;
const mine = fixture('correction-mine');
const actor = 'did:plc:alice';
const headers = { authorization: 'Bearer member' };

const row = (correction: typeof waiting) => ({
    ...correction,
    submitted_at: new Date(correction.submitted_at),
    updated_at: new Date(correction.updated_at),
});
let stored: { hash: unknown; submission: unknown; reporter: unknown } | undefined;

const query = vi.fn(async (sql: string, params: unknown[] = []) => {
    const rows = (found: unknown[]) => ({ rows: found, rowCount: found.length });
    if (sql.startsWith('SELECT id,submission_hash')) {
        return rows(stored?.hash === params[0] ? [{ id: submitted.id, submission_hash: stored?.submission }] : []);
    }
    if (sql.includes('FROM public_resource_listings')) return rows(params[0] === submit.resourceUri ? [{}] : []);
    if (sql.startsWith('INSERT INTO resource_corrections(')) {
        stored = { reporter: params[1], hash: params[2], submission: params[3] };
        return rows([{ id: submitted.id }]);
    }
    if (sql.includes('count(*) OVER()')) return rows(mine.items.map(row));
    if (sql.startsWith('SELECT id,resource_uri')) return rows(stored?.hash === params[0] ? [row(waiting)] : []);
    if (sql.startsWith('SELECT * FROM resource_corrections')) {
        return rows(stored?.hash === params[0] || params[1] === waiting.id ? [row(waiting)] : []);
    }
    return rows([]);
});
const pool = { query, connect: async () => ({ query, release: () => undefined }) } as unknown as Pool;
const authenticate = vi.fn((request: IncomingMessage) => authenticateRequest(request, {
    resolveSession: async () => ({ did: actor }),
    resolveRole: async () => 'user',
}));

describe('mobile correction HTTP contracts', () => {
    const server = createServer();
    let origin: string;
    beforeAll(async () => {
        const handler = createResourceCorrectionHandler(new ResourceCorrectionService(pool), authenticate);
        server.on('request', (request, response) => {
            if (!handler(request, response, new URL(request.url ?? '/', origin))) response.writeHead(404).end();
        });
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('No test port');
        origin = 'http://127.0.0.1:' + address.port;
    });
    afterAll(() => new Promise<void>(resolve => server.close(() => resolve())));
    beforeEach(() => {
        stored = undefined;
        authenticate.mockClear();
    });

    const send = async (path: string, body: unknown, extra: Record<string, string> = {}) => {
        const response = await fetch(origin + path, {
            method: 'POST',
            headers: { 'content-type': 'application/json', ...extra },
            body: JSON.stringify(body),
        });
        return { status: response.status, body: await response.json() };
    };
    const refused = (name: string) => ({
        status: refusals[name].status,
        body: { error: expect.objectContaining({ code: refusals[name].code }) },
    });

    it('takes one report per receipt, without a session', async () => {
        const first = await send('/resource-corrections', submit);
        expect(first).toEqual({ status: 200, body: submitted });
        expect(await send('/resource-corrections', submit)).toEqual(first);
        expect(await send('/resource-corrections', { ...submit, category: 'other' })).toEqual(refused('conflict'));
        expect(stored?.reporter).toBeNull();
        expect(authenticate).not.toHaveBeenCalled();
    });

    it('links a member’s report to their account', async () => {
        expect((await send('/resource-corrections', submit, headers)).status).toBe(200);
        expect(stored?.reporter).toBe(actor);
    });

    it('refuses a short explanation and an unlisted resource', async () => {
        expect(await send('/resource-corrections', { ...submit, explanation: 'short' })).toEqual(refused('invalid'));
        expect(await send('/resource-corrections', { ...submit, resourceUri: 'at://fictional/unlisted' }))
            .toEqual(refused('listing'));
    });

    it('shows a report and takes an answer for its receipt', async () => {
        expect(await send('/resource-corrections/status', { receipt: submit.receipt })).toEqual(refused('receipt'));
        await send('/resource-corrections', submit);
        expect(await send('/resource-corrections/status', { receipt: submit.receipt }))
            .toEqual({ status: 200, body: fixture('correction-status') });
        expect(await send('/resource-corrections/respond', respond))
            .toEqual({ status: 200, body: fixture('correction-responded') });
        expect(await send('/resource-corrections/respond', { ...respond, revision: 1 })).toEqual(refused('changed'));
        expect(authenticate).not.toHaveBeenCalled();
    });

    it('takes a member’s answer by report id', async () => {
        const { receipt: _, ...answer } = respond;
        expect((await send('/resource-corrections/respond', { ...answer, id: waiting.id }, headers)).status).toBe(200);
    });

    it('lists a member’s own reports, and nobody else’s', async () => {
        const response = await fetch(origin + '/resource-corrections?page=1', { headers });
        expect(await response.json()).toEqual(mine);
        expect((await fetch(origin + '/resource-corrections?page=1')).status).toBe(401);
    });
});
