import { createPrivateKey, sign, type KeyObject } from 'node:crypto';
import type { DeliveryProviderResult, PhoneMessage, PhoneSender } from './durable-notification-service.js';

// Fixed here, so no setting can send phone tokens or the signed assertion elsewhere.
const OAUTH_TOKEN_URL = 'https://oauth2.googleapis.com/token';
const FCM_ORIGIN = 'https://fcm.googleapis.com';
const SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const TIMEOUT_MS = 10_000;
/** Google asks for at least a minute after a 429 without Retry-After. */
const DEFAULT_RETRY_SECONDS = 60;
const MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60;
const ACCESS_TOKEN_MARGIN_MS = 5 * 60_000;

const base64url = (value: unknown): string =>
    Buffer.from(JSON.stringify(value)).toString('base64url');

const readJson = async (response: Response): Promise<Record<string, unknown>> => {
    const body: unknown = await response.json().catch(() => null);
    return body && typeof body === 'object' ? body as Record<string, unknown> : {};
};

const retryAfterSeconds = (response: Response): number | undefined => {
    const value = response.headers.get('retry-after')?.trim();
    if (!value) return undefined;
    const seconds = /^\d+$/u.test(value) ? Number(value)
        : Math.ceil((Date.parse(value) - Date.now()) / 1_000);
    return seconds > 0 ? Math.min(seconds, MAX_RETRY_AFTER_SECONDS) : undefined;
};

const failedRequest = (error: unknown, step: 'fcm' | 'fcm-oauth'): DeliveryProviderResult => ({
    accepted: false,
    retryable: true,
    errorCode: error instanceof Error && error.name === 'TimeoutError' ? `${step}-timeout` : `${step}-network`,
});

const credentialsRefused = (): DeliveryProviderResult => ({
    accepted: false,
    retryable: true,
    pauseSeconds: DEFAULT_RETRY_SECONDS,
    errorCode: 'fcm-setup-credentials',
});

/** Sends to Android phones with the FCM HTTP v1 API and a Google service account. */
export class FcmSender implements PhoneSender {
    // Private fields stay out of util.inspect and JSON.
    readonly #projectId: string;
    readonly #clientEmail: string;
    readonly #privateKey: KeyObject;
    readonly #tokenUrl: string;
    readonly #sendUrl: string;
    #access?: { token: string; renewAt: number };

    constructor(
        credentials: { projectId: string; clientEmail: string; privateKey: string },
        testOrigin?: string,
    ) {
        if (testOrigin && process.env['NODE_ENV'] === 'production') {
            throw new Error('A test FCM endpoint is not allowed in production.');
        }
        this.#projectId = credentials.projectId;
        this.#clientEmail = credentials.clientEmail;
        let key: KeyObject | undefined;
        try { key = createPrivateKey(credentials.privateKey); } catch { /* The cause can quote the key. */ }
        if (key?.asymmetricKeyType !== 'rsa') {
            throw new Error('NOTIFICATION_FCM_PRIVATE_KEY is not a valid RSA private key.');
        }
        this.#privateKey = key;
        this.#tokenUrl = testOrigin ? `${testOrigin}/token` : OAUTH_TOKEN_URL;
        this.#sendUrl = `${testOrigin ?? FCM_ORIGIN}/v1/projects/${this.#projectId}/messages:send`;
    }

