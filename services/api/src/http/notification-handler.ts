import { IdempotencyError, type PostgresIdempotencyExecutor } from './idempotency-store.js';
import { idempotencyKeyFromRequest } from './idempotent-request.js';
import { randomUUID, timingSafeEqual } from 'node:crypto';
import type { IncomingMessage, ServerResponse } from 'node:http';
import type { DurableNotificationService } from '../durable-notification-service.js';
import {
    nativeInstallationRegistrationSchema,
    nativeInstallationRemovalSchema,
} from '@patchwork/shared';
import {
    installationSessionHash,
    registerInstallation,
    removeInstallations,
} from '../native-installations.js';
import type { AuthenticatedRequest } from './authenticated-request.js';
import { readJsonBody } from './json-body.js';
import {
    PublicHttpError,
    writeJsonResponse,
    writePublicError,
} from './error-response.js';

const authenticatedRoutes = new Map<string, readonly string[]>([
    ['/notifications', ['GET']],
    ['/notifications/read', ['POST']],
    ['/notifications/read-all', ['POST']],
    ['/notifications/archive', ['POST']],
    ['/notifications/channels', ['GET']],
    ['/notifications/email', ['POST', 'DELETE']],
    ['/notifications/email/confirm', ['POST']],
    ['/notifications/push', ['POST', 'DELETE']],
    ['/notifications/installations', ['POST', 'DELETE']],
]);
const providerFeedbackPath = '/internal/notifications/provider-feedback';
const notificationIdPattern =
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/iu;

export const isNotificationRoute = (
    request: IncomingMessage,
    requestUrl: URL,
): boolean =>
    authenticatedRoutes
        .get(requestUrl.pathname)
        ?.includes(request.method ?? '') ??
    (requestUrl.pathname === providerFeedbackPath &&
        request.method === 'POST');

const readString = (
    body: Record<string, unknown>,
    key: string,
): string => typeof body[key] === 'string' ? body[key].trim() : '';

const requireRecord = (value: unknown): Record<string, unknown> => {
    if (!value || typeof value !== 'object' || Array.isArray(value)) {
        throw new PublicHttpError(
            400,
            'INVALID_NOTIFICATION_REQUEST',
            'The notification request body must be an object.',
        );
    }
    return value as Record<string, unknown>;
};

const parseInstallation = <T>(
    schema: { safeParse(value: unknown): { success: true; data: T } | { success: false } },
    body: unknown,
): T => {
    const parsed = schema.safeParse(body);
    if (!parsed.success) {
        // The rejected value may be a device token, so it is not described.
        throw new PublicHttpError(
            400, 'INVALID_INSTALLATION', 'The notification installation is invalid.',
        );
    }
    return parsed.data;
};

const secureTokenEqual = (provided: string, expected: string): boolean => {
    const left = Buffer.from(provided);
    const right = Buffer.from(expected);
    return left.length === right.length && timingSafeEqual(left, right);
};

const mapServiceError = (error: unknown): PublicHttpError | unknown => {
    if (!(error instanceof Error)) return error;
    const mapping: Record<
        string,
        { status: number; message: string }
    > = {
        INVALID_NOTIFICATION_FILTER: {
            status: 400,
            message: 'The notification filter is invalid.',
        },
        INVALID_NOTIFICATION_TYPE: {
            status: 400,
            message: 'The notification type is invalid.',
        },
        INVALID_NOTIFICATION_CURSOR: {
            status: 400,
            message: 'The notification cursor is invalid.',
        },
        INVALID_NOTIFICATION_EMAIL: {
            status: 400,
            message: 'The notification email address is invalid.',
        },
        NOTIFICATION_EMAIL_ALREADY_REGISTERED: {
            status: 409,
            message:
                'That notification email is already registered to another account.',
        },
        EMAIL_DELIVERY_UNAVAILABLE: {
            status: 503,
            message: 'Email notifications are unavailable.',
        },
        EMAIL_VERIFICATION_DELIVERY_FAILED: {
            status: 502,
            message: 'The confirmation email could not be accepted.',
        },
        PUSH_DELIVERY_UNAVAILABLE: {
            status: 503,
            message: 'Browser push is unavailable.',
        },
        INVALID_PUSH_SUBSCRIPTION: {
            status: 400,
            message: 'The push subscription is invalid.',
        },
        PUSH_OPT_IN_REQUIRED: {
            status: 409,
            message:
                'Enable browser push in notification preferences before subscribing.',
        },
        PUSH_SUBSCRIPTION_OWNERSHIP_CONFLICT: {
            status: 409,
            message:
                'That browser push subscription belongs to another account.',
        },
    };
    const mapped = mapping[error.message];
    if (!mapped && !error.message.startsWith('email-')) return error;
    return new PublicHttpError(
        mapped?.status ?? 502,
        error.message.toUpperCase().replaceAll('-', '_'),
        mapped?.message ?? 'The email provider rejected the request.',
    );
};

