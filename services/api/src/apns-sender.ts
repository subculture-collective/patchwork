import { createPrivateKey, sign, type KeyObject } from 'node:crypto';
import { connect, constants, type ClientHttp2Session, type IncomingHttpHeaders, type IncomingHttpStatusHeader } from 'node:http2';
import type { DeliveryProviderResult, PhoneMessage, PhoneSender } from './durable-notification-service.js';

// Fixed here, so no setting can send phone tokens or provider tokens elsewhere.
const APNS_ORIGINS = {
    sandbox: 'https://api.sandbox.push.apple.com',
    production: 'https://api.push.apple.com',
} as const;
export type ApnsEnvironment = keyof typeof APNS_ORIGINS;

const TIMEOUT_MS = 10_000;
const MAX_ANSWER_LENGTH = 16_384;
/** Apple wants a new provider token at least every 60 minutes and at most every 20. */
const PROVIDER_TOKEN_MAX_AGE_MS = 50 * 60_000;
const PROVIDER_TOKEN_MIN_AGE_MS = 20 * 60_000;
/** Apple asks for 15 minutes before a retry after a server error. */
const SERVER_ERROR_RETRY_SECONDS = 15 * 60;
const TOPIC_REASONS = new Set(['DeviceTokenNotForTopic', 'TopicDisallowed', 'MissingTopic', 'BadTopic']);
const CREDENTIAL_REASONS = new Set(['ExpiredProviderToken', 'InvalidProviderToken', 'MissingProviderToken']);

interface Answer { status: number; id?: string; reason?: string; timestamp?: number }
class ApnsTimeout extends Error {}

const base64url = (value: unknown): string =>
    Buffer.from(JSON.stringify(value)).toString('base64url');

const failedRequest = (error: unknown): DeliveryProviderResult => ({
    accepted: false, retryable: true, errorCode: error instanceof ApnsTimeout ? 'apns-timeout' : 'apns-network',
});

const parseAnswer = (headers: IncomingHttpHeaders & IncomingHttpStatusHeader, text: string): Answer => {
    let body: unknown;
    try { body = JSON.parse(text); } catch { /* A success has no body. */ }
    const { reason, timestamp } = (body ?? {}) as { reason?: unknown; timestamp?: unknown };
    const id = headers['apns-id'];
    return {
        status: headers[':status'] ?? 0,
        id: typeof id === 'string' ? id.slice(0, 512) : undefined,
        reason: typeof reason === 'string' ? reason : undefined,
        timestamp: typeof timestamp === 'number' ? timestamp : undefined,
    };
};

/** Sends to iPhones in one APNs environment over one reused HTTP/2 connection. */
export class ApnsSender implements PhoneSender {
    // Private fields stay out of util.inspect and JSON.
    readonly #keyId: string;
    readonly #teamId: string;
    readonly #topic: string;
    readonly #privateKey: KeyObject;
    readonly #origin: string;
    #providerToken?: { value: string; issuedAt: number };
    #session?: ClientHttp2Session;
    #closed = false;

    constructor(
        settings: { keyId: string; teamId: string; privateKey: string; topic: string; environment: ApnsEnvironment },
        testOrigin?: string,
    ) {
        if (testOrigin && process.env['NODE_ENV'] === 'production') {
            throw new Error('A test APNs endpoint is not allowed in production.');
        }
        this.#keyId = settings.keyId;
        this.#teamId = settings.teamId;
        this.#topic = settings.topic;
        let key: KeyObject | undefined;
        try { key = createPrivateKey(settings.privateKey); } catch { /* The cause can quote the key. */ }
        if (key?.asymmetricKeyType !== 'ec' || key.asymmetricKeyDetails?.namedCurve !== 'prime256v1') {
            throw new Error('NOTIFICATION_APNS_PRIVATE_KEY is not a valid P-256 private key.');
        }
        this.#privateKey = key;
        this.#origin = testOrigin ?? APNS_ORIGINS[settings.environment];
    }

    /** Lets a request in progress finish, then closes the connection. */
    close(): void {
        this.#closed = true;
        this.#session?.close();
    }

