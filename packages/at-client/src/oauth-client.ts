import {
    FetchError,
    FetchResponseError,
    OAuthResolverError,
    OAuthResponseError,
    TokenInvalidError,
    TokenRefreshError,
    TokenRevokedError,
    type NodeOAuthClient,
} from '@atproto/oauth-client-node';
import { toAtClientError } from './errors.js';

const TEMPORARY_NETWORK_CODES = new Set([
    'EAI_AGAIN',
    'ECONNREFUSED',
    'ECONNRESET',
    'EHOSTUNREACH',
    'ENETUNREACH',
    'EPIPE',
    'ETIMEDOUT',
    'UND_ERR_BODY_TIMEOUT',
    'UND_ERR_CONNECT_TIMEOUT',
    'UND_ERR_HEADERS_TIMEOUT',
    'UND_ERR_SOCKET',
]);

const REJECTED_AUTHORIZATION = new Set([
    'invalid_grant',
    'invalid_client',
    'unauthorized_client',
]);

/**
 * Whether restoring an OAuth session failed only because the provider did not
 * answer: a timeout, a lost connection, 408, 429 or 5xx. Anything else,
 * including an error this does not know, is not temporary.
 *
 * This reads the HTTP answer and the cause, never the message (the provider
 * writes it) or the library's own `status`: that is 502 for a 401 that is not
 * JSON, and 503 for a DID document that is not valid.
 */
export const isTemporaryProviderError = (error: unknown): boolean => {
    let fromProvider = false;
    for (
        let current: unknown = error;
        current instanceof Error;
        current = current.cause
    ) {
        if (
            current instanceof TokenRefreshError ||
            current instanceof TokenInvalidError ||
            current instanceof TokenRevokedError
        ) {
            return false;
        }
        if (
            current instanceof OAuthResponseError ||
            current instanceof FetchResponseError
        ) {
            if (
                current instanceof OAuthResponseError &&
                REJECTED_AUTHORIZATION.has(current.error ?? '')
            ) {
                return false;
            }
            const { status } = current.response;
            if (status === 408 || status === 429 || status >= 500) return true;
            if (status >= 400) return false;
        }
        // Only the library's own time limits abort these requests.
        if (current.name === 'TimeoutError' || current.name === 'AbortError') {
            return true;
        }
        // Our database fails with the same codes, but not inside these errors.
        fromProvider ||=
            current instanceof FetchError ||
            current instanceof OAuthResolverError;
        const { code } = current as { code?: unknown };
        if (
            fromProvider &&
            typeof code === 'string' &&
            TEMPORARY_NETWORK_CODES.has(code)
        ) {
            return true;
        }
    }
    return false;
};

export interface OAuthSessionHandle {
    did: string;
    fetch(pathname: string, init?: RequestInit): Promise<Response>;
}

export interface OAuthCallbackResult {
    session: OAuthSessionHandle;
    state: string | null;
}

export interface OAuthAdapter {
    authorize(handle: string, state?: string): Promise<URL>;
    callback(params: URLSearchParams): Promise<OAuthCallbackResult>;
    restore(did: string): Promise<OAuthSessionHandle>;
    revoke(did: string): Promise<void>;
}

export interface SessionResult {
    did: string;
}

export interface LoginResult {
    did: string;
    state: string | null;
}

export class AtSessionClient {
    constructor(private readonly adapter: OAuthAdapter) {}

    async beginLogin(handle: string): Promise<{ authorizationUrl: string }> {
        try {
            const authorizationUrl = await this.adapter.authorize(handle);
            return { authorizationUrl: authorizationUrl.toString() };
        } catch (error) {
            throw toAtClientError(error, 'Unable to begin AT Protocol login.');
        }
    }

    async completeLogin(params: URLSearchParams): Promise<LoginResult> {
        try {
            const result = await this.adapter.callback(params);
            return { did: result.session.did, state: result.state };
        } catch (error) {
            throw toAtClientError(error, 'Unable to complete AT Protocol login.');
        }
    }

    async restore(did: string): Promise<SessionResult> {
        try {
            const session = await this.adapter.restore(did);
            return { did: session.did };
        } catch (error) {
            throw toAtClientError(error, 'Unable to restore AT Protocol session.');
        }
    }

    async refresh(did: string): Promise<SessionResult> {
        return this.restore(did);
    }

    async logout(did: string): Promise<void> {
        try {
            await this.adapter.revoke(did);
        } catch (error) {
            throw toAtClientError(error, 'Unable to revoke AT Protocol session.');
        }
    }
}

export const createNodeOAuthAdapter = (
    client: NodeOAuthClient,
): OAuthAdapter => ({
    authorize: (handle, state) =>
        client.authorize(handle, state === undefined ? undefined : { state }),
    callback: async params => {
        const result = await client.callback(params);
        return {
            state: result.state,
            session: {
                did: result.session.did,
                fetch: result.session.fetchHandler.bind(result.session),
            },
        };
    },
    restore: async did => {
        const session = await client.restore(did, true);
        return {
            did: session.did,
            fetch: session.fetchHandler.bind(session),
        };
    },
    revoke: did => client.revoke(did),
});
