import { spawnSync } from 'node:child_process';
import { createVerify, generateKeyPairSync } from 'node:crypto';
import { connect, constants, createServer, type Http2Server, type IncomingHttpHeaders, type ServerHttp2Session, type ServerHttp2Stream } from 'node:http2';
import { inspect } from 'node:util';
import { fileURLToPath } from 'node:url';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApnsSender } from './apns-sender.js';

vi.mock('node:http2', async importOriginal => {
    const actual = await importOriginal<typeof import('node:http2')>();
    return { ...actual, connect: vi.fn(actual.connect) };
});

const { privateKey, publicKey } = generateKeyPairSync('ec', {
    namedCurve: 'P-256',
    privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
    publicKeyEncoding: { type: 'spki', format: 'pem' },
});
const settings = {
    keyId: 'FICTKEY001', teamId: 'FICTTEAM01', privateKey, topic: 'org.example.patchwork', environment: 'sandbox' as const,
};
const phoneToken = 'ab'.repeat(32);
const message = {
    currentToken: async () => phoneToken as string | undefined,
    deliveryId: '7d1f3c52-0000-4000-8000-000000000002',
    notificationId: '7d1f3c52-0000-4000-8000-000000000001',
    type: 'offer_received' as const,
    title: 'New offer',
    body: 'Someone offered to help with your request.',
    ttlSeconds: 3_600,
};
type Answer = (stream: ServerHttp2Stream, session: ServerHttp2Session) => void;
const reply = (status: number, body?: object): Answer => stream => {
    stream.respond({ ':status': status, 'apns-id': message.deliveryId });
    stream.end(body ? JSON.stringify(body) : undefined);
};
const refuse = (status: number, reason: string, more: object = {}): Answer => reply(status, { reason, ...more });