export const createNotificationHandler = (dependencies: {
    executor: Pick<PostgresIdempotencyExecutor, 'execute'> | undefined;
    service: DurableNotificationService;
    authenticate(
        request: IncomingMessage,
    ): Promise<AuthenticatedRequest>;
    providerFeedbackToken?: string;
    emailProviderKind?: 'http' | 'brevo';
}) => (
    request: IncomingMessage,
    response: ServerResponse,
    requestUrl: URL,
): boolean => {
    if (!isNotificationRoute(request, requestUrl)) return false;
    void (async () => {
        try {
            response.setHeader('cache-control', 'no-store');
            if (requestUrl.pathname === providerFeedbackPath) {
                const authorization = request.headers.authorization ?? '';
                const token =
                    authorization.startsWith('Bearer ') ?
                        authorization.slice(7)
                    :   '';
                if (
                    !dependencies.providerFeedbackToken ||
                    !secureTokenEqual(
                        token,
                        dependencies.providerFeedbackToken,
                    )
                ) {
                    throw new PublicHttpError(
                        401,
                        'INVALID_PROVIDER_FEEDBACK_TOKEN',
                        'Provider feedback authentication failed.',
                    );
                }
                const body = requireRecord(await readJsonBody(request));
                if (dependencies.emailProviderKind === 'brevo' && !body['channel']) {
                    // Brevo sends account-wide events to each transactional webhook.
                    let tags: unknown = body['tags'] ?? body['tag'];
                    if (typeof tags === 'string') {
                        try { tags = JSON.parse(tags); } catch { tags = [tags]; }
                    }
                    if (Array.isArray(tags) && tags.length > 0 && !tags.includes('patchwork')) {
                        writeJsonResponse(response, 202, { accepted: true });
                        return;
                    }
                    const mapped: Record<string, 'delivered' | 'bounced' | 'invalid'> = {
                        delivered: 'delivered', hard_bounce: 'bounced', hardBounce: 'bounced',
                        invalid: 'invalid', blocked: 'invalid', spam: 'invalid', unsubscribed: 'invalid',
                    };
                    const event = mapped[readString(body, 'event')];
                    if (!event) {
                        writeJsonResponse(response, 202, { accepted: true });
                        return;
                    }
                    const messageId = readString(body, 'message-id').replace(/^<|>$/g, '');
                    if (!messageId || messageId.length > 512 || /[\r\n]/u.test(messageId)) {
                        throw new PublicHttpError(400, 'INVALID_PROVIDER_FEEDBACK', 'The provider feedback payload is invalid.');
                    }
                    let accepted: boolean;
                    try {
                        accepted = await dependencies.service.recordProviderFeedback({
                            channel: 'email', providerMessageId: messageId, event,
                        });
                    } catch {
                        writeJsonResponse(response, 429, { accepted: false });
                        return;
                    }
                    // Brevo retries 429, but discards other 4xx and 5xx responses.
                    writeJsonResponse(response, accepted ? 202 : 429, { accepted });
                    return;
                }
                const channel = readString(body, 'channel');
                const providerMessageId = readString(
                    body,
                    'providerMessageId',
                );
                const event = readString(body, 'event');
                if (
                    !['email', 'push'].includes(channel) ||
                    !['delivered', 'bounced', 'invalid'].includes(event) ||
                    !providerMessageId
                ) {
                    throw new PublicHttpError(
                        400,
                        'INVALID_PROVIDER_FEEDBACK',
                        'The provider feedback payload is invalid.',
                    );
                }
                const accepted =
                    await dependencies.service.recordProviderFeedback({
                        channel: channel as 'email' | 'push',
                        providerMessageId,
                        event: event as 'delivered' | 'bounced' | 'invalid',
                    });
                writeJsonResponse(response, accepted ? 202 : 404, {
                    accepted,
                });
                return;
            }

            const authenticated = await dependencies.authenticate(request);
            const actorDid = authenticated.principal.did;
            if (request.method === 'GET') {
                if (requestUrl.pathname === '/notifications/channels') {
                    writeJsonResponse(
                        response,
                        200,
                        await dependencies.service.getChannelState(actorDid),
                    );
                    return;
                }
                const rawLimit = requestUrl.searchParams.get('limit');
                writeJsonResponse(
                    response,
                    200,
                    await dependencies.service.list(actorDid, {
                        filter:
                            requestUrl.searchParams.get('filter') ?? undefined,
                        type:
                            requestUrl.searchParams.get('type') ?? undefined,
                        cursor:
                            requestUrl.searchParams.get('cursor') ?? undefined,
                        limit:
                            rawLimit === null ?
                                undefined
                            :   Number.parseInt(rawLimit, 10),
                    }),
                );
                return;
            }

            const body = requireRecord(await readJsonBody(request));
            if (requestUrl.pathname === '/notifications/read') {
                const notificationId = readString(body, 'notificationId');
                if (!notificationIdPattern.test(notificationId)) {
                    throw new PublicHttpError(
                        400,
                        'INVALID_NOTIFICATION_ID',
                        'The notification identifier is invalid.',
                    );
                }
                const updated =
                    await dependencies.service.markRead(
                        actorDid,
                        notificationId,
                        body['read'] !== false,
                    );
                if (!updated) {
                    throw new PublicHttpError(
                        404,
                        'NOTIFICATION_NOT_FOUND',
                        'The notification was not found.',
                    );
                }
                writeJsonResponse(response, 200, { updated: true });
                return;
            }
            if (requestUrl.pathname === '/notifications/read-all') {
                writeJsonResponse(response, 200, {
                    updated:
                        await dependencies.service.markAllRead(actorDid),
                });
                return;
            }
            if (requestUrl.pathname === '/notifications/archive') {
                const notificationId = readString(body, 'notificationId');
                if (!notificationIdPattern.test(notificationId)) {
                    throw new PublicHttpError(
                        400,
                        'INVALID_NOTIFICATION_ID',
                        'The notification identifier is invalid.',
                    );
                }
                const archived =
                    await dependencies.service.archive(
                        actorDid,
                        notificationId,
                    );
                if (!archived) {
                    throw new PublicHttpError(
                        404,
                        'NOTIFICATION_NOT_FOUND',
                        'The notification was not found.',
                    );
                }
                writeJsonResponse(response, 200, { archived: true });
                return;
            }
            const pathname = requestUrl.pathname;
            if (pathname === '/notifications/email' && request.method === 'POST') {
                const result = await dependencies.service.requestEmailVerification(
                    actorDid, readString(body, 'email'),
                );
                writeJsonResponse(response, 202, result);
                return;
            }
            if (!dependencies.executor) {
                throw new PublicHttpError(503, 'IDEMPOTENCY_STORE_UNAVAILABLE', 'Durable command processing is unavailable.');
            }
            const method = request.method ?? 'POST';
            const idempotencyKey = request.headers['idempotency-key'] === undefined
                ? randomUUID() : idempotencyKeyFromRequest(request);
            const installations = pathname === '/notifications/installations';
            const registration = installations && method === 'POST'
                ? parseInstallation(nativeInstallationRegistrationSchema, body) : undefined;
            const deliveryAvailable = registration !== undefined && dependencies.service.deliversToPhone(
                registration.platform, registration.platform === 'apns' ? registration.environment : undefined);
            const removal = installations && method === 'DELETE'
                ? parseInstallation(nativeInstallationRemovalSchema, body) : undefined;
            const result = await dependencies.executor.execute({
                actorDid, method, pathname, idempotencyKey,
                // A registration ends with its session, so a later session must not
                // replay the earlier session's stored success.
                body: installations
                    ? { ...body, session: installationSessionHash(authenticated.sessionToken) }
                    : body,
            }, async client => {
                if (registration) {
                    return { statusCode: 201, body: await registerInstallation(
                        client, actorDid, authenticated.sessionToken, registration, new Date(),
                        deliveryAvailable,
                    ) };
                }
                if (removal) {
                    return { statusCode: 200, body: { revoked: await removeInstallations(
                        client, actorDid, removal.installationId,
                    ) } };
                }
                const service = dependencies.service;
                if (pathname === '/notifications/email') {
                    const disabled = await service.disableEmail(actorDid, client);
                    return { statusCode: 200, body: { disabled } };
                }
                if (pathname === '/notifications/email/confirm') {
                    const confirmed = await service.confirmEmail(
                        actorDid, readString(body, 'token'), new Date(), client,
                    );
                    if (!confirmed) {
                        throw new PublicHttpError(400, 'EMAIL_CONFIRMATION_INVALID',
                            'The email confirmation is invalid or expired.');
                    }
                    return { statusCode: 200, body: { confirmed } };
                }
                const endpoint = readString(body, 'endpoint');
                if (method === 'DELETE') {
                    const revoked = await service.revokePush(actorDid, endpoint || undefined, client);
                    return { statusCode: 200, body: { revoked } };
                }
                const keys = requireRecord(body['keys']);
                const subscription = await service.registerPush(actorDid, {
                    endpoint,
                    p256dh: readString(keys, 'p256dh'),
                    auth: readString(keys, 'auth'),
                    userAgent: request.headers['user-agent'],
                }, new Date(), client);
                return { statusCode: 201, body: subscription };
            });
            writeJsonResponse(response, result.statusCode, result.body);
        } catch (error) {
            if (error instanceof IdempotencyError) {
                writePublicError(response, new PublicHttpError(409, error.code,
                    'The idempotency key was already used for another command.'));
                return;
            }
            writePublicError(response, mapServiceError(error));
        }
    })();
    return true;
};
