import { generateKeyPairSync, randomBytes, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import type { OAuthAdapter } from '@patchwork/at-client';
import { CURRENT_POLICY_VERSION } from '@patchwork/shared';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { AccountPrivacyService } from './account-privacy-service.js';
import { AtAuthService } from './auth/at-auth-service.js';
import { PostgresBrowserSessionRepository } from './auth/session-repository.js';
import { CommandPool } from './db/command-pool.js';
import { PostgresRetentionService } from './db/retention-service.js';
import { DurableNotificationService } from './durable-notification-service.js';
import { authenticateRequest, unauthorizedWhenSessionExpired } from './http/authenticated-request.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createNotificationHandler } from './http/notification-handler.js';
import { PostgresProjectionQueryService } from './query-service.js';
import {
    MAX_INSTALLATIONS_PER_ACCOUNT, endInstallationsForSession, registerInstallation,
} from './native-installations.js';

const alice = 'did:plc:installation-alice';
const bob = 'did:plc:installation-bob';
const path = '/notifications/installations';
const hour = 60 * 60_000;
const apnsToken = () => randomBytes(32).toString('hex');
const phone = (token = apnsToken()) => ({
    platform: 'apns' as const, environment: 'production' as const, installationId: randomUUID(), token,
});
const listen = async (server: Server) => {
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
    const address = server.address();
    if (!address || typeof address === 'string') throw new Error('server did not bind');
    return `http://127.0.0.1:${address.port}`;
};
const close = (server: Server) => new Promise<void>((resolve, reject) =>
    server.close(error => (error ? reject(error) : resolve())));

describe('native notification installations', () => {
    const pool = new CommandPool({ connectionString: process.env.TEST_DATABASE_URL });
    const sessions = new PostgresBrowserSessionRepository(pool);
    const auth = new AtAuthService({ revoke: async () => undefined } as unknown as OAuthAdapter, sessions);
    const notifications = new DurableNotificationService(pool, {
        push: { send: async () => { throw new Error('a phone must not be sent to'); } },
    });
    const handler = createNotificationHandler({
        service: notifications,
        executor: new PostgresIdempotencyExecutor(pool),
        authenticate: request => authenticateRequest(request, {
            resolveSession: unauthorizedWhenSessionExpired(token => auth.current(token)),
            resolveRole: async () => 'user',
        }),
    });
    const server = createServer((request, response) => {
        if (!handler(request, response, new URL(request.url!, 'http://localhost'))) response.writeHead(404).end();
    });
    let origin: string;

    const send = async (session: string, method: string, body: unknown, key: string = randomUUID()) => {
        const response = await fetch(`${origin}${path}`, {
            method,
            headers: { authorization: `Bearer ${session}`, 'content-type': 'application/json', 'idempotency-key': key },
            body: JSON.stringify(body),
        });
        return { status: response.status, body: await response.json() as Record<string, unknown> };
    };
    const signIn = (did: string) => sessions.create(did, new Date(Date.now() + hour));
    const rows = async () => (await pool.query<{ id: string; owner_did: string; token: string }>(
        'SELECT id, owner_did, token FROM notification_installations ORDER BY created_at, id')).rows;
    const targets = async () => (await rows()).map(row => [row.owner_did, row.token]);
    /** The session stops working and the retention job removes its row. */
    const expireSessions = async () => {
        await pool.query("UPDATE patchwork_browser_sessions SET expires_at = NOW() - INTERVAL '1 minute'");
        await new PostgresRetentionService(pool).enforce();
    };

    beforeAll(async () => { origin = await listen(server); });
    beforeEach(async () => {
        await pool.query(`TRUNCATE notification_installations, notification_intents, account_preferences,
            account_policy_consents, patchwork_browser_sessions, at_oauth_sessions, http_idempotency_commands,
            account_deactivations CASCADE`);
        for (const did of [alice, bob]) {
            await pool.query(`INSERT INTO at_oauth_sessions (did, encrypted_payload) VALUES ($1, 'fictional')`, [did]);
            await pool.query(`INSERT INTO account_preferences (did, privacy, notifications, visibility, language,
                    location, created_at, updated_at)
                VALUES ($1, 'community', '{"inApp":true,"email":false,"push":true}', 'authenticated', 'en',
                    '{"sharing":"approximate","noPermanentAddress":false}', NOW(), NOW())`, [did]);
        }
    });
    afterAll(async () => { await close(server); await pool.end(); });

    it('requires the push opt-in', async () => {
        await pool.query(`UPDATE account_preferences SET notifications = notifications || '{"push":false}' WHERE did = $1`, [alice]);
        const session = await signIn(alice);
        expect(await send(session, 'POST', phone())).toMatchObject({
            status: 409, body: { error: { code: 'PUSH_OPT_IN_REQUIRED' } },
        });
        await pool.query('DELETE FROM account_preferences WHERE did = $1', [alice]);
        expect((await send(session, 'POST', phone())).status).toBe(409);
        expect(await rows()).toEqual([]);
    });

    it('keeps several phones and replaces a rotated token in place', async () => {
        const session = await signIn(alice);
        const first = phone();
        const second = {
            platform: 'fcm' as const, installationId: randomUUID(), token: `fictional:${'x'.repeat(120)}`,
        };
        const registered = await send(session, 'POST', first);
        expect(registered).toMatchObject({ status: 201, body: { deliveryAvailable: false } });
        expect((await send(session, 'POST', second)).status).toBe(201);

        const rotated = { ...first, token: apnsToken() };
        expect(await send(session, 'POST', rotated)).toMatchObject({ status: 201, body: { id: registered.body.id } });
        expect((await targets()).sort()).toEqual([[alice, rotated.token], [alice, second.token]].sort());
        // The old token is free again.
        expect((await send(await signIn(bob), 'POST', phone(first.token))).status).toBe(201);
    });

    it('stores the installation ID only as a hash and never returns the token', async () => {
        const input = phone();
        const { body } = await send(await signIn(alice), 'POST', input);
        expect(Object.keys(body).sort()).toEqual(['deliveryAvailable', 'expiresAt', 'id']);
        const stored = JSON.stringify([
            (await pool.query('SELECT * FROM notification_installations')).rows,
            (await pool.query('SELECT * FROM http_idempotency_commands')).rows,
        ]);
        expect(stored).not.toContain(input.installationId);
        expect(stored.split(input.token)).toHaveLength(2);
    });

    it('moves a phone to the next account that signs in on it', async () => {
        const input = phone();
        const aliceSession = await signIn(alice);
        const before = await send(aliceSession, 'POST', input);
        // Alice never signed out. Bob signs in on the same phone.
        const after = await send(await signIn(bob), 'POST', input);
        expect(after.status).toBe(201);
        expect(after.body.id).not.toBe(before.body.id);
        expect(await targets()).toEqual([[bob, input.token]]);

        // The switch still holds when the token changed in between, and Alice's
        // late sign-out does not end Bob's registration.
        const rotated = { ...input, token: apnsToken() };
        await send(await signIn(bob), 'POST', rotated);
        await auth.logout(aliceSession);
        expect(await targets()).toEqual([[bob, rotated.token]]);
    });

    it('does not let a device token alone take over or silence a phone', async () => {
        const input = phone();
        await send(await signIn(alice), 'POST', input);
        const bobSession = await signIn(bob);
        const refused = await send(bobSession, 'POST', phone(input.token));
        expect(refused).toMatchObject({ status: 409, body: { error: { code: 'INSTALLATION_OWNERSHIP_CONFLICT' } } });
        expect(JSON.stringify(refused.body)).not.toContain(input.token);
        expect(await send(bobSession, 'DELETE', { installationId: input.installationId }))
            .toEqual({ status: 200, body: { revoked: 0 } });
        expect(await targets()).toEqual([[alice, input.token]]);

        // Alice reinstalled the app: new installation ID, same token.
        expect((await send(await signIn(alice), 'POST', phone(input.token))).status).toBe(201);
        expect(await targets()).toEqual([[alice, input.token]]);

        // An expired registration no longer holds the token.
        await pool.query("UPDATE notification_installations SET expires_at = NOW() - INTERVAL '1 second'");
        expect((await send(bobSession, 'POST', phone(input.token))).status).toBe(201);
        expect(await targets()).toEqual([[bob, input.token]]);
    });

    it('gives a contested token to only one of two accounts registering at once', async () => {
        const token = apnsToken();
        const results = await Promise.all([
            send(await signIn(alice), 'POST', phone(token)), send(await signIn(bob), 'POST', phone(token)),
        ]);
        expect(results.map(result => result.status).sort()).toEqual([201, 409]);
        expect(await rows()).toHaveLength(1);
    });

    it('ends the registration when its session signs out, and no other', async () => {
        const [first, second] = [await signIn(alice), await signIn(alice)];
        const [gone, kept] = [phone(), phone()];
        await send(first, 'POST', gone);
        await send(second, 'POST', kept);
        await auth.logout(first);
        expect(await targets()).toEqual([[alice, kept.token]]);
        expect((await send(first, 'POST', gone)).status).toBe(401);
    });

    it('ends the registration when the previous API version revokes the session', async () => {
        await send(await signIn(alice), 'POST', phone());
        await pool.query('UPDATE patchwork_browser_sessions SET revoked_at = NOW() WHERE did = $1', [alice]);
        expect(await rows()).toEqual([]);
    });

    it('keeps the registration through session expiry and still ends it on a late sign-out', async () => {
        const session = await signIn(alice);
        const input = phone();
        await send(session, 'POST', input);
        await expireSessions();
        expect(await targets()).toEqual([[alice, input.token]]);
        await endInstallationsForSession(pool, session);
        expect(await rows()).toEqual([]);
    });

    it('cannot leave a registration behind when sign-out runs during it', async () => {
        const session = await signIn(alice);
        const client = await pool.connect();
        let signedOut: Promise<void> | undefined;
        try {
            await client.query('BEGIN');
            await registerInstallation(client, alice, session, phone());
            signedOut = sessions.revoke(session);
            await vi.waitFor(async () => expect((await pool.query(
                `SELECT 1 FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'
                    AND query LIKE '%patchwork_browser_sessions%'`)).rowCount).toBe(1), { timeout: 10_000 });
            await client.query('COMMIT');
        } finally { client.release(); }
        await signedOut;
        expect(await rows()).toEqual([]);

        const late = await pool.connect();
        try {
            await expect(registerInstallation(late, alice, session, phone()))
                .rejects.toMatchObject({ statusCode: 401, code: 'SESSION_EXPIRED' });
        } finally { late.release(); }
    });

    it('replays a retry within a session but not a success from an earlier session', async () => {
        const input = phone();
        const session = await signIn(alice);
        const first = await send(session, 'POST', input, 'register-phone');
        expect(await send(session, 'POST', input, 'register-phone')).toEqual(first);
        await auth.logout(session);
        expect(await send(await signIn(alice), 'POST', input, 'register-phone'))
            .toMatchObject({ status: 409, body: { error: { code: 'IDEMPOTENCY_KEY_REUSED' } } });
    });

    it('removes one phone or all of the account’s phones', async () => {
        const session = await signIn(alice);
        const [one, two, three, other] = [phone(), phone(), phone(), phone()];
        for (const input of [one, two, three]) await send(session, 'POST', input);
        await send(await signIn(bob), 'POST', other);
        expect((await send(session, 'DELETE', { installationId: one.installationId })).body).toEqual({ revoked: 1 });
        expect((await send(session, 'DELETE', {})).body).toEqual({ revoked: 2 });
        expect(await targets()).toEqual([[bob, other.token]]);
    });

    it('drops the phone that registered longest ago above the account limit', async () => {
        const session = await signIn(alice);
        const phones = Array.from({ length: MAX_INSTALLATIONS_PER_ACCOUNT + 1 }, () => phone());
        for (const input of phones.slice(0, -1)) await send(session, 'POST', input);
        await send(session, 'POST', phones[0]); // The first phone registers again, so the second is now oldest.
        await send(session, 'POST', phones.at(-1));
        const tokens = (await rows()).map(row => row.token);
        expect(tokens).toHaveLength(MAX_INSTALLATIONS_PER_ACCOUNT);
        expect(tokens).not.toContain(phones[1]!.token);
        expect(tokens).toEqual(expect.arrayContaining([phones[0]!.token, phones.at(-1)!.token]));
    });

    it('deletes registrations that were not renewed for 30 days', async () => {
        const { body } = await send(await signIn(alice), 'POST', phone());
        const expiry = new Date(body.expiresAt as string).getTime();
        expect(Math.abs(expiry - Date.now() - 30 * 24 * hour)).toBeLessThan(hour);
        await notifications.runRetentionSweep(new Date(expiry - 1));
        expect(await rows()).toHaveLength(1);
        await notifications.runRetentionSweep(new Date(expiry));
        expect(await rows()).toEqual([]);
    });

    it('removes registrations on deactivation, including one by the previous API version', async () => {
        const kept = phone();
        await send(await signIn(alice), 'POST', phone());
        await send(await signIn(bob), 'POST', kept);
        const result = await new AccountPrivacyService(pool).deactivate(alice, randomUUID());
        expect(result).toMatchObject({ removed: { notificationInstallations: 1 } });
        expect(await targets()).toEqual([[bob, kept.token]]);
        // The previous version does not know the table, but it deletes the preferences.
        await pool.query('DELETE FROM account_preferences WHERE did = $1', [bob]);
        expect(await rows()).toEqual([]);
    });

    it('creates no delivery attempt for a registered phone', async () => {
        await send(await signIn(alice), 'POST', phone());
        await pool.query(`SELECT patchwork_enqueue_notification($1, 'offer_received', 'New offer',
            'Someone offered to help.', 'normal', '/inbox', '{}'::jsonb, 'installation-test', NOW())`, [alice]);
        expect(await notifications.runDeliverySweep()).toMatchObject({ processed: 0, delivered: 0 });
        expect((await pool.query('SELECT 1 FROM notification_delivery_attempts')).rowCount).toBe(0);
    });

    it.each([
        ['without a phone sender', false, false],
        ['with FCM set up', true, false],
        ['with APNs set up', false, true],
    ])('serves registration and a late sign-out from the assembled API %s', async (_name, fcmOn, apnsOn) => {
        for (const [name, value] of Object.entries({
            NODE_ENV: 'development', API_DATA_SOURCE: 'postgres', API_DATABASE_URL: process.env.TEST_DATABASE_URL!,
            ATPROTO_SERVICE_DID: 'did:example:patchwork-test', API_PUBLIC_ORIGIN: 'http://127.0.0.1:4000',
            ATPROTO_OAUTH_CLIENT_ID: 'http://localhost', ATPROTO_OAUTH_REDIRECT_URI: 'http://127.0.0.1:4000/oauth/callback',
            ATPROTO_SESSION_ENCRYPTION_KEY: randomBytes(32).toString('base64'),
            ...(fcmOn ? {
                NOTIFICATION_FCM_PROJECT_ID: 'fictional-project',
                NOTIFICATION_FCM_CLIENT_EMAIL: 'sender@fictional-project.iam.gserviceaccount.com',
                NOTIFICATION_FCM_PRIVATE_KEY: generateKeyPairSync('rsa', { modulusLength: 2048 })
                    .privateKey.export({ type: 'pkcs8', format: 'pem' }).toString(),
            } : {}),
            ...(apnsOn ? {
                NOTIFICATION_APNS_KEY_ID: 'FICTKEY001', NOTIFICATION_APNS_TEAM_ID: 'FICTTEAM01',
                NOTIFICATION_APNS_TOPIC: 'org.example.patchwork', NOTIFICATION_APNS_ENVIRONMENT: 'production',
                NOTIFICATION_APNS_PRIVATE_KEY: generateKeyPairSync('ec', { namedCurve: 'P-256' })
                    .privateKey.export({ type: 'pkcs8', format: 'pem' }).toString(),
            } : {}),
        })) vi.stubEnv(name, value);
        // The API refuses to start without a running indexer, which this test does not need.
        const freshness = vi.spyOn(PostgresProjectionQueryService.prototype, 'getFreshness')
            .mockResolvedValue({ latestCursor: null, projectedAt: null, lagSeconds: 0 });
        const { createApiServer } = await import('./index.js');
        const api = await createApiServer();
        const base = await listen(api);
        try {
            await pool.query(`INSERT INTO account_policy_consents (did, policy_version, asserted_18_or_older,
                    accepted_documents, accepted_at)
                VALUES ($1, $2, TRUE, '["1","2","3","4","5"]', NOW())`, [alice, CURRENT_POLICY_VERSION]);
            const headers = { authorization: `Bearer ${await signIn(alice)}`, 'content-type': 'application/json' };
            const fcm = readFileSync(new URL(
                '../../../packages/mobile-contracts/fixtures/notification-installation-fcm.json', import.meta.url), 'utf8');
            const registered = await fetch(`${base}${path}`, { method: 'POST', headers, body: fcm });
            expect(registered.status).toBe(201);
            expect(await registered.json()).toMatchObject({ deliveryAvailable: fcmOn });
            const apns = await fetch(`${base}${path}`, { method: 'POST', headers, body: JSON.stringify(phone()) });
            expect(await apns.json()).toMatchObject({ deliveryAvailable: apnsOn });
            const sandbox = await fetch(`${base}${path}`, {
                method: 'POST', headers, body: JSON.stringify({ ...phone(), environment: 'sandbox' }),
            });
            expect(await sandbox.json()).toMatchObject({ deliveryAvailable: false });
            expect(await rows()).toHaveLength(3);
            await expireSessions();
            expect((await fetch(`${base}/auth/session`, { method: 'DELETE', headers })).status).toBe(401);
            expect(await rows()).toEqual([]);
        } finally {
            await close(api);
            freshness.mockRestore();
            vi.unstubAllEnvs();
        }
    });
});