describe('APNs sender', () => {
    let fake: Http2Server;
    let origin: string;
    let answers: Answer[];
    let requests: Array<{ headers: IncomingHttpHeaders; body: string }>;
    let sessions: Set<ServerHttp2Session>;
    let connections: number;
    let sender: ApnsSender;
    const providerTokens = () => requests.map(request => request.headers.authorization);

    beforeEach(async () => {
        answers = []; requests = []; sessions = new Set(); connections = 0;
        fake = createServer();
        fake.on('session', session => {
            connections++;
            sessions.add(session);
            session.on('error', () => undefined);
            session.on('close', () => sessions.delete(session));
        });
        fake.on('stream', (stream, headers) => {
            let body = '';
            stream.on('error', () => undefined);
            stream.on('data', chunk => { body += String(chunk); });
            stream.on('end', () => {
                requests.push({ headers, body });
                (answers.shift() ?? reply(200))(stream, stream.session as ServerHttp2Session);
            });
        });
        await new Promise<void>(resolve => fake.listen(0, '127.0.0.1', resolve));
        origin = `http://127.0.0.1:${(fake.address() as { port: number }).port}`;
        sender = new ApnsSender(settings, origin);
    });
    afterEach(async () => {
        vi.useRealTimers();
        vi.unstubAllEnvs();
        sender.close();
        for (const session of sessions) session.destroy();
        if (fake.listening) await new Promise(resolve => fake.close(resolve));
    });

    it('sends only the ID, type and general text, over one connection with one provider token', async () => {
        expect(await sender.send(message)).toEqual({ accepted: true, providerMessageId: message.deliveryId });
        await sender.send(message);
        expect(connections).toBe(1);
        const { headers, body } = requests[0]!;
        expect(headers).toMatchObject({
            ':method': 'POST', ':path': `/3/device/${phoneToken}`,
            'apns-topic': settings.topic, 'apns-push-type': 'alert', 'apns-priority': '10',
            'apns-id': message.deliveryId, 'apns-collapse-id': message.notificationId,
        });
        expect(Math.abs(Number(headers['apns-expiration']) - Date.now() / 1_000 - 3_600)).toBeLessThan(5);
        expect(JSON.parse(body)).toEqual({
            aps: { alert: { title: message.title, body: message.body } },
            notificationId: message.notificationId, type: message.type,
        });
        // A repeat carries the same IDs, so it replaces the first notification.
        expect(requests[1]!.headers['apns-collapse-id']).toBe(headers['apns-collapse-id']);
        expect(requests[1]!.headers['apns-id']).toBe(headers['apns-id']);

        const [header, claims, signature] = headers.authorization!.replace('bearer ', '').split('.') as [string, string, string];
        const read = (part: string) => JSON.parse(Buffer.from(part, 'base64url').toString()) as unknown;
        expect(read(header)).toEqual({ alg: 'ES256', kid: settings.keyId });
        expect(read(claims)).toEqual({ iss: settings.teamId, iat: expect.any(Number) });
        expect(createVerify('sha256').update(`${header}.${claims}`)
            .verify({ key: publicKey, dsaEncoding: 'ieee-p1363' }, signature, 'base64url')).toBe(true);
        expect(new Set(providerTokens()).size).toBe(1);
    });

    it('reads the phone token after connecting and sends nothing without one', async () => {
        const seen: number[] = [];
        expect(await sender.send({ ...message, currentToken: async () => {
            seen.push(connections);
            return undefined;
        } })).toEqual({ accepted: false, skipped: true, errorCode: 'target-ineligible' });
        expect(seen).toEqual([1]);
        expect(requests).toEqual([]);
    });

    it('renews the provider token before an hour passes', async () => {
        vi.useFakeTimers({ toFake: ['Date'] });
        await sender.send(message);
        vi.setSystemTime(Date.now() + 49 * 60_000);
        await sender.send(message);
        vi.setSystemTime(Date.now() + 2 * 60_000);
        await sender.send(message);
        const [first, second, third] = providerTokens();
        expect(second).toBe(first);
        expect(third).not.toBe(first);
    });

    it('renews an expired provider token once, but not more often than Apple allows', async () => {
        const refused = {
            accepted: false, retryable: true, pauseSeconds: 60, errorCode: 'apns-setup-credentials',
        };
        vi.useFakeTimers({ toFake: ['Date'] });
        await sender.send(message);
        vi.setSystemTime(Date.now() + 25 * 60_000);
        const currentToken = vi.fn(message.currentToken);
        answers = [refuse(403, 'ExpiredProviderToken')];
        expect(await sender.send({ ...message, currentToken })).toMatchObject({ accepted: true });
        expect(currentToken).toHaveBeenCalledTimes(2);
        expect(providerTokens()[2]).not.toBe(providerTokens()[1]);

        answers = [refuse(403, 'ExpiredProviderToken')];
        expect(await sender.send(message)).toEqual(refused);
        expect(requests).toHaveLength(4);
        answers = [refuse(403, 'InvalidProviderToken')];
        expect(await sender.send(message)).toEqual(refused);
        // Each refusal ends the connection.
        expect(connections).toBe(2);
        await sender.send(message);
        expect(connections).toBe(3);
    });

    it('removes a phone only for 410, with the time that Apple gives', async () => {
        const timestamp = 1_700_000_000_123;
        const results: Array<[Answer, object]> = [
            [refuse(410, 'Unregistered', { timestamp }),
                { invalidTarget: true, invalidSince: new Date(timestamp), errorCode: 'apns-unregistered' }],
            [refuse(410, 'ExpiredToken', { timestamp }),
                { invalidTarget: true, invalidSince: new Date(timestamp), errorCode: 'apns-unregistered' }],
            [refuse(400, 'BadDeviceToken'), { retryable: false, errorCode: 'apns-setup-bad-device-token' }],
            [refuse(400, 'DeviceTokenNotForTopic'), { retryable: false, errorCode: 'apns-setup-topic' }],
            [refuse(400, 'TopicDisallowed'), { retryable: false, errorCode: 'apns-setup-topic' }],
            [refuse(403, 'BadEnvironmentKeyIdInToken'), { retryable: false, errorCode: 'apns-setup-forbidden' }],
            [refuse(400, `text with ${phoneToken}`), { retryable: false, errorCode: 'apns-http-400' }],
            [refuse(413, 'PayloadTooLarge'), { retryable: false, errorCode: 'apns-http-413' }],
        ];
        for (const [answered, expected] of results) {
            answers = [answered];
            expect(await sender.send(message)).toEqual({ accepted: false, ...expected });
        }
        expect(connections).toBe(1);
    });

    it('retries what Apple calls temporary', async () => {
        const results: Array<[Answer, object]> = [
            [refuse(429, 'TooManyRequests'), { retryAfterSeconds: 60, errorCode: 'apns-http-429' }],
            [refuse(429, 'TooManyProviderTokenUpdates'), { pauseSeconds: 1_200, errorCode: 'apns-setup-token-updates' }],
            [refuse(500, 'InternalServerError'), { retryAfterSeconds: 900, errorCode: 'apns-http-500' }],
            [refuse(503, 'ServiceUnavailable'), { retryAfterSeconds: 900, errorCode: 'apns-http-503' }],
        ];
        for (const [answered, expected] of results) {
            answers = [answered];
            expect(await sender.send(message)).toEqual({ accepted: false, retryable: true, ...expected });
        }
    });

    it.each<[string, Answer]>([
        ['a connection that closes without an answer', (_stream, session) => session.destroy()],
        ['a stream error', stream => stream.close(constants.NGHTTP2_INTERNAL_ERROR)],
        ['a GOAWAY that drops the request', (_stream, session) => {
            session.goaway(constants.NGHTTP2_INTERNAL_ERROR, 0, Buffer.from('{"reason":"Shutdown"}'));
        }],
    ])('retries after %s and then works again', async (_name, answered) => {
        answers = [answered];
        expect(await sender.send(message)).toEqual({ accepted: false, retryable: true, errorCode: 'apns-network' });
        expect(await sender.send(message)).toMatchObject({ accepted: true });
    });

    it('takes the answer that comes with a GOAWAY and opens a new connection for the next message', async () => {
        answers = [(stream, session) => {
            session.goaway(constants.NGHTTP2_NO_ERROR, stream.id);
            reply(200)(stream, session);
        }];
        expect(await sender.send(message)).toMatchObject({ accepted: true });
        expect(await sender.send(message)).toMatchObject({ accepted: true });
        expect(connections).toBe(2);
    });

    it('opens a new connection after an idle one closed', async () => {
        await sender.send(message);
        for (const session of sessions) session.destroy();
        await vi.waitFor(() => expect(sessions.size).toBe(0));
        await new Promise(resolve => setTimeout(resolve, 20));
        expect(await sender.send(message)).toMatchObject({ accepted: true });
        expect(connections).toBe(2);
    });

    it('stops waiting for an answer and drops the silent connection', async () => {
        vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
        answers = [() => undefined];
        const result = sender.send(message);
        while (requests.length === 0) await new Promise(resolve => setImmediate(resolve));
        vi.advanceTimersByTime(10_000);
        expect(await result).toEqual({ accepted: false, retryable: true, errorCode: 'apns-timeout' });
        expect(await sender.send(message)).toMatchObject({ accepted: true });
        expect(connections).toBe(2);
    });

    it('reports a server that cannot be reached as temporary', async () => {
        await new Promise(resolve => fake.close(resolve));
        expect(await sender.send(message)).toEqual({ accepted: false, retryable: true, errorCode: 'apns-network' });
    });

    it('finishes the request in progress when the API stops, then closes the connection', async () => {
        let answer: (() => void) | undefined;
        answers = [(stream, session) => { answer = () => reply(200)(stream, session); }];
        const result = sender.send(message);
        await vi.waitFor(() => expect(answer).toBeDefined());
        sender.close();
        answer!();
        expect(await result).toMatchObject({ accepted: true });
        await vi.waitFor(() => expect(sessions.size).toBe(0));
        // A message that started before the stop does not leave a connection behind.
        expect(await sender.send(message)).toMatchObject({ accepted: true });
        await vi.waitFor(() => expect(sessions.size).toBe(0));
    });

    it('does not keep a process running with an idle connection', () => {
        // The child runs its own server, sends once, and never closes the sender.
        const script = `
            import { createServer } from 'node:http2';
            import { ApnsSender } from ${JSON.stringify(new URL('./apns-sender.ts', import.meta.url).href)};
            const server = createServer();
            server.on('session', session => session.socket.unref());
            server.on('stream', stream => { stream.respond({ ':status': 200 }); stream.end(); });
            server.listen(0, '127.0.0.1', async () => {
                const sender = new ApnsSender(${JSON.stringify(settings)}, 'http://127.0.0.1:' + server.address().port);
                const result = await sender.send({ ...${JSON.stringify(message)}, currentToken: async () => 'ab' });
                console.log(result.accepted);
                server.unref();
            });`;
        const child = spawnSync(process.execPath, ['--import', 'tsx', '--input-type=module', '-e', script], {
            cwd: fileURLToPath(new URL('../../..', import.meta.url)), encoding: 'utf8', timeout: 20_000,
        });
        expect(child.stderr).toBe('');
        expect(child.stdout.trim()).toBe('true');
        expect(child.status).toBe(0);
    }, 30_000);

    it('uses the fixed Apple host of its environment', async () => {
        for (const [environment, host] of [
            ['sandbox', 'https://api.sandbox.push.apple.com'], ['production', 'https://api.push.apple.com'],
        ] as const) {
            // Refused before anything leaves this machine.
            vi.mocked(connect).mockImplementationOnce(() => { throw new Error('not in a test'); });
            expect(await new ApnsSender({ ...settings, environment }).send(message)).toMatchObject({ errorCode: 'apns-network' });
            expect(vi.mocked(connect)).toHaveBeenLastCalledWith(host);
        }
    });

    it('refuses a test endpoint in production', () => {
        vi.stubEnv('NODE_ENV', 'production');
        expect(() => new ApnsSender(settings, origin)).toThrow('not allowed in production');
        expect(() => new ApnsSender(settings)).not.toThrow();
    });

    it('never shows the key or the provider token', async () => {
        await sender.send(message);
        const shown = inspect(sender, { depth: null, showHidden: true }) + JSON.stringify(sender);
        for (const secret of [privateKey.split('\n')[1]!, providerTokens()[0]!.slice(7), settings.keyId, settings.teamId]) {
            expect(shown).not.toContain(secret);
        }
        const rsa = generateKeyPairSync('rsa', { modulusLength: 2048 }).privateKey.export({ type: 'pkcs8', format: 'pem' }).toString();
        const broken = '-----BEGIN PRIVATE KEY-----\nZmljdGlvbmFsLWNhbmFyeQ==\n-----END PRIVATE KEY-----';
        for (const bad of [rsa, broken]) {
            let error: unknown;
            try { new ApnsSender({ ...settings, privateKey: bad }); } catch (caught) { error = caught; }
            expect(inspect(error)).toContain('NOTIFICATION_APNS_PRIVATE_KEY');
            expect(inspect(error)).not.toContain(bad.split('\n')[1]);
        }
    });
});
