import { randomBytes, randomUUID } from 'node:crypto';
import type { OAuthAdapter } from '@patchwork/at-client';
import { afterAll, beforeEach, describe, expect, it } from 'vitest';
import { AtAuthService } from './auth/at-auth-service.js';
import { PostgresBrowserSessionRepository } from './auth/session-repository.js';
import { CommandPool } from './db/command-pool.js';
import {
    DurableNotificationService, type DeliveryProviderResult, type PhoneMessage, type PushProvider,
} from './durable-notification-service.js';
import { registerInstallation } from './native-installations.js';

const alice = 'did:plc:phone-alice';
const bob = 'did:plc:phone-bob';
type Input = Parameters<typeof registerInstallation>[3];
const android = (): Input => ({
    platform: 'fcm', installationId: randomUUID(), token: `fictional:${randomBytes(60).toString('hex')}`,
});
const iphone = (): Input => ({
    platform: 'apns', environment: 'production', installationId: randomUUID(), token: randomBytes(32).toString('hex'),
});

class FakeSender {
    /** What reached the provider. */
    readonly sent: Array<Omit<PhoneMessage, 'currentToken'> & { token: string }> = [];
    readonly results: DeliveryProviderResult[] = [];
    /** Runs while the provider prepares, before the phone is checked. */
    before: () => Promise<unknown> = async () => undefined;
    /** Runs after the provider got the message. */
    after: () => Promise<unknown> = async () => undefined;

    async send({ currentToken, ...message }: PhoneMessage): Promise<DeliveryProviderResult> {
        await this.before();
        const token = await currentToken();
        if (!token) return { accepted: false, skipped: true, errorCode: 'target-ineligible' };
        this.sent.push({ ...message, token });
        await this.after();
        return this.results.shift() ?? { accepted: true, providerMessageId: `sent-${this.sent.length}` };
    }
}

