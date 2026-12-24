import type { NodeSavedSession } from '@atproto/oauth-client-node';

export const providerDid = 'did:plc:aaaaaaaaaaaaaaaaaaaaaaaa';
const issuer = 'https://provider.example';

type Answer = () => Response | Promise<Response>;

/** The requests the OAuth library makes to restore a session, in order. */
export interface ProviderAnswers {
    directory: Answer;
    resource: Answer;
    issuer: Answer;
    token: Answer;
}

export const json = (status: number, body: unknown): Answer => () =>
    Response.json(body, { status });
export const text = (status: number): Answer => () =>
    new Response('<p>Fictional page</p>', {
        status,
        headers: { 'content-type': 'text/html' },
    });
/** How Node's fetch reports a network failure. */
export const lost = (code: string): Answer => () => {
    throw new TypeError('fetch failed', {
        cause: Object.assign(new Error(code), { code }),
    });
};
/** A good status whose body never arrives. */
export const cutOff = (error: Error): Answer => () =>
    new Response(new ReadableStream({ pull: stream => stream.error(error) }), {
        headers: { 'content-type': 'application/json' },
    });

export const workingProvider = (): ProviderAnswers => ({
    directory: json(200, {
        '@context': ['https://www.w3.org/ns/did/v1'],
        id: providerDid,
        service: [
            {
                id: '#atproto_pds',
                type: 'AtprotoPersonalDataServer',
                serviceEndpoint: issuer,
            },
        ],
    }),
    resource: json(200, { resource: issuer, authorization_servers: [issuer] }),
    issuer: json(200, {
        issuer,
        authorization_endpoint: `${issuer}/authorize`,
        token_endpoint: `${issuer}/token`,
        pushed_authorization_request_endpoint: `${issuer}/par`,
        require_pushed_authorization_requests: true,
        client_id_metadata_document_supported: true,
        token_endpoint_auth_methods_supported: ['none'],
        dpop_signing_alg_values_supported: ['ES256'],
    }),
    token: json(200, {
        access_token: 'fictional-access-2',
        refresh_token: 'fictional-refresh-2',
        token_type: 'DPoP',
        scope: 'atproto',
        sub: providerDid,
        expires_in: 3600,
    }),
});

export const providerFetch =
    (answers: () => ProviderAnswers): typeof fetch =>
    async (input, init) => {
        const { hostname, pathname } = new URL(new Request(input, init).url);
        const name =
            hostname === 'plc.directory' ? 'directory'
            : pathname === '/.well-known/oauth-protected-resource' ? 'resource'
            : pathname === '/.well-known/oauth-authorization-server' ? 'issuer'
            : pathname === '/token' ? 'token'
            : undefined;
        if (!name) throw new Error(`Unexpected request to ${pathname}`);
        return answers()[name]();
    };

/** Stored provider session with a throwaway key made for this call. */
export const savedProviderSession = async (): Promise<NodeSavedSession> => {
    const { privateKey } = await crypto.subtle.generateKey(
        { name: 'ECDSA', namedCurve: 'P-256' },
        true,
        ['sign', 'verify'],
    );
    const { kty, crv, x, y, d } = await crypto.subtle.exportKey('jwk', privateKey);
    return {
        dpopJwk: { kty, crv, x, y, d, alg: 'ES256' },
        authMethod: { method: 'none' },
        tokenSet: {
            iss: issuer,
            sub: providerDid,
            aud: issuer,
            scope: 'atproto',
            token_type: 'DPoP',
            access_token: 'fictional-access-1',
            refresh_token: 'fictional-refresh-1',
            expires_at: new Date(Date.now() + 3_600_000).toISOString(),
        },
    } as NodeSavedSession;
};