    async send(message: PhoneMessage): Promise<DeliveryProviderResult> {
        try {
            for (let renewed = false; ; renewed = true) {
                let session: ClientHttp2Session;
                try { session = await this.#connect(); } catch (error) { return failedRequest(error); }
                // Read last: the phone may have signed out while the connection opened.
                const phoneToken = await message.currentToken();
                if (!phoneToken) return { accepted: false, skipped: true, errorCode: 'target-ineligible' };
                let answer: Answer;
                try { answer = await this.#request(session, phoneToken, message); } catch (error) {
                    return failedRequest(error);
                }
                const canRenew = Date.now() - (this.#providerToken?.issuedAt ?? 0) >= PROVIDER_TOKEN_MIN_AGE_MS;
                if (answer.reason !== 'ExpiredProviderToken' || renewed || !canRenew) return this.#result(answer);
                this.#providerToken = undefined;
            }
        } finally {
            if (this.#closed) this.#session?.close();
        }
    }

    #authorization(): string {
        if (!this.#providerToken || Date.now() - this.#providerToken.issuedAt >= PROVIDER_TOKEN_MAX_AGE_MS) {
            const issuedAt = Date.now();
            const unsigned = `${base64url({ alg: 'ES256', kid: this.#keyId })}.${base64url({
                iss: this.#teamId, iat: Math.floor(issuedAt / 1_000),
            })}`;
            const signature = sign('sha256', Buffer.from(unsigned), {
                key: this.#privateKey, dsaEncoding: 'ieee-p1363',
            }).toString('base64url');
            this.#providerToken = { value: `${unsigned}.${signature}`, issuedAt };
        }
        return `bearer ${this.#providerToken.value}`;
    }

    async #connect(): Promise<ClientHttp2Session> {
        if (this.#session && !this.#session.closed && !this.#session.destroyed) return this.#session;
        const session = connect(this.#origin);
        const forget = () => { if (this.#session === session) this.#session = undefined; };
        // Without a listener, an error on an idle connection would end the process.
        session.on('error', forget);
        session.on('close', forget);
        // Apple is closing this connection. The next message opens a new one.
        session.on('goaway', () => { forget(); session.close(); });
        await new Promise<void>((resolve, reject) => {
            const timer = setTimeout(() => {
                reject(new ApnsTimeout());
                session.destroy();
            }, TIMEOUT_MS);
            const settle = (finish: () => void) => () => { clearTimeout(timer); finish(); };
            session.once('connect', settle(resolve));
            session.once('error', settle(() => reject(new Error('APNs connection failed.'))));
            session.once('close', settle(() => reject(new Error('APNs connection closed.'))));
        });
        // An idle connection must not keep the process running.
        session.unref();
        this.#session = session;
        return session;
    }

    #request(session: ClientHttp2Session, phoneToken: string, message: PhoneMessage): Promise<Answer> {
        return new Promise<Answer>((resolve, reject) => {
            const stream = session.request({
                ':method': 'POST',
                ':path': `/3/device/${phoneToken}`,
                authorization: this.#authorization(),
                'content-type': 'application/json',
                'apns-topic': this.#topic,
                'apns-push-type': 'alert',
                'apns-priority': '10',
                'apns-expiration': String(Math.floor(Date.now() / 1_000) + message.ttlSeconds),
                'apns-id': message.deliveryId,
                // A repeat after a lost answer replaces the first one.
                'apns-collapse-id': message.notificationId,
            });
            const timer = setTimeout(() => {
                reject(new ApnsTimeout());
                stream.close(constants.NGHTTP2_CANCEL);
                // The connection may be dead without a close, so the next message needs a new one.
                session.destroy();
            }, TIMEOUT_MS);
            let headers: IncomingHttpHeaders & IncomingHttpStatusHeader | undefined;
            let text = '';
            stream.setEncoding('utf8');
            stream.on('response', received => { headers = received; });
            stream.on('data', (chunk: string) => { if (text.length < MAX_ANSWER_LENGTH) text += chunk; });
            stream.on('error', () => { /* 'close' follows and settles the request. */ });
            stream.on('close', () => {
                clearTimeout(timer);
                if (headers && stream.rstCode === constants.NGHTTP2_NO_ERROR) resolve(parseAnswer(headers, text));
                else reject(new Error('APNs closed the stream without an answer.'));
            });
            stream.end(JSON.stringify({
                aps: { alert: { title: message.title, body: message.body } },
                notificationId: message.notificationId,
                type: message.type,
            }));
        });
    }

    /** Uses fixed codes only, never text from the answer. */
    #result({ status, id, reason, timestamp }: Answer): DeliveryProviderResult {
        if (status === 200) return { accepted: true, providerMessageId: id };
        // Only 410 says that the token itself is gone. A wrong environment or topic in our
        // settings gives BadDeviceToken or DeviceTokenNotForTopic for every phone.
        if (status === 410) {
            return {
                accepted: false, invalidTarget: true, errorCode: 'apns-unregistered',
                invalidSince: timestamp === undefined ? undefined : new Date(timestamp),
            };
        }
        if (status === 403 && reason && CREDENTIAL_REASONS.has(reason)) {
            // Apple asks for a new connection after it refused a provider token.
            this.#session?.close();
            return { accepted: false, retryable: true, pauseSeconds: 60, errorCode: 'apns-setup-credentials' };
        }
        if (status === 429) {
            return reason === 'TooManyProviderTokenUpdates'
                ? { accepted: false, retryable: true, pauseSeconds: 20 * 60, errorCode: 'apns-setup-token-updates' }
                : { accepted: false, retryable: true, retryAfterSeconds: 60, errorCode: 'apns-http-429' };
        }
        if (status >= 500) {
            return {
                accepted: false, retryable: true, retryAfterSeconds: SERVER_ERROR_RETRY_SECONDS,
                errorCode: `apns-http-${status}`,
            };
        }
        return {
            accepted: false,
            retryable: false,
            errorCode: status === 403 ? 'apns-setup-forbidden'
                : reason === 'BadDeviceToken' ? 'apns-setup-bad-device-token'
                : reason && TOPIC_REASONS.has(reason) ? 'apns-setup-topic' : `apns-http-${status}`,
        };
    }
}
