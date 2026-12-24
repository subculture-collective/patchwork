import { readFileSync } from 'node:fs';
import { request as httpRequest, type Server } from 'node:http';
import type { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPdsSignupService } from './auth/pds-signup-service.js';
import { toPublicError } from './http/error-response.js';
import { authLimiter } from './rate-limiter.js';
import { SignupInviteService } from './signup-invite-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(
    new URL(`../../../packages/mobile-contracts/fixtures/${name}`, import.meta.url), 'utf8'));
const byCode = fixture('signup-request-code.json');
const byInvitation = fixture('signup-request-invitation.json');
const errors = fixture('signup-errors.json') as { code: string; status: number; accountMayExist: boolean }[];
const pds = vi.fn<typeof fetch>();

/** Drives the real route and account service; only the PDS is a double. */
describe('native signup wire fixtures', () => {
    let server: Server;
    let port: number;

    beforeAll(async () => {
        vi.stubGlobal('fetch', pds);
        vi.stubEnv('NODE_ENV', 'test');
        vi.stubEnv('ATPROTO_SERVICE_DID', 'did:example:patchwork-test');
        vi.stubEnv('API_DATA_SOURCE', 'fixture');
        vi.stubEnv('API_PUBLIC_ORIGIN', 'https://patchwork.test');
        vi.stubEnv('ATPROTO_ACCOUNT_PDS_URL', 'https://pds.example.test');
        const { createApiServer } = await import('./index.js');
        server = await createApiServer();
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        port = (server.address() as { port: number }).port;
    }, 30_000);
    beforeEach(() => {
        pds.mockReset();
        authLimiter.resetAll();
    });
    afterAll(async () => {
        await new Promise(resolve => server.close(resolve));
        vi.unstubAllGlobals();
        vi.unstubAllEnvs();
    });

    const send = (body: string, headers: Record<string, string> = {}) =>
        new Promise<{ status: number; body: { error?: { code: string } } }>((resolve, reject) => {
            const request = httpRequest({ port, host: '127.0.0.1', path: '/auth/signup', method: 'POST',
                headers: { 'content-type': 'application/json', ...headers } }, response => {
                let text = '';
                response.on('data', chunk => (text += chunk));
                response.on('end', () => resolve({ status: response.statusCode ?? 0, body: JSON.parse(text) }));
            });
            request.on('error', reject);
            request.end(body);
        });
    const answer = (status: number, body: unknown) =>
        pds.mockResolvedValueOnce(new Response(JSON.stringify(body), { status }));

    it('creates an account from the app request and returns only the shared response', async () => {
        const created = fixture('signup-created.json');
        answer(200, { ...created, accessJwt: 'secret', refreshJwt: 'secret' });
        expect(await send(JSON.stringify(byCode))).toEqual({ status: 201, body: created });
        const { handle, email, password, inviteCode } = byCode;
        expect(JSON.parse(String(pds.mock.calls[0]![1]!.body))).toEqual({ handle, email, password, inviteCode });
    });

    it('accepts the invitation request up to the invitation check', async () => {
        // This server has no database, so the route stops at the missing invitation store.
        expect(await send(JSON.stringify(byInvitation))).toMatchObject({
            status: 503, body: { error: { code: 'SIGNUP_INVITATIONS_UNAVAILABLE' } } });
        const pool = { query: vi.fn(async () => ({ rows: [{ invite_id: 'invite' }] })) } as unknown as Pool;
        await expect(new SignupInviteService(pool).requireUsable(byInvitation.inviteToken)).resolves.toBe('invite');
    });

    it('lists every error the route can answer, with its status', async () => {
        const seen = new Map<string, number>();
        const see = ({ status, body }: { status: number; body: { error?: { code: string } } }) =>
            seen.set(body.error!.code, status);
        const change = (fields: object) => send(JSON.stringify({ ...byCode, ...fields }));

        see(await send(JSON.stringify(byCode), { origin: 'https://evil.test' }));
        see(await send(JSON.stringify(byCode), { 'content-type': 'text/plain' }));
        see(await send('{'));
        see(await send('null'));
        see(await send(JSON.stringify({ ...byCode, handle: 'x'.repeat(1024 * 1024) })));
        see(await change({ email: 'not an address' }));
        see(await change({ policyVersion: '2020-01-01' }));
        see(await change({ handle: 'a.subcult.tv' }));
        see(await change({ handle: 'admin.subcult.tv' }));
        see(await send(JSON.stringify(byInvitation)));
        authLimiter.resetAll();
        for (const [status, error] of [
            [400, 'HandleNotAvailable'], [400, 'InvalidPassword'], [400, 'InvalidInviteCode'],
            [400, 'InvalidRequest'], [429, 'RateLimitExceeded'], [500, 'InternalServerError'],
        ] as const) {
            answer(status, { error });
            see(await send(JSON.stringify(byCode)));
        }
        for (let index = 0; !seen.has('RATE_LIMITED') && index < 20; index++) {
            const result = await send('null');
            if (result.status === 429) see(result);
        }
        // These need a database behind the route, so they come from the services it calls.
        const pool = { query: vi.fn(async () => ({ rows: [] })) } as unknown as Pool;
        for (const failure of [
            new SignupInviteService(pool).requireUsable(byInvitation.inviteToken),
            createPdsSignupService({ pdsUrl: 'https://pds.example.test' }).createInviteCode(),
            Promise.reject(new Error('The account exists, but recording the invitation failed.')),
        ]) {
            const { statusCode, body } = toPublicError(await failure.catch((error: unknown) => error), 'request');
            see({ status: statusCode, body });
        }
        expect(Object.fromEntries(seen)).toEqual(
            Object.fromEntries(errors.map(({ code, status }) => [code, status])));
    });

    it('reports a lost account-server answer as one that may have created the account', async () => {
        pds.mockRejectedValueOnce(new DOMException('timed out', 'AbortError'));
        const { body } = await send(JSON.stringify(byCode));
        expect(errors.find(({ code }) => code === body.error!.code)?.accountMayExist).toBe(true);
    });
});
