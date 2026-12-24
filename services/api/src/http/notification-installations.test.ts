import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import type { PoolClient } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import type { DurableNotificationService } from '../durable-notification-service.js';
import { authenticateRequest } from './authenticated-request.js';
import { createNotificationHandler } from './notification-handler.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../../packages/mobile-contracts/fixtures/notification-installation-${name}.json`,
    import.meta.url,
), 'utf8'));
const apns = fixture('apns');
const fcm = fixture('fcm');
const registered = fixture('registered');

describe('native installation HTTP contract', () => {
    const actorDid = 'did:plc:installation-owner';
    // Stands in for PostgreSQL; native-installations.postgres.test.ts runs the real SQL.
    const query = vi.fn();
    const execute = vi.fn((_command: unknown, effect: (client: PoolClient) => Promise<{ statusCode: number; body: unknown }>) =>
        effect({ query } as unknown as PoolClient));
    const handler = createNotificationHandler({
        service: { deliversToPhone: () => false } as unknown as DurableNotificationService,
        executor: { execute },
        authenticate: request => authenticateRequest(request, {
            resolveSession: async () => ({ did: actorDid }),
            resolveRole: async () => 'user',
        }),
    });
    const server = createServer((request, response) => {
        if (!handler(request, response, new URL(request.url ?? '/', 'http://localhost'))) {
            response.writeHead(404).end();
        }
    });
    let origin: string;
    const send = (method: string, body: unknown) => fetch(`${origin}/notifications/installations`, {
        method,
        headers: { authorization: 'Bearer native-session', 'content-type': 'application/json' },
        body: JSON.stringify(body),
    });

    beforeAll(async () => {
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('server did not bind');
        origin = `http://127.0.0.1:${address.port}`;
    });
    beforeEach(() => {
        execute.mockClear();
        query.mockReset();
        query.mockImplementation(async (sql: string) => sql.includes('INSERT INTO')
            ? { rows: [{ id: registered.id, expires_at: new Date(registered.expiresAt) }], rowCount: 1 }
            : { rows: [], rowCount: 1 });
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) =>
            server.close(error => (error ? reject(error) : resolve())));
    });

    it.each([['APNs', apns], ['FCM', fcm]])('accepts the %s fixture for the session owner', async (_name, body) => {
        const response = await send('POST', body);
        expect(response.status).toBe(201);
        expect(response.headers.get('cache-control')).toBe('no-store');
        expect(await response.json()).toEqual(registered);
        const insert = query.mock.calls.find(([sql]) => String(sql).includes('INSERT INTO'))!;
        expect(insert[1]).toEqual(expect.arrayContaining([actorDid, body.platform, body.token]));
        // Only the hash of the installation ID reaches the database.
        expect(JSON.stringify(query.mock.calls)).not.toContain(body.installationId);
    });

    it('normalizes the uppercase UUIDs iOS prints', async () => {
        await send('POST', apns);
        const lower = query.mock.calls.find(([sql]) => String(sql).includes('INSERT INTO'))![1][1];
        query.mockClear();
        await send('POST', { ...apns, installationId: apns.installationId.toUpperCase() });
        expect(query.mock.calls.find(([sql]) => String(sql).includes('INSERT INTO'))![1][1]).toBe(lower);
    });

    it('returns the removal fixture', async () => {
        const response = await send('DELETE', fixture('removal'));
        expect(response.status).toBe(200);
        expect(await response.json()).toEqual(fixture('removed'));
    });

    it('returns the conflict fixture without the token', async () => {
        query.mockImplementation(async (sql: string) => {
            if (sql.includes('INSERT INTO')) throw Object.assign(new Error('duplicate key'), { code: '23505' });
            return { rows: [], rowCount: 1 };
        });
        const response = await send('POST', apns);
        const expected = fixture('conflict');
        expect(response.status).toBe(409);
        expect(await response.json()).toEqual({
            error: { ...expected.error, requestId: expect.any(String) },
        });
    });

    it.each([
        ['an unknown platform', { ...apns, platform: 'web' }],
        ['no APNs environment', { ...apns, environment: undefined }],
        ['an unknown APNs environment', { ...apns, environment: 'staging' }],
        ['an environment for FCM', { ...fcm, environment: 'production' }],
        ['a short APNs token', { ...apns, token: apns.token.slice(2) }],
        ['a long APNs token', { ...apns, token: '00'.repeat(101) }],
        ['half a byte in an APNs token', { ...apns, token: `${apns.token}0` }],
        ['uppercase hex', { ...apns, token: 'AB'.repeat(32) }],
        ['an APNs token sent as FCM', { ...fcm, token: apns.token }],
        ['a long FCM token', { ...fcm, token: 'a'.repeat(1025) }],
        ['characters outside an FCM token', { ...fcm, token: `${fcm.token} ` }],
        ['a token that is not text', { ...apns, token: 7 }],
        ['a UUID that is not random', { ...apns, installationId: '3f2b8c1e-5d4a-1e6f-9a7b-0c1d2e3f4a5b' }],
        ['device details', { ...apns, deviceModel: 'Fictional Phone 1' }],
        ['another account', { ...apns, ownerDid: 'did:plc:hostile' }],
    ])('refuses %s before storing anything', async (_name, body) => {
        const response = await send('POST', body);
        const text = await response.text();
        expect(response.status).toBe(400);
        expect(JSON.parse(text).error.code).toBe('INVALID_INSTALLATION');
        expect(text).not.toContain(apns.token);
        expect(execute).not.toHaveBeenCalled();
    });

    it('does not turn a malformed removal into removing every phone', async () => {
        for (const body of [{ installationId: '' }, { installationId: 'nope' }, { installationID: apns.installationId }]) {
            expect((await send('DELETE', body)).status).toBe(400);
        }
        expect(execute).not.toHaveBeenCalled();
    });

    it('requires a session', async () => {
        const response = await fetch(`${origin}/notifications/installations`, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(apns),
        });
        expect(response.status).toBe(401);
        expect(execute).not.toHaveBeenCalled();
    });
});
