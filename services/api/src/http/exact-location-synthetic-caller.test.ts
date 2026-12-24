import { createHmac } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage } from 'node:http';
import type { AddressInfo } from 'node:net';
import type { Pool } from 'pg';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    ExactLocationSignalService,
    type LocationRelay,
} from '../exact-location-signal-service.js';
import { authenticateRequest } from './authenticated-request.js';
import { createExactLocationSignalHandler } from './exact-location-signal-handler.js';

/**
 * Plays both participants over HTTP against the real handler and service. Only the
 * database and the sign-in are stand-ins. It opens no WebRTC connection: a real relay
 * between two networks is still to be tested (#290, docs/operations/location-relay.md).
 */
const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url,
), 'utf8'));
const withRelay = fixture('location-session-relay');
const withoutRelay = fixture('location-session-direct');
const relayUnavailable = fixture('location-refusals').relayUnavailable;

const connectionId: string = withRelay.connectionId;
const start = new Date(withRelay.serverTime);
const relay: LocationRelay = {
    urls: withRelay.session.iceServers[0].urls,
    secret: 'fictional-relay-secret-for-tests-only',
};
const accounts: Record<string, string> = {
    requester: 'did:plc:location-requester',
    helper: 'did:plc:location-helper',
    outsider: 'did:plc:location-outsider',
};
const app = (name: string) => ({ authorization: `Bearer ${name}` });
const website = (name: string) => ({ cookie: `patchwork_session=${name}` });

let status = 'active';
let blocked = false;
const query = vi.fn(async (sql: string, params: unknown[]) => {
    if (!sql.includes('FROM coordination_connections')) return { rows: [], rowCount: blocked ? 1 : 0 };
    return { rows: params[0] !== connectionId ? [] : [{
        connection_id: connectionId, request_uri: 'at://fictional/request', status,
        requester_did: accounts['requester'], helper_did: accounts['helper'],
    }] };
});

