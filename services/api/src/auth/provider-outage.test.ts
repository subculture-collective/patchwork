import {
    NodeOAuthClient,
    requestLocalLock,
    type NodeSavedSession,
} from '@atproto/oauth-client-node';
import { createNodeOAuthAdapter } from '@patchwork/at-client';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AtAuthService } from './at-auth-service.js';
import {
    cutOff,
    json,
    lost,
    providerDid,
    providerFetch,
    savedProviderSession,
    text,
    workingProvider,
    type ProviderAnswers,
} from './provider-fixtures.js';
import {
    AccountDeactivatedError,
    type BrowserSession,
    type BrowserSessionRepository,
} from './session-repository.js';

// The real OAuth library runs against a fictional provider, so each error has
// the shape and the wrapping that production sees.
describe.each(['refresh', 'restoreSession'] as const)('%s', method => {
    const token = 'browser-token';
    const expiresAt = new Date(Date.now() + 60_000);
    let answers: ProviderAnswers;
    let stored: Map<string, NodeSavedSession>;
    let storeFailure: Error | undefined;
    let browser: BrowserSession | undefined;
    let sessions: BrowserSessionRepository;
    let service: AtAuthService;

    beforeEach(async () => {
        answers = workingProvider();
        stored = new Map([[providerDid, await savedProviderSession()]]);
        storeFailure = undefined;
        browser = { did: providerDid, expiresAt, authenticatedAt: new Date() };
        sessions = {
            create: vi.fn(),
            get: vi.fn(async () => browser),
            touch: vi.fn(async () => undefined),
            revoke: vi.fn(async () => {
                browser = undefined;
            }),
            setHandle: vi.fn(),
        };
        const client = new NodeOAuthClient({
            clientMetadata: {
                client_id: 'https://patchwork.example/client.json',
                redirect_uris: ['https://patchwork.example/oauth/callback'],
                grant_types: ['authorization_code', 'refresh_token'],
                scope: 'atproto',
                response_types: ['code'],
                application_type: 'web',
                token_endpoint_auth_method: 'none',
                dpop_bound_access_tokens: true,
            },
            requestLock: requestLocalLock,
            fetch: providerFetch(() => answers),
            stateStore: { get: vi.fn(), set: vi.fn(), del: vi.fn() },
            sessionStore: {
                get: async did => stored.get(did),
                set: async (did, value) => {
                    if (storeFailure) throw storeFailure;
                    stored.set(did, value);
                },
                del: async did => {
                    stored.delete(did);
                },
            },
        });
        service = new AtAuthService(createNodeOAuthAdapter(client), sessions);
    });

    const aborted = () => new DOMException('Aborted', 'AbortError');
    const temporary: [string, Partial<ProviderAnswers>][] = [
        ['token endpoint 408', { token: json(408, { error: 'timeout' }) }],
        ['token endpoint 429', { token: json(429, { error: 'RateLimitExceeded' }) }],
        ['token endpoint 500', { token: json(500, { error: 'server_error' }) }],
        ['gateway page 503', { token: text(503) }],
        ['no answer', { token: lost('UND_ERR_HEADERS_TIMEOUT') }],
        ['connection refused', { token: lost('ECONNREFUSED') }],
        ['connection reset', { token: lost('ECONNRESET') }],
        ['time limit', { token: () => { throw aborted(); } }],
        ['token body cut off', { token: cutOff(aborted()) }],
        ['DNS not answering', { resource: lost('EAI_AGAIN') }],
        ['provider metadata 502', { resource: json(502, {}) }],
        ['issuer metadata 503', { issuer: text(503) }],
        [
            'issuer metadata cut off',
            {
                issuer: cutOff(
                    new TypeError('terminated', {
                        cause: Object.assign(new Error('closed'), {
                            code: 'UND_ERR_SOCKET',
                        }),
                    }),
                ),
            },
        ],
        ['DID directory 429', { directory: json(429, {}) }],
        ['DID directory 500', { directory: json(500, {}) }],
        ['DID directory unreachable', { directory: lost('ETIMEDOUT') }],
    ];

    it.each(temporary)('keeps the session: %s', async (_name, failing) => {
        const before = stored.get(providerDid);
        Object.assign(answers, failing);

        await expect(service[method](token)).rejects.toMatchObject({
            code: 'PDS_UNAVAILABLE',
            retryable: true,
        });

        expect(sessions.revoke).not.toHaveBeenCalled();
        expect(sessions.create).not.toHaveBeenCalled();
        expect(stored.get(providerDid)).toEqual(before);
        await expect(service.current(token)).resolves.toMatchObject({
            expiresAt: expiresAt.toISOString(),
        });

        answers = workingProvider();
        await expect(service[method](token)).resolves.toMatchObject({
            did: providerDid,
        });
    });

    const refused: [string, Partial<ProviderAnswers>][] = [
        [
            'refresh token rejected, in words that sound temporary',
            {
                token: json(400, {
                    error: 'invalid_grant',
                    error_description: 'network timeout, unavailable',
                }),
            },
        ],
        ['refresh token rejected with 401', { token: json(401, { error: 'invalid_grant' }) }],
        ['refresh token rejected with 503', { token: json(503, { error: 'invalid_grant' }) }],
        ['client rejected', { token: json(400, { error: 'invalid_client' }) }],
        ['401 that is not JSON', { token: text(401) }],
        ['403 that is not JSON', { token: text(403) }],
        ['200 that is not JSON', { token: text(200) }],
        ['200 with an unusable token answer', { token: json(200, {}) }],
        ['deleted identity', { directory: json(410, { message: 'network' }) }],
        ['unusable DID document', { directory: json(200, { id: providerDid, service: 1 }) }],
        [
            'account moved to another issuer',
            {
                resource: json(200, {
                    resource: 'https://provider.example',
                    authorization_servers: ['https://other.example'],
                }),
                issuer: (() => {
                    // First the issuer that made the session, then the new one.
                    const names = ['https://provider.example', 'https://other.example'];
                    return async () => {
                        const known = (await workingProvider().issuer()).json();
                        return Response.json({
                            ...((await known) as object),
                            issuer: names.shift(),
                        });
                    };
                })(),
            },
        ],
        ['host name does not exist', { resource: lost('ENOTFOUND') }],
        ['bad certificate', { token: lost('CERT_HAS_EXPIRED') }],
        ['unknown error', { token: () => { throw new Error('network unavailable'); } }],
    ];

    it.each(refused)('revokes the session: %s', async (_name, failing) => {
        Object.assign(answers, failing);

        const failure = await service[method](token).then(
            () => undefined,
            (error: unknown) => error,
        );

        expect(failure).toMatchObject({ retryable: false });
        expect(failure).not.toMatchObject({ code: 'PDS_UNAVAILABLE' });
        expect(sessions.revoke).toHaveBeenCalledWith(token);
        await expect(service.current(token)).rejects.toMatchObject({
            code: 'SESSION_EXPIRED',
        });
    });

    it('revokes the session when no provider session is stored', async () => {
        stored.clear();
        await expect(service[method](token)).rejects.toMatchObject({
            retryable: false,
        });
        expect(sessions.revoke).toHaveBeenCalledWith(token);
    });

    it.each([
        ['deactivated account', () => new AccountDeactivatedError(), 'ACCOUNT_DEACTIVATED'],
        [
            'our own database out of reach',
            () => Object.assign(new Error('connect'), { code: 'ECONNREFUSED' }),
            'UPSTREAM_ERROR',
        ],
    ])('revokes the session: %s', async (_name, failure, code) => {
        storeFailure = failure();
        await expect(service[method](token)).rejects.toMatchObject({ code });
        expect(sessions.revoke).toHaveBeenCalledWith(token);
    });

    it('does not ask the provider about a session that has ended', async () => {
        browser = undefined;
        answers.directory = vi.fn(answers.directory);
        await expect(service[method](token)).rejects.toMatchObject({
            code: 'SESSION_EXPIRED',
        });
        expect(answers.directory).not.toHaveBeenCalled();
    });
});
