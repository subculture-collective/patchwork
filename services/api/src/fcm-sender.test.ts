import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import { createVerify, generateKeyPairSync } from 'node:crypto';
import { inspect } from 'node:util';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FcmSender } from './fcm-sender.js';

const { privateKey, publicKey } = generateKeyPairSync('rsa', {
    modulusLength: 2048,
    privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
    publicKeyEncoding: { type: 'spki', format: 'pem' },
});
const credentials = {
    projectId: 'fictional-project',
    clientEmail: 'sender@fictional-project.iam.gserviceaccount.com',
    privateKey,
};
const phoneToken = 'fictional-phone-token';
const message = {
    currentToken: async () => phoneToken as string | undefined,
    deliveryId: '7d1f3c52-0000-4000-8000-000000000002',
    notificationId: '7d1f3c52-0000-4000-8000-000000000001',
    type: 'offer_received' as const,
    title: 'New offer',
    body: 'Someone offered to help with your request.',
    ttlSeconds: 3_600,
};
interface Answer { status?: number; body?: unknown; headers?: Record<string, string>; hang?: boolean; drop?: boolean }
const fcmError = (status: number, errorCode?: string): Answer => ({ status, body: { error: {
    code: status, message: `Provider text that repeats ${phoneToken}`,
    details: errorCode ? [{ '@type': 'type.googleapis.com/google.firebase.fcm.v1.FcmError', errorCode }] : [],
} } });

