import { request as httpRequest, type Server } from 'node:http';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { PublicHttpError } from './error-response.js';
import { authLimiter } from '../rate-limiter.js';
import {
    CURRENT_POLICY_VERSION,
    requiredPolicyDocuments,
} from '@patchwork/shared';

const createAccount = vi.fn();

vi.mock('../auth/pds-signup-service.js', () => ({
    createPdsSignupService: () => ({ createAccount }),
}));

describe('POST /auth/signup', () => {
    let server: Server;
    let origin: string;

    beforeAll(async () => {
        process.env.NODE_ENV = 'test';
        process.env.ATPROTO_SERVICE_DID = 'did:example:patchwork-test';
        process.env.API_DATA_SOURCE = 'fixture';
        process.env.API_PUBLIC_ORIGIN = 'https://patchwork.test';
        process.env.ATPROTO_ACCOUNT_PDS_URL = 'https://pds.subcult.tv';
        const { createApiServer } = await import('../index.js');
        server = await createApiServer();
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') {
            throw new Error('API test server did not bind a TCP address.');
        }
        origin = `http://127.0.0.1:${address.port}`;
    }, 30_000);

    beforeEach(() => {
        createAccount.mockReset();
        authLimiter.resetAll();
    });

    afterAll(async () => {
        if (!server) return;
        await new Promise<void>((resolve, reject) =>
            server.close(error => (error ? reject(error) : resolve())),
        );
    });

    it('creates an account and returns only did and handle', async () => {
        createAccount.mockResolvedValueOnce({
            did: 'did:plc:newdid',
            handle: 'alice.subcult.tv',
        });

        const response = await fetch(`${origin}/auth/signup`, {
            method: 'POST',
            headers: {
                origin: 'https://patchwork.test',
                'content-type': 'application/json',
            },
            body: JSON.stringify({
                handle: 'alice.subcult.tv',
                email: 'alice@example.com',
                password: 'password123',
                inviteCode: 'invite-1',
                policyVersion: CURRENT_POLICY_VERSION,
                asserted18OrOlder: true,
                acceptedDocuments: [...requiredPolicyDocuments],
            }),
        });

        expect(response.status).toBe(201);
        await expect(response.json()).resolves.toEqual({
            did: 'did:plc:newdid',
            handle: 'alice.subcult.tv',
        });
        expect(createAccount).toHaveBeenCalledWith({
            handle: 'alice.subcult.tv',
            email: 'alice@example.com',
            password: 'password123',
            inviteCode: 'invite-1',
        });
    });

    it('rejects a wrong Origin before contacting the PDS', async () => {
        const response = await fetch(`${origin}/auth/signup`, {
            method: 'POST',
            headers: {
                origin: 'https://evil.test',
                'content-type': 'application/json',
            },
            body: JSON.stringify({
                handle: 'alice.subcult.tv',
                email: 'alice@example.com',
                password: 'password123',
                inviteCode: 'invite-1',
                policyVersion: CURRENT_POLICY_VERSION,
                asserted18OrOlder: true,
                acceptedDocuments: [...requiredPolicyDocuments],
            }),
        });

        expect(response.status).toBe(403);
        await expect(response.json()).resolves.toMatchObject({
            error: { code: 'CSRF_ORIGIN_INVALID' },
        });
        expect(createAccount).not.toHaveBeenCalled();
    });

    it('rejects malformed payloads', async () => {
        createAccount.mockRejectedValueOnce(
            new PublicHttpError(400, 'INVALID_SIGNUP_INPUT', 'The signup input is invalid.'),
        );
        const response = await fetch(`${origin}/auth/signup`, {
            method: 'POST',
            headers: {
                origin: 'https://patchwork.test',
                'content-type': 'application/json',
            },
            body: JSON.stringify({
                handle: 'alice.subcult.tv',
                policyVersion: CURRENT_POLICY_VERSION,
                asserted18OrOlder: true,
                acceptedDocuments: [...requiredPolicyDocuments],
            }),
        });

        expect(response.status).toBe(400);
        await expect(response.json()).resolves.toMatchObject({
            error: { code: 'INVALID_SIGNUP_INPUT' },
        });
        expect(createAccount).not.toHaveBeenCalled();
    });

    it.each([
        { did: 'did:plc:forged' },
        { role: 'admin' },
        { verification: 'approved' },
        { accountOrigin: 'synthetic' },
    ])('rejects browser-controlled identity or privilege fields', async field => {
        const response = await fetch(`${origin}/auth/signup`, {
            method: 'POST',
            headers: {
                origin: 'https://patchwork.test',
                'content-type': 'application/json',
            },
            body: JSON.stringify({
                handle: 'alice.subcult.tv',
                email: 'alice@example.com',
                password: 'password123',
                inviteCode: 'invite-1',
                policyVersion: CURRENT_POLICY_VERSION,
                asserted18OrOlder: true,
                acceptedDocuments: [...requiredPolicyDocuments],
                ...field,
            }),
        });

        expect(response.status).toBe(400);
        await expect(response.json()).resolves.toMatchObject({
            error: { code: 'INVALID_SIGNUP_INPUT' },
        });
        expect(createAccount).not.toHaveBeenCalled();
    });

    it('rejects an existing browser session without CSRF proof', async () => {
        const response = await fetch(`${origin}/auth/signup`, {
            method: 'POST',
            headers: {
                origin: 'https://patchwork.test',
                cookie: 'patchwork_session=session',
                'content-type': 'application/json',
            },
            body: JSON.stringify({
                handle: 'alice.subcult.tv',
                email: 'alice@example.com',
                password: 'password123',
                inviteCode: 'invite-1',
                policyVersion: CURRENT_POLICY_VERSION,
                asserted18OrOlder: true,
                acceptedDocuments: [...requiredPolicyDocuments],
            }),
        });

        expect(response.status).toBe(403);
        await expect(response.json()).resolves.toMatchObject({
            error: { code: 'CSRF_TOKEN_INVALID' },
        });
    });

    it('maps upstream PDS errors without leaking JWTs', async () => {
        createAccount.mockRejectedValueOnce(
            new PublicHttpError(400, 'INVALID_INVITE_CODE', 'The invite code is invalid.'),
        );

        const response = await fetch(`${origin}/auth/signup`, {
            method: 'POST',
            headers: {
                origin: 'https://patchwork.test',
                'content-type': 'application/json',
            },
            body: JSON.stringify({
                handle: 'alice.subcult.tv',
                email: 'alice@example.com',
                password: 'password123',
                inviteCode: 'invite-1',
                policyVersion: CURRENT_POLICY_VERSION,
                asserted18OrOlder: true,
                acceptedDocuments: [...requiredPolicyDocuments],
            }),
        });

        expect(response.status).toBe(400);
        const text = await response.text();
        expect(text).not.toContain('secret');
    });

    // fetch() in Node adds Sec-Fetch-Mode, so app requests need a plain HTTP client.
    const send = (headers: Record<string, string>) =>
        new Promise<{ status: number; code?: string }>((resolve, reject) => {
            const request = httpRequest(
                `${origin}/auth/signup`,
                { method: 'POST', headers: { 'content-type': 'application/json', ...headers } },
                response => {
                    let text = '';
                    response.on('data', chunk => (text += chunk));
                    response.on('end', () =>
                        resolve({
                            status: response.statusCode ?? 0,
                            code: JSON.parse(text).error?.code,
                        }),
                    );
                },
            );
            request.on('error', reject);
            request.end(
                JSON.stringify({
                    handle: 'alice.subcult.tv',
                    email: 'alice@example.test',
                    password: 'password123',
                    inviteCode: 'invite-1',
                    policyVersion: CURRENT_POLICY_VERSION,
                    asserted18OrOlder: true,
                    acceptedDocuments: [...requiredPolicyDocuments],
                }),
            );
        });
    const created = { did: 'did:plc:newdid', handle: 'alice.subcult.tv' };
    const publicOrigin = 'https://patchwork.test';

    it.each<[string, Record<string, string>]>([
        ['an app without any browser header', { accept: 'application/json', 'user-agent': 'okhttp/4.12.0' }],
        ['an app that names its language', { 'accept-language': 'es' }],
        ['the public web origin', { origin: publicOrigin }],
        ['the public web origin with browser metadata', { origin: publicOrigin, 'sec-fetch-site': 'same-origin', referer: `${publicOrigin}/signup` }],
        ['the public web origin with an unrelated cookie', { origin: publicOrigin, cookie: 'theme=dark' }],
        ['a signed-in browser with its CSRF proof', { origin: publicOrigin, cookie: 'patchwork_session=s; patchwork_csrf=token', 'x-csrf-token': 'token' }],
    ])('accepts %s', async (_name, headers) => {
        createAccount.mockResolvedValueOnce(created);
        expect(await send(headers)).toEqual({ status: 201, code: undefined });
        expect(createAccount).toHaveBeenCalledTimes(1);
    });

    it.each<[string, Record<string, string>]>([
        ['another origin', { origin: 'https://evil.test' }],
        ['an opaque origin', { origin: 'null' }],
        ['an empty origin', { origin: '' }],
        ['the public origin over HTTP', { origin: 'http://patchwork.test' }],
        ['a subdomain of the public origin', { origin: 'https://evil.patchwork.test' }],
        ['another origin with same-origin metadata', { origin: 'https://evil.test', 'sec-fetch-site': 'same-origin' }],
        ['no origin but any cookie', { cookie: 'theme=dark' }],
        ['no origin but a session cookie', { cookie: 'patchwork_session=s' }],
        ['no origin but a session cookie with its CSRF proof', { cookie: 'patchwork_session=s; patchwork_csrf=token', 'x-csrf-token': 'token' }],
        ['no origin but Sec-Fetch-Site', { 'sec-fetch-site': 'cross-site' }],
        ['no origin but same-origin fetch metadata', { 'sec-fetch-site': 'same-origin' }],
        ['no origin but Sec-Fetch-Mode', { 'sec-fetch-mode': 'cors' }],
        ['no origin but Sec-Fetch-Dest', { 'sec-fetch-dest': 'empty' }],
        ['no origin but browser client hints', { 'sec-ch-ua': '"Browser";v="1"' }],
        ['no origin but a Referer', { referer: `${publicOrigin}/signup` }],
        ['no origin but a bearer token', { authorization: 'Bearer token' }],
    ])('refuses %s', async (_name, headers) => {
        expect(await send(headers)).toEqual({ status: 403, code: 'CSRF_ORIGIN_INVALID' });
        expect(createAccount).not.toHaveBeenCalled();
    });

    it('still requires JSON from an app, which a cross-site form cannot send', async () => {
        expect(await send({ 'content-type': 'text/plain' })).toEqual({
            status: 415,
            code: 'UNSUPPORTED_MEDIA_TYPE',
        });
        expect(createAccount).not.toHaveBeenCalled();
    });

    it('counts app and web signups against one rate limit', async () => {
        createAccount.mockResolvedValue(created);
        for (let index = 0; index < 5; index++) {
            expect((await send({})).status).toBe(201);
            expect((await send({ origin: publicOrigin })).status).toBe(201);
        }
        const refused = { status: 429, code: 'RATE_LIMITED' };
        expect(await send({})).toEqual(refused);
        expect(await send({ origin: publicOrigin })).toEqual(refused);
        expect(createAccount).toHaveBeenCalledTimes(10);
    });
});