    async send(message: PhoneMessage): Promise<DeliveryProviderResult> {
        for (let renewed = false; ; renewed = true) {
            const refused = await this.#ensureAccess();
            if (refused) return refused;
            // Read last: the phone may have signed out while Google answered.
            const phoneToken = await message.currentToken();
            if (!phoneToken) return { accepted: false, skipped: true, errorCode: 'target-ineligible' };
            let response: Response;
            let body: Record<string, unknown>;
            try {
                response = await fetch(this.#sendUrl, {
                    method: 'POST',
                    redirect: 'error',
                    headers: {
                        authorization: `Bearer ${this.#access!.token}`,
                        'content-type': 'application/json',
                    },
                    body: JSON.stringify({ message: {
                        token: phoneToken,
                        notification: { title: message.title, body: message.body },
                        data: { notificationId: message.notificationId, type: message.type },
                        android: {
                            priority: 'HIGH',
                            ttl: `${message.ttlSeconds}s`,
                            // A repeat after a lost answer replaces the first one. FCM ignores
                            // collapse_key for messages that it displays itself.
                            notification: { tag: message.notificationId },
                        },
                    } }),
                    signal: AbortSignal.timeout(TIMEOUT_MS),
                });
                body = await readJson(response);
            } catch (error) {
                return failedRequest(error, 'fcm');
            }
            if (response.status !== 401) return this.#result(response, body);
            this.#access = undefined;
            if (renewed) return credentialsRefused();
        }
    }

    async #ensureAccess(): Promise<DeliveryProviderResult | undefined> {
        if (this.#access && Date.now() < this.#access.renewAt) return undefined;
        const issuedAt = Math.floor(Date.now() / 1_000);
        const unsigned = `${base64url({ alg: 'RS256', typ: 'JWT' })}.${base64url({
            iss: this.#clientEmail, scope: SCOPE, aud: OAUTH_TOKEN_URL, iat: issuedAt, exp: issuedAt + 3_600,
        })}`;
        const signature = sign('sha256', Buffer.from(unsigned), this.#privateKey).toString('base64url');
        let response: Response;
        let body: Record<string, unknown>;
        try {
            response = await fetch(this.#tokenUrl, {
                method: 'POST',
                redirect: 'error',
                body: new URLSearchParams({
                    grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
                    assertion: `${unsigned}.${signature}`,
                }),
                signal: AbortSignal.timeout(TIMEOUT_MS),
            });
            body = await readJson(response);
        } catch (error) {
            return failedRequest(error, 'fcm-oauth');
        }
        if (response.status === 429 || response.status >= 500) {
            const wait = retryAfterSeconds(response);
            return {
                accepted: false, retryable: true, errorCode: `fcm-oauth-http-${response.status}`,
                retryAfterSeconds: wait, pauseSeconds: wait ?? DEFAULT_RETRY_SECONDS,
            };
        }
        const { access_token: token, expires_in: lifetime } = body;
        if (!response.ok || typeof token !== 'string' || !token || typeof lifetime !== 'number') {
            return credentialsRefused();
        }
        this.#access = { token, renewAt: Date.now() + lifetime * 1_000 - ACCESS_TOKEN_MARGIN_MS };
        return undefined;
    }

    /** Uses fixed codes only: Google's messages can repeat what was sent. */
    #result(response: Response, body: Record<string, unknown>): DeliveryProviderResult {
        const { status } = response;
        if (response.ok) {
            const name = body['name'];
            return { accepted: true, providerMessageId: typeof name === 'string' ? name.slice(0, 512) : undefined };
        }
        const error = body['error'] as { details?: unknown } | undefined;
        const details: unknown[] = Array.isArray(error?.details) ? error.details : [];
        const code = details
            .map(detail => (detail as { errorCode?: unknown } | null)?.errorCode)
            .find(value => typeof value === 'string');
        // Only this answer says that the token itself is gone. INVALID_ARGUMENT can also mean
        // that our payload is wrong, and a wrong project gives 403 or a 404 without the code.
        if (status === 404 && code === 'UNREGISTERED') {
            return { accepted: false, invalidTarget: true, errorCode: 'fcm-unregistered' };
        }
        if (status === 408 || status === 429 || status >= 500) {
            const wait = retryAfterSeconds(response);
            return {
                accepted: false, retryable: true, errorCode: `fcm-http-${status}`,
                retryAfterSeconds: wait ?? (status === 429 ? DEFAULT_RETRY_SECONDS : undefined),
                pauseSeconds: wait,
            };
        }
        return {
            accepted: false,
            retryable: false,
            errorCode: status === 403
                ? code === 'SENDER_ID_MISMATCH' ? 'fcm-setup-sender-mismatch' : 'fcm-setup-permission'
                : status === 404 ? 'fcm-setup-not-found' : `fcm-http-${status}`,
        };
    }
}