describe('FCM sender', () => {
    let oauth: Answer[];
    let sends: Answer[];
    let requests: Array<{ url: string; headers: IncomingMessage['headers']; body: string }>;
    let origin: string;
    let issued: number;
    const answer = (response: ServerResponse, { status = 200, body = {}, headers = {}, hang, drop }: Answer) => {
        if (hang) return;
        if (drop) { response.destroy(); return; }
        response.writeHead(status, { 'content-type': 'application/json', ...headers }).end(JSON.stringify(body));
    };
    const server = () => createServer((request, response) => {
        let body = '';
        request.on('data', chunk => { body += String(chunk); });
        request.on('end', () => {
            requests.push({ url: request.url!, headers: request.headers, body });
            answer(response, request.url === '/token'
                ? oauth.shift() ?? { body: { access_token: `access-${++issued}`, expires_in: 3_600 } }
                : sends.shift() ?? { body: { name: 'projects/fictional-project/messages/1' } });
        });
    });
    let fake: ReturnType<typeof server>;
    const sent = () => requests.filter(request => request.url !== '/token');
    const tokenRequests = () => requests.filter(request => request.url === '/token');

    beforeEach(async () => {
        oauth = []; sends = []; requests = []; issued = 0;
        fake = server();
        await new Promise<void>(resolve => fake.listen(0, '127.0.0.1', resolve));
        origin = `http://127.0.0.1:${(fake.address() as { port: number }).port}`;
    });
    afterEach(async () => {
        vi.restoreAllMocks();
        vi.useRealTimers();
        vi.unstubAllEnvs();
        fake.closeAllConnections();
        await new Promise(resolve => fake.close(resolve));
    });

    it('signs for an access token, reuses it, and sends only the ID, type and general text', async () => {
        const sender = new FcmSender(credentials, origin);
        expect(await sender.send(message)).toEqual({
            accepted: true, providerMessageId: 'projects/fictional-project/messages/1',
        });
        await sender.send(message);
        expect(tokenRequests()).toHaveLength(1);
        const form = new URLSearchParams(tokenRequests()[0]!.body);
        expect(form.get('grant_type')).toBe('urn:ietf:params:oauth:grant-type:jwt-bearer');
        const [header, claims, signature] = form.get('assertion')!.split('.') as [string, string, string];
        const read = (part: string) => JSON.parse(Buffer.from(part, 'base64url').toString()) as Record<string, unknown>;
        expect(read(header)).toEqual({ alg: 'RS256', typ: 'JWT' });
        const iat = read(claims)['iat'] as number;
        expect(read(claims)).toEqual({
            iss: credentials.clientEmail, scope: 'https://www.googleapis.com/auth/firebase.messaging',
            aud: 'https://oauth2.googleapis.com/token', iat, exp: iat + 3_600,
        });
        expect(createVerify('sha256').update(`${header}.${claims}`).verify(publicKey, signature, 'base64url')).toBe(true);

        expect(sent()[0]!.url).toBe('/v1/projects/fictional-project/messages:send');
        expect(sent()[0]!.headers.authorization).toBe('Bearer access-1');
        expect(JSON.parse(sent()[0]!.body)).toEqual({ message: {
            token: phoneToken,
            notification: { title: message.title, body: message.body },
            data: { notificationId: message.notificationId, type: message.type },
            android: { priority: 'HIGH', ttl: '3600s', notification: { tag: message.notificationId } },
        } });
        // A repeat carries the same tag, so it replaces the first notification.
        expect(sent()[1]!.body).toBe(sent()[0]!.body);
    });

    it('reads the phone token after the access token and sends nothing without one', async () => {
        const sender = new FcmSender(credentials, origin);
        const order: number[] = [];
        expect(await sender.send({ ...message, currentToken: async () => {
            order.push(tokenRequests().length);
            return undefined;
        } })).toEqual({ accepted: false, skipped: true, errorCode: 'target-ineligible' });
        expect(order).toEqual([1]);
        expect(sent()).toEqual([]);
    });

    it('renews an access token before it expires', async () => {
        vi.useFakeTimers({ toFake: ['Date'] });
        const sender = new FcmSender(credentials, origin);
        await sender.send(message);
        vi.setSystemTime(Date.now() + 56 * 60_000);
        await sender.send(message);
        expect(sent().map(request => request.headers.authorization)).toEqual(['Bearer access-1', 'Bearer access-2']);
    });

    it('renews refused credentials once and checks the phone again, then waits', async () => {
        const sender = new FcmSender(credentials, origin);
        const currentToken = vi.fn(message.currentToken);
        sends = [fcmError(401)];
        expect(await sender.send({ ...message, currentToken })).toMatchObject({ accepted: true });
        expect(currentToken).toHaveBeenCalledTimes(2);
        expect(tokenRequests()).toHaveLength(2);

        sends = [fcmError(401), fcmError(401)];
        expect(await sender.send(message)).toEqual({
            accepted: false, retryable: true, pauseSeconds: 60, errorCode: 'fcm-setup-credentials',
        });
        expect(sent()).toHaveLength(4);
    });

    it.each([
        ['a refused key', { status: 400, body: { error: 'invalid_grant', error_description: 'secret text' } },
            { retryable: true, pauseSeconds: 60, errorCode: 'fcm-setup-credentials' }],
        ['an answer without a token', { body: {} },
            { retryable: true, pauseSeconds: 60, errorCode: 'fcm-setup-credentials' }],
        ['an outage', { status: 503, headers: { 'retry-after': '90' } },
            { retryable: true, pauseSeconds: 90, retryAfterSeconds: 90, errorCode: 'fcm-oauth-http-503' }],
        ['a dropped connection', { drop: true }, { retryable: true, errorCode: 'fcm-oauth-network' }],
    ] satisfies Array<[string, Answer, object]>)('keeps the phone when the token endpoint gives %s', async (_name, answered, expected) => {
        oauth = [answered];
        expect(await new FcmSender(credentials, origin).send(message)).toEqual({ accepted: false, ...expected });
        expect(sent()).toEqual([]);
    });

    it('removes a phone only for UNREGISTERED', async () => {
        const sender = new FcmSender(credentials, origin);
        const results: Array<[Answer, object]> = [
            [fcmError(404, 'UNREGISTERED'), { invalidTarget: true, errorCode: 'fcm-unregistered' }],
            [fcmError(404), { retryable: false, errorCode: 'fcm-setup-not-found' }],
            [fcmError(400, 'INVALID_ARGUMENT'), { retryable: false, errorCode: 'fcm-http-400' }],
            [fcmError(403, 'SENDER_ID_MISMATCH'), { retryable: false, errorCode: 'fcm-setup-sender-mismatch' }],
            [fcmError(403), { retryable: false, errorCode: 'fcm-setup-permission' }],
        ];
        for (const [answered, expected] of results) {
            sends = [answered];
            const result = await sender.send(message);
            expect(result).toEqual({ accepted: false, ...expected });
            expect(JSON.stringify(result)).not.toContain(phoneToken);
        }
    });

    it('retries what Google calls temporary and respects Retry-After', async () => {
        const sender = new FcmSender(credentials, origin);
        const send = (answered: Answer) => { sends = [answered]; return sender.send(message); };
        expect(await send(fcmError(429, 'QUOTA_EXCEEDED'))).toMatchObject({
            retryable: true, retryAfterSeconds: 60, errorCode: 'fcm-http-429',
        });
        expect(await send({ ...fcmError(503, 'UNAVAILABLE'), headers: { 'retry-after': '120' } })).toMatchObject({
            retryable: true, retryAfterSeconds: 120, pauseSeconds: 120,
        });
        const dated = await send({ ...fcmError(503), headers: { 'retry-after': new Date(Date.now() + 300_000).toUTCString() } });
        expect(dated.retryAfterSeconds).toBeGreaterThan(290);
        expect(dated.retryAfterSeconds).toBeLessThanOrEqual(300);
        expect(await send(fcmError(500, 'INTERNAL'))).toEqual({
            accepted: false, retryable: true, errorCode: 'fcm-http-500',
            retryAfterSeconds: undefined, pauseSeconds: undefined,
        });
    });

    it('retries after a lost answer and a timeout', async () => {
        const sender = new FcmSender(credentials, origin);
        sends = [{ drop: true }];
        expect(await sender.send(message)).toEqual({ accepted: false, retryable: true, errorCode: 'fcm-network' });
        sends = [{ hang: true }];
        const timeout = AbortSignal.timeout.bind(AbortSignal);
        vi.spyOn(AbortSignal, 'timeout').mockImplementation(() => timeout(50));
        expect(await sender.send(message)).toEqual({ accepted: false, retryable: true, errorCode: 'fcm-timeout' });
    });

    it('does not follow a redirect with a phone token', async () => {
        sends = [{ status: 307, headers: { location: `${origin}/elsewhere` } }];
        expect(await new FcmSender(credentials, origin).send(message))
            .toEqual({ accepted: false, retryable: true, errorCode: 'fcm-network' });
        expect(sent()).toHaveLength(1);
    });

    it('uses fixed Google hosts, and production refuses a test endpoint', async () => {
        const fetched = vi.spyOn(globalThis, 'fetch').mockImplementation(async url => new Response(JSON.stringify(
            String(url).includes('oauth2') ? { access_token: 'access', expires_in: 3_600 } : { name: 'sent' })));
        await new FcmSender(credentials).send(message);
        expect(fetched.mock.calls.map(([url]) => url)).toEqual([
            'https://oauth2.googleapis.com/token',
            'https://fcm.googleapis.com/v1/projects/fictional-project/messages:send',
        ]);
        vi.stubEnv('NODE_ENV', 'production');
        expect(() => new FcmSender(credentials, origin)).toThrow('not allowed in production');
    });

    it('never shows the key, the access token or the service account', async () => {
        const sender = new FcmSender(credentials, origin);
        await sender.send(message);
        const shown = inspect(sender, { depth: null, showHidden: true }) + JSON.stringify(sender);
        for (const secret of [privateKey.split('\n')[1]!, 'access-1', credentials.clientEmail]) {
            expect(shown).not.toContain(secret);
        }
        const bad = `-----BEGIN PRIVATE KEY-----\nZmljdGlvbmFsLWNhbmFyeQ==\n-----END PRIVATE KEY-----`;
        let error: unknown;
        try { new FcmSender({ ...credentials, privateKey: bad }); } catch (caught) { error = caught; }
        expect(inspect(error)).toContain('NOTIFICATION_FCM_PRIVATE_KEY');
        expect(inspect(error)).not.toContain('ZmljdGlvbmFs');
    });
});