describe('exact-location sharing, played by both participants', () => {
    let service: ExactLocationSignalService;
    let origin: string;
    const server = createServer((request, response) => {
        createExactLocationSignalHandler({
            service,
            authenticate: (incoming: IncomingMessage) => authenticateRequest(incoming, {
                resolveSession: async token => ({ did: accounts[token]! }),
                resolveRole: async () => 'user',
            }),
        })(request, response, new URL(request.url ?? '/', 'http://localhost'));
    });
    const use = (configured?: LocationRelay) => {
        service = new ExactLocationSignalService({ query } as unknown as Pool, () => false, configured);
    };
    const call = async (headers: Record<string, string>, path: string, body?: object) => {
        const response = await fetch(origin + path, {
            headers: { ...headers, 'content-type': 'application/json' },
            ...(body ? { method: 'POST', body: JSON.stringify({ connectionId, ...body }) } : {}),
        });
        expect(response.headers.get('cache-control')).toBe('no-store');
        return { status: response.status, body: await response.json() as any };
    };
    const consent = (headers: Record<string, string>) => call(headers, '/location/consent', { consent: true });
    const session = (headers: Record<string, string>, after = 0) =>
        call(headers, `/location/session?connectionId=${connectionId}&after=${after}`);
    const signal = (headers: Record<string, string>, sessionId: string, kind: string, payload: object) =>
        call(headers, '/location/signal', { sessionId, kind, payload });
    const refusal = (answer: { status: number; body: any }) =>
        ({ status: answer.status, code: answer.body.error?.code });

    beforeAll(async () => {
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    });
    afterAll(() => new Promise<void>(resolve => server.close(() => resolve())));
    beforeEach(() => {
        vi.useFakeTimers({ toFake: ['Date'], now: start });
        status = 'active';
        blocked = false;
        query.mockClear();
    });
    afterEach(() => { vi.useRealTimers(); });

    it('gives each participant their own relay settings from consent until the session is revoked', async () => {
        use(relay);
        expect((await consent(app('requester'))).body.session).toBeNull();
        const helperStart = (await consent(website('helper'))).body.session;
        const requesterStart = await session(app('requester'));
        expect(requesterStart.status).toBe(200);
        const mine = requesterStart.body.session;

        expect(requesterStart.body).toEqual({
            ...withRelay,
            session: {
                ...withRelay.session,
                id: mine.id,
                participantProof: mine.participantProof,
                expectedPeerProof: mine.expectedPeerProof,
                iceServers: [{ ...withRelay.session.iceServers[0], ...mine.iceServers[0], urls: relay.urls }],
            },
        });
        for (const given of [mine, helperStart]) {
            expect(given.iceTransportPolicy).toBe('relay');
            const { username, credential } = given.iceServers[0];
            // The session's five minutes and one more, then 16 random characters.
            const [expiry, random] = username.split(':');
            expect(Number(expiry) * 1_000).toBe(start.getTime() + 6 * 60_000);
            expect(random).toMatch(/^[0-9a-f]{16}$/);
            expect(credential).toBe(createHmac('sha1', relay.secret).update(username).digest('base64'));
        }
        expect(helperStart.iceServers[0].username).not.toBe(mine.iceServers[0].username);
        expect(JSON.stringify([mine, helperStart])).not.toContain(relay.secret);

        vi.setSystemTime(start.getTime() + 30_000);
        expect((await session(app('requester'))).body.session.iceServers).toEqual(mine.iceServers);
        expect((await consent(app('requester'))).body.session.iceServers).toEqual(mine.iceServers);

        const offer = { type: 'offer', sdp: 'fictional offer' };
        const answer = { type: 'answer', sdp: 'fictional answer' };
        const candidate = { candidate: 'fictional candidate', sdpMid: '0', sdpMLineIndex: 0, usernameFragment: null };
        expect((await signal(app('requester'), mine.id, 'description', offer)).body).toMatchObject({ accepted: true, sequence: 1 });
        expect((await signal(app('requester'), mine.id, 'candidate', candidate)).status).toBe(200);
        expect((await session(website('helper'))).body.session.signals).toEqual([
            { sequence: 1, kind: 'description', payload: offer },
            { sequence: 2, kind: 'candidate', payload: candidate },
        ]);
        expect((await signal(website('helper'), mine.id, 'description', answer)).body).toMatchObject({ status: 'active' });
        expect((await signal(website('helper'), mine.id, 'end-of-candidates', {})).status).toBe(200);
        expect((await session(app('requester'), 2)).body.session.signals).toHaveLength(2);
        expect(refusal(await signal(website('helper'), mine.id, 'description', answer)))
            .toEqual({ status: 409, code: 'LOCATION_SESSION_ALREADY_USED' });
        for (let sent = 4; sent < 100; sent += 1) await signal(app('requester'), mine.id, 'candidate', candidate);
        expect(refusal(await signal(app('requester'), mine.id, 'candidate', candidate)))
            .toEqual({ status: 429, code: 'LOCATION_SIGNAL_LIMIT_REACHED' });

        expect((await call(app('requester'), '/location/revoke', {})).body.status).toBe('revoked');
        const ended = (await session(website('helper'))).body.session;
        expect(ended).toMatchObject({ status: 'revoked', participantProof: null, expectedPeerProof: null, signals: [] });
        expect(ended).not.toHaveProperty('iceServers');
        expect(ended).not.toHaveProperty('iceTransportPolicy');

        // Nothing but the two authorization reads reaches the database.
        expect(query.mock.calls.every(([sql]) => /^\s*SELECT/.test(sql))).toBe(true);
        expect(JSON.stringify(query.mock.calls)).not.toMatch(/fictional (offer|answer|candidate)/);
        expect(JSON.stringify(query.mock.calls)).not.toContain(mine.iceServers[0].username);
    });

    it('drops the relay settings when the session expires or a participant is blocked', async () => {
        use(relay);
        await consent(app('requester'));
        await consent(app('helper'));
        vi.setSystemTime(start.getTime() + 5 * 60_000);
        const expired = (await session(app('helper'))).body.session;
        expect(expired).toMatchObject({ status: 'expired', participantProof: null });
        expect(expired).not.toHaveProperty('iceServers');

        await consent(app('requester'));
        expect((await consent(app('helper'))).body.session).toHaveProperty('iceServers');
        blocked = true;
        expect(refusal(await session(app('helper')))).toEqual({ status: 409, code: 'LOCATION_AUTHORIZATION_LOST' });
        blocked = false;
        expect((await session(app('helper'))).body.session).not.toHaveProperty('iceServers');
    });

    it('asks for a second consent when the first is older than two minutes', async () => {
        use(relay);
        await consent(app('requester'));
        vi.setSystemTime(start.getTime() + 2 * 60_000 + 1);
        expect((await consent(app('helper'))).body).toMatchObject({
            consent: { actorConsented: true, peerConsented: false }, session: null,
        });
    });

    it('waits for a new session when someone agrees again after the last one ended', async () => {
        const ends: [string, () => unknown][] = [
            ['revoked', () => call(website('helper'), '/location/revoke', {})],
            ['expired', () => vi.setSystemTime(Date.now() + 300_000)],
        ];
        for (const [ended, end] of ends) {
            use(relay);
            await consent(app('requester'));
            const first = (await consent(website('helper'))).body.session;
            await end();
            const again = await consent(website('helper'));
            expect(again.body, ended).toMatchObject({ consent: { actorConsented: true }, session: null });
            expect((await session(website('helper'))).body.session).toBeNull();
            // The other person has not agreed again, so for them it is over.
            expect((await session(app('requester'))).body.session).toMatchObject({ id: first.id, status: ended });
            const second = (await consent(app('requester'))).body.session;
            expect(second.status).toBe('pending');
            expect(second.id).not.toBe(first.id);
            expect((await session(website('helper'))).body.session.id).toBe(second.id);
        }
    });

    it('without a relay, refuses the apps before it stores consent and leaves the website as it is', async () => {
        use();
        expect(refusal(await consent(app('requester')))).toEqual(relayUnavailable);
        expect((await consent(website('helper'))).body).toMatchObject({
            consent: { actorConsented: true, peerConsented: false }, session: null,
        });
        const { body } = await consent(website('requester'));
        expect(body).toEqual({
            ...withoutRelay,
            session: {
                ...withoutRelay.session,
                id: body.session.id,
                participantProof: body.session.participantProof,
                expectedPeerProof: body.session.expectedPeerProof,
            },
        });
        // A website session does not open the way for an app.
        expect(refusal(await consent(app('helper')))).toEqual(relayUnavailable);
    });

    it('does not tell someone else whether there is a relay', async () => {
        for (const configured of [undefined, relay]) {
            use(configured);
            expect(refusal(await consent(app('outsider')))).toEqual({ status: 403, code: 'LOCATION_CONNECTION_FORBIDDEN' });
            status = 'completed';
            expect(refusal(await consent(app('requester')))).toEqual({ status: 409, code: 'LOCATION_CONNECTION_NOT_ACTIVE' });
            status = 'active';
        }
    });

    it('does not let someone else end the session', async () => {
        use(relay);
        await consent(app('requester'));
        const { id } = (await consent(app('helper'))).body.session;
        const forbidden = { status: 403, code: 'LOCATION_CONNECTION_FORBIDDEN' };
        expect(refusal(await session(app('outsider')))).toEqual(forbidden);
        expect(refusal(await signal(app('outsider'), id, 'end-of-candidates', {}))).toEqual(forbidden);
        expect(refusal(await call(app('outsider'), '/location/revoke', {}))).toEqual(forbidden);
        expect((await session(app('requester'))).body.session).toMatchObject({ id, status: 'pending' });

        // It still ends as soon as a participant may no longer use it.
        status = 'completed';
        expect(refusal(await session(app('requester')))).toEqual({ status: 409, code: 'LOCATION_CONNECTION_NOT_ACTIVE' });
        status = 'active';
        expect((await session(app('requester'))).body.session).toMatchObject({ id, status: 'revoked' });
    });

    it('decides by the session itself, not by what else the request says', async () => {
        use();
        for (const claim of [{ 'x-client': 'app' }, { 'user-agent': 'Patchwork iOS' }] as Record<string, string>[]) {
            expect((await consent({ ...website('requester'), ...claim })).status).toBe(200);
            expect(refusal(await consent({ ...app('requester'), ...claim, 'user-agent': 'Mozilla/5.0' }))).toEqual(relayUnavailable);
        }
        // An app that also sends the cookie is still an app.
        expect(refusal(await consent({ ...app('helper'), ...website('helper') }))).toEqual(relayUnavailable);
    });

    it('matches a relay credential computed with OpenSSL', () => {
        // printf %s "$username" | openssl dgst -sha1 -hmac "$secret" -binary | base64
        const { username, credential } = withRelay.session.iceServers[0];
        expect(createHmac('sha1', relay.secret).update(username).digest('base64')).toBe(credential);
    });
});