describe('notifications on phones', () => {
    const pool = new CommandPool({ connectionString: process.env.TEST_DATABASE_URL });
    const sessions = new PostgresBrowserSessionRepository(pool);
    const auth = new AtAuthService({ revoke: async () => undefined } as unknown as OAuthAdapter, sessions);
    let fcm: FakeSender;
    let service: DurableNotificationService;

    const signIn = (did: string) => sessions.create(did, new Date(Date.now() + 3_600_000));
    const register = async (did: string, input: Input, session?: string) => {
        const token = session ?? await signIn(did);
        const client = await pool.connect();
        try { return await registerInstallation(client, did, token, input); } finally { client.release(); }
    };
    const enqueue = (did = alice, title = 'New offer', body = 'Someone offered to help.') => pool.query(
        `SELECT patchwork_enqueue_notification($1, 'offer_received', $2, $3, 'normal', '/inbox', '{}'::jsonb, $4, NOW())`,
        [did, title, body, randomUUID()]);
    const attempts = async () => (await pool.query<{
        channel: string; status: string; attempt_count: number; last_error_code: string | null; wait: number;
    }>(`SELECT channel, status, attempt_count, last_error_code,
               EXTRACT(EPOCH FROM next_attempt_at - updated_at)::float AS wait
          FROM notification_delivery_attempts ORDER BY channel, target_id`)).rows;
    const due = () => pool.query("UPDATE notification_delivery_attempts SET next_attempt_at = NOW() WHERE status = 'retry'");
    const tokens = async () => (await pool.query<{ token: string }>(
        'SELECT token FROM notification_installations')).rows.map(row => row.token).sort();

    beforeEach(async () => {
        await pool.query(`TRUNCATE notification_installations, notification_push_subscriptions, notification_intents,
            account_preferences, patchwork_browser_sessions, at_oauth_sessions CASCADE`);
        for (const did of [alice, bob]) {
            await pool.query(`INSERT INTO at_oauth_sessions (did, encrypted_payload) VALUES ($1, 'fictional')`, [did]);
            await pool.query(`INSERT INTO account_preferences (did, privacy, notifications, visibility, language,
                    location, created_at, updated_at)
                VALUES ($1, 'community', '{"inApp":true,"email":false,"push":true}', 'authenticated', 'en',
                    '{"sharing":"approximate","noPermanentAddress":false}', NOW(), NOW())`, [did]);
        }
        fcm = new FakeSender();
        service = new DurableNotificationService(pool, { phones: { fcm } });
    });
    afterAll(() => pool.end());

    it('sends a queued notification once and leaves platforms without a sender alone', async () => {
        const phone = android();
        await register(alice, phone);
        await register(alice, iphone());
        await enqueue();
        expect(await service.runDeliverySweep()).toEqual({ processed: 1, delivered: 1, failed: 0, lostLeases: 0 });
        expect(await service.runDeliverySweep()).toMatchObject({ processed: 0 });
        expect(fcm.sent).toEqual([{
            token: phone.token, deliveryId: expect.any(String), notificationId: expect.any(String), type: 'offer_received',
            title: 'New offer', body: 'Someone offered to help with your request.', ttlSeconds: 3_600,
        }]);
        expect(await attempts()).toEqual([expect.objectContaining({ channel: 'fcm', status: 'sent' })]);
        expect(await service.getChannelState(alice)).toMatchObject({ phones: [
            { platform: 'fcm', environment: null, deliveryAvailable: true },
            { platform: 'apns', environment: 'production', deliveryAvailable: false },
        ] });
        expect(JSON.stringify(await service.getChannelState(alice))).not.toContain(phone.token);
    });

    it('queues nothing without a sender', async () => {
        await register(alice, android());
        await enqueue();
        const push: PushProvider = { send: async () => { throw new Error('a phone must not be sent to'); } };
        for (const providers of [{}, { phones: {} }, { push }]) {
            const off = new DurableNotificationService(pool, providers);
            expect(await off.runDeliverySweep()).toMatchObject({ processed: 0 });
            expect(off.deliversToPhone('fcm')).toBe(false);
        }
        expect(await attempts()).toEqual([]);
    });

    it('reaches browser push and a phone separately', async () => {
        const pushed: string[] = [];
        service = new DurableNotificationService(pool, { phones: { fcm }, push: {
            send: async input => { pushed.push(input.payload); return { accepted: true }; },
        } });
        await service.registerPush(alice, {
            endpoint: 'https://push.example.test/fictional', p256dh: 'p'.repeat(40), auth: 'a'.repeat(24),
        });
        await register(alice, android());
        await enqueue();
        expect(await service.runDeliverySweep()).toMatchObject({ processed: 2, delivered: 2 });
        expect([pushed.length, fcm.sent.length]).toEqual([1, 1]);
    });

    it('retries one phone without repeating the other', async () => {
        await register(alice, android());
        await register(alice, android());
        await enqueue();
        fcm.results.push({ accepted: false, retryable: true, errorCode: 'fcm-timeout', retryAfterSeconds: 7_200 });
        expect(await service.runDeliverySweep()).toMatchObject({ processed: 2, delivered: 1, failed: 1 });
        const failed = (await attempts()).find(row => row.status === 'retry')!;
        expect(failed.wait).toBeCloseTo(7_200, 0);
        await due();
        expect(await service.runDeliverySweep()).toMatchObject({ processed: 1, delivered: 1 });
        expect(fcm.sent.map(message => message.token)).toHaveLength(3);
        expect(fcm.sent[2]!.token).toBe(fcm.sent[0]!.token);
        // The same ID again, so the phone replaces the first copy.
        expect(new Set(fcm.sent.map(message => message.notificationId)).size).toBe(1);
        expect(fcm.sent[2]!.deliveryId).toBe(fcm.sent[0]!.deliveryId);
        expect(fcm.sent[1]!.deliveryId).not.toBe(fcm.sent[0]!.deliveryId);
    });

    it('gives up after five attempts and keeps the phone', async () => {
        const phone = android();
        await register(alice, phone);
        await enqueue();
        for (let attempt = 1; attempt <= 6; attempt++) {
            fcm.results.push({ accepted: false, retryable: true, errorCode: 'fcm-http-500' });
            await service.runDeliverySweep();
            await due();
        }
        expect(fcm.sent).toHaveLength(5);
        expect(await attempts()).toEqual([expect.objectContaining({ status: 'dead-letter', attempt_count: 5 })]);
        expect(await tokens()).toEqual([phone.token]);
    });

    it('pauses a channel whose credentials are refused, keeps every phone and tells the operator', async () => {
        const phones = [android(), android()];
        for (const phone of phones) await register(alice, phone);
        await enqueue();
        fcm.results.push({ accepted: false, retryable: true, pauseSeconds: 60, errorCode: 'fcm-setup-credentials' });
        expect(await service.runDeliverySweep()).toMatchObject({ processed: 1, failed: 1 });
        expect((await attempts()).map(row => row.status).sort()).toEqual(['pending', 'retry']);
        expect(await service.getOperatorMetrics()).toMatchObject({ setupFailures: 1 });
        expect(await tokens()).toEqual(phones.map(phone => phone.token).sort());
    });

    const changes: Array<[string, (session: string, phone: Input) => Promise<unknown>]> = [
        ['another account signs in on the phone', (_session, phone) => register(bob, phone)],
        ['the member signs out', session => auth.logout(session)],
        ['the registration expires', () => pool.query("UPDATE notification_installations SET expires_at = NOW() - INTERVAL '1 second'")],
        ['the member turns push off', () => pool.query(`UPDATE account_preferences SET notifications = notifications || '{"push":false}'`)],
        ['the phone gets a new token', (session, phone) => register(alice, { ...phone, token: android().token } as Input, session)],
    ];
    it.each(changes)('sends nothing when %s after queueing', async (_name, change) => {
        const [session, phone] = [await signIn(alice), android()];
        await register(alice, phone, session);
        await enqueue();
        await service.materializeChannels();
        await change(session, phone);
        expect(await service.runDeliverySweep()).toMatchObject({ delivered: 0, failed: 0 });
        expect(fcm.sent).toEqual([]);
        expect(await attempts()).toEqual([expect.objectContaining({ status: 'skipped', last_error_code: 'target-ineligible' })]);
    });
    it.each(changes)('sends nothing when %s during the send', async (_name, change) => {
        const [session, phone] = [await signIn(alice), android()];
        await register(alice, phone, session);
        await enqueue();
        fcm.before = () => change(session, phone);
        expect(await service.runDeliverySweep()).toEqual({ processed: 1, delivered: 0, failed: 0, lostLeases: 0 });
        expect(fcm.sent).toEqual([]);
        expect(await attempts()).toEqual([expect.objectContaining({ status: 'skipped', last_error_code: 'target-ineligible' })]);
    });

    it('still sends after the app registered the same phone again', async () => {
        const [session, phone] = [await signIn(alice), android()];
        await register(alice, phone, session);
        await enqueue();
        await service.materializeChannels();
        await register(alice, phone, session);
        expect(await service.runDeliverySweep()).toMatchObject({ delivered: 1 });
    });

    it('removes only the phone whose token is gone', async () => {
        const [gone, kept] = [android(), android()];
        await register(alice, gone);
        await enqueue();
        fcm.results.push({ accepted: false, invalidTarget: true, errorCode: 'fcm-unregistered' });
        await register(bob, kept);
        await service.runDeliverySweep();
        expect(await tokens()).toEqual([kept.token]);
        expect(await attempts()).toEqual([expect.objectContaining({ status: 'skipped', last_error_code: 'fcm-unregistered' })]);
    });

    it('keeps a phone that got a new token while the old one was refused', async () => {
        const [session, phone, fresh] = [await signIn(alice), android(), android().token];
        await register(alice, phone, session);
        await enqueue();
        fcm.results.push({ accepted: false, invalidTarget: true, errorCode: 'fcm-unregistered' });
        fcm.after = () => register(alice, { ...phone, token: fresh } as Input, session);
        await service.runDeliverySweep();
        expect(await tokens()).toEqual([fresh]);
    });

    it('keeps a phone that registered again after the time in an APNs answer', async () => {
        const apns = new FakeSender();
        service = new DurableNotificationService(pool, { phones: { 'apns-production': apns } });
        const [session, phone] = [await signIn(alice), iphone()];
        await register(alice, phone, session);
        const { updated_at: registeredAt } = (await pool.query<{ updated_at: Date }>(
            'SELECT updated_at FROM notification_installations')).rows[0]!;
        const refuse = async (invalidSince: Date) => {
            await enqueue();
            apns.results.push({ accepted: false, invalidTarget: true, errorCode: 'apns-unregistered', invalidSince });
            await service.runDeliverySweep();
        };
        await refuse(new Date(registeredAt.getTime() - 1));
        expect(await tokens()).toEqual([phone.token]);
        await refuse(new Date(registeredAt.getTime() + 1));
        expect(await tokens()).toEqual([]);
        expect(apns.sent).toHaveLength(2);
    });

    it('sends to iPhones of its own APNs environment only', async () => {
        const [apns, sandbox, production] = [new FakeSender(), { ...iphone(), environment: 'sandbox' } as Input, iphone()];
        service = new DurableNotificationService(pool, { phones: { 'apns-sandbox': apns } });
        for (const phone of [sandbox, production, android()]) await register(alice, phone);
        await enqueue();
        expect(await service.runDeliverySweep()).toMatchObject({ processed: 1, delivered: 1 });
        expect(apns.sent.map(message => message.token)).toEqual([sandbox.token]);
        expect(service.deliversToPhone('apns', 'sandbox')).toBe(true);
        expect(service.deliversToPhone('apns', 'production')).toBe(false);
        expect(service.deliversToPhone('fcm')).toBe(false);
    });

    it('skips what is queued when the sender is turned off, and keeps the phone', async () => {
        const phone = android();
        await register(alice, phone);
        await enqueue();
        await service.materializeChannels();
        const off = new DurableNotificationService(pool);
        expect(await off.runDeliverySweep()).toMatchObject({ processed: 1, failed: 0 });
        expect(await attempts()).toEqual([expect.objectContaining({ status: 'skipped', last_error_code: 'sender-off' })]);
        expect(await tokens()).toEqual([phone.token]);
    });

    it('sends no text that the database holds', async () => {
        await register(alice, android());
        await enqueue(alice, 'canary title', 'canary body');
        await pool.query(`UPDATE notification_intents SET action_url = '/inbox?item=canary-url',
            metadata = '{"note":"canary-metadata"}'::jsonb`);
        await pool.query(`UPDATE account_preferences SET language = 'es'`);
        await pool.query(`INSERT INTO notification_email_endpoints
                (owner_did, email_address, verification_token_hash, verified_at, created_at, updated_at)
            VALUES ($1, 'canary@example.test', 'canary-hash', NOW(), NOW(), NOW())`, [alice]);
        await pool.query(`INSERT INTO notification_push_subscriptions
                (owner_did, endpoint, p256dh, auth_secret, user_agent_hash, created_at, updated_at)
            VALUES ($1, 'https://canary.example.test/', $2, 'canary-secret', 'canary-agent', NOW(), NOW())`,
            [alice, 'canary'.repeat(5)]);
        await pool.query(`UPDATE notification_installations SET installation_id_hash = $1, session_id_hash = $1`,
            ['c'.repeat(64)]);
        await service.runDeliverySweep();
        expect(fcm.sent).toHaveLength(1);
        const { token: _token, ...message } = fcm.sent[0]!;
        expect(JSON.stringify(message)).not.toMatch(/canary|cccc|phone-alice|inbox/u);
        expect(Object.keys(message).sort()).toEqual(['body', 'deliveryId', 'notificationId', 'title', 'ttlSeconds', 'type']);
        expect(message.body).not.toBe('');
    });
});
