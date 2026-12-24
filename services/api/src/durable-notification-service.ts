import { createHash, randomBytes } from 'node:crypto';
import type { Pool, PoolClient } from 'pg';
import webpush from 'web-push';
import {
    NOTIFICATION_FILTERS,
    NOTIFICATION_TYPES,
    type Notification,
    type NotificationFilter,
    type NotificationPriority,
    type NotificationType,
} from '@patchwork/shared';

const MAX_PAGE_SIZE = 100;
const DEFAULT_PAGE_SIZE = 20;
const MAX_DELIVERY_ATTEMPTS = 5;
const DELIVERY_LOCK_TIMEOUT_MS = 5 * 60_000;
/** How long Google or Apple keeps trying to reach a phone that is offline. */
const PHONE_MESSAGE_TTL_SECONDS = 60 * 60;
const EMAIL_VERIFICATION_TTL_MS = 30 * 60_000;
const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/u;
const UUID_PATTERN =
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/iu;
const FORBIDDEN_PAYLOAD_KEY =
    /^(?:message|conversation|password|accessJwt|refreshJwt|access_token|refresh_token|exactLatitude|exactLongitude|latitude|longitude|streetAddress|contactEmail|contactPhone|privateNotes|reason|details)$/iu;

const iso = (value: Date | string): string =>
    value instanceof Date ? value.toISOString() : new Date(value).toISOString();

const tokenHash = (value: string): string =>
    createHash('sha256').update(value, 'utf8').digest('hex');

const safeMetadata = (value: unknown): value is Record<string, unknown> => {
    if (!value || typeof value !== 'object' || Array.isArray(value))
        return false;
    const visit = (candidate: unknown): boolean => {
        if (Array.isArray(candidate)) return candidate.every(visit);
        if (!candidate || typeof candidate !== 'object') return true;
        return Object.entries(candidate).every(
            ([key, nested]) =>
                !FORBIDDEN_PAYLOAD_KEY.test(key) && visit(nested),
        );
    };
    return visit(value);
};

const notificationFilters = new Set<string>(NOTIFICATION_FILTERS);
const notificationTypes = new Set<string>(NOTIFICATION_TYPES);

interface NotificationRow {
    notification_id: string;
    recipient_did: string;
    notification_type: NotificationType;
    template_version: string;
    title: string;
    body: string;
    priority: NotificationPriority;
    action_url: string;
    metadata: Record<string, unknown>;
    deduplication_key: string;
    occurred_at: Date | string;
    updated_at: Date | string;
    read_at: Date | string | null;
    archived_at: Date | string | null;
    language?: string;
}

interface DeliveryRow {
    target_version: string | null;
    eligible: boolean;
    delivery_id: string;
    notification_id: string;
    channel: 'email' | 'push' | PhoneChannel;
    target_id: string;
    provider_idempotency_key: string;
    attempt_count: number;
    created_at: Date | string;
    title: string;
    body: string;
    action_url: string;
    email_address: string | null;
    endpoint: string | null;
    p256dh: string | null;
    auth_secret: string | null;
    language: 'en' | 'es';
    notification_type: NotificationType;
}

type NotificationCopy = Readonly<{ title: string; body: string }>;

const spanishNotificationCopy: Readonly<
    Partial<Record<NotificationType, NotificationCopy>>
> = {
    offer_received: {
        title: 'Nueva oferta',
        body: 'Alguien se ofreció a ayudar con tu solicitud.',
    },
    offer_accepted: {
        title: 'Oferta aceptada',
        body: 'Tu oferta fue aceptada. Abre la coordinación para ver los siguientes pasos.',
    },
    offer_declined: {
        title: 'Oferta rechazada',
        body: 'Tu oferta fue rechazada.',
    },
    offer_expired: {
        title: 'Oferta vencida',
        body: 'Tu oferta venció antes de ser aceptada.',
    },
    connection_started: {
        title: 'Conexión iniciada',
        body: 'Tu conexión de ayuda mutua está lista para coordinar.',
    },
    connection_completed: {
        title: 'Entrega completada',
        body: 'La entrega de ayuda mutua se marcó como completada.',
    },
    connection_cancelled: {
        title: 'Conexión cerrada',
        body: 'La conexión de ayuda mutua ya no está activa.',
    },
    lifecycle_changed: {
        title: 'Estado de solicitud actualizado',
        body: 'Tu solicitud pasó a un nuevo estado del ciclo de vida.',
    },
    verification_submitted: {
        title: 'Verificación enviada',
        body: 'Recibimos tu solicitud privada de verificación.',
    },
    verification_decided: {
        title: 'Verificación actualizada',
        body: 'Moderación actualizó tu solicitud de verificación.',
    },
    appeal_submitted: {
        title: 'Apelación recibida',
        body: 'Tu apelación de verificación espera revisión.',
    },
    appeal_decided: {
        title: 'Apelación resuelta',
        body: 'Moderación resolvió tu apelación de verificación.',
    },
    account_expiry: {
        title: 'Verificación vencida',
        body: 'Tu verificación venció y puede renovarse.',
    },
    moderation_action: {
        title: 'Estado de denuncia actualizado',
        body: 'Moderación actualizó el estado de tu denuncia.',
    },
    attachment_action: {
        title: 'Adjunto privado revisado',
        body: 'Moderación actualizó uno de tus adjuntos privados.',
    },
    organization_action: {
        title: 'Reconfirmación de recurso pendiente',
        body: 'Un recurso bajo gestión requiere reconfirmación.',
    },
    request_created: {
        title: 'Solicitud creada',
        body: 'Tu solicitud de ayuda se creó correctamente.',
    },
    request_assigned: {
        title: 'Solicitud asignada',
        body: 'Una solicitud de ayuda fue asignada para coordinación.',
    },
    assignment_accepted: {
        title: 'Asignación aceptada',
        body: 'La asignación de ayuda fue aceptada.',
    },
    assignment_declined: {
        title: 'Asignación rechazada',
        body: 'La asignación de ayuda fue rechazada.',
    },
    handoff_completed: {
        title: 'Entrega completada',
        body: 'La entrega de ayuda se marcó como completada.',
    },
    message_received: {
        title: 'Mensaje nuevo',
        body: 'Tienes un mensaje nuevo en Patchwork.',
    },
    feedback_requested: {
        title: 'Comentarios solicitados',
        body: 'Puedes registrar comentarios estructurados sobre una entrega completada.',
    },
    shift_reminder: {
        title: 'Recordatorio de turno',
        body: 'Un turno programado comienza pronto.',
    },
    shift_conflict: {
        title: 'Conflicto de turno',
        body: 'Revisa un conflicto en tu turno programado.',
    },
    shift_no_show: {
        title: 'Turno sin asistencia',
        body: 'Un turno programado requiere revisión.',
    },
    saved_discovery_changed: { title: 'Tus elementos guardados tienen novedades', body: 'Abre Mi actividad para revisar los cambios en tus elementos guardados.' },
    system_announcement: {
        title: 'Anuncio de Patchwork',
        body: 'Hay una actualización del servicio disponible.',
    },
    schedule_proposed: {
        title: 'Agenda de coordinación actualizada',
        body: 'Abre tu conexión para revisar el estado de la agenda.',
    },
    schedule_changed: {
        title: 'Agenda de coordinación actualizada',
        body: 'Abre tu conexión para revisar el estado de la agenda.',
    },
    schedule_confirmed: {
        title: 'Agenda de coordinación actualizada',
        body: 'Abre tu conexión para revisar el estado de la agenda.',
    },
    schedule_declined: {
        title: 'Agenda de coordinación actualizada',
        body: 'Abre tu conexión para revisar el estado de la agenda.',
    },
    schedule_cancelled: {
        title: 'Agenda de coordinación actualizada',
        body: 'Abre tu conexión para revisar el estado de la agenda.',
    },
    schedule_reminder: {
        title: 'Recordatorio de coordinación',
        body: 'Una ventana de coordinación confirmada comienza pronto.',
    },
    schedule_expired: {
        title: 'Ventana de coordinación vencida',
        body: 'Abre tu conexión para revisar el estado de la agenda.',
    },
    group_join_requested: { title: 'Nueva solicitud de ingreso', body: 'Abre Grupos para revisar una solicitud privada de ingreso.' },
    group_join_decided: { title: 'Solicitud de ingreso actualizada', body: 'Abre Grupos para ver la decisión sobre tu solicitud.' },
    support_receipt: {
        title: 'Recibimos tu donación',
        body: 'Gracias. Stripe te envía el recibo por correo. Consulta tus donaciones en Configuración.',
    },
    support_payment_failed: {
        title: 'No se pudo cobrar tu donación',
        body: 'Actualiza tu método de pago en Stripe desde Configuración para que tu donación continúe.',
    },
    support_subscription_ending: {
        title: 'Tu donación mensual va a terminar',
        body: 'Tu donación mensual no se renovará. Consulta los detalles en Configuración.',
    },
    support_recipient_paused: {
        title: 'Pausamos tu donación mensual',
        body: 'La organización ya no puede recibir donaciones por Patchwork. No se te cobrará mientras esté en pausa.',
    },
    group_invited: {
        title: 'Invitación a un grupo',
        body: 'Tienes una nueva invitación a un grupo.',
    },
    group_joined: {
        title: 'Una persona se unió a tu grupo',
        body: 'Abre el grupo para revisar sus miembros.',
    },
    group_removed: {
        title: 'Membresía de grupo finalizada',
        body: 'Ya no tienes acceso a este grupo.',
    },
    group_role_changed: {
        title: 'Rol de grupo actualizado',
        body: 'Abre el grupo para revisar tu rol actual.',
    },
    group_closed: {
        title: 'Grupo cerrado',
        body: 'Se cerró un grupo al que pertenecías.',
    },
};

/**
 * Asks on offers (#135) share the offer notification types, so their Spanish
 * copy is chosen by the English title the trigger wrote (migration 0047).
 */
const spanishCopyByEnglishTitle: Readonly<Record<string, NotificationCopy>> = {
    'Someone asked for your offer': {
        title: 'Alguien pidió lo que ofreciste',
        body: 'Una persona vecina pidió lo que ofreciste. Su identidad permanece privada hasta que aceptes.',
    },
    'Ask accepted': {
        title: 'Pedido aceptado',
        body: 'Tu pedido fue aceptado. Abre la coordinación para ver los siguientes pasos.',
    },
    'Ask declined': { title: 'Pedido rechazado', body: 'Tu pedido fue rechazado.' },
    'Ask closed': {
        title: 'Pedido cerrado',
        body: 'La persona que publicó aceptó a otra persona para esta oferta.',
    },
    'Ask expired': { title: 'Pedido vencido', body: 'Tu pedido venció antes de ser aceptado.' },
    'Offer closed': { title: 'Oferta cerrada', body: 'Esta solicitud ya no necesita tu oferta.' },
};

export const localizedNotificationCopy = (
    type: NotificationType,
    locale: string | null | undefined,
    fallback: NotificationCopy,
): NotificationCopy =>
    locale === 'es'
        ? (spanishCopyByEnglishTitle[fallback.title] ?? spanishNotificationCopy[type] ?? fallback)
        : fallback;

/**
 * What a phone may show, by the English title the outbox stores: the same words as browser
 * push. Browser push is encrypted for the browser, but Google and Apple can read this. So
 * the text comes from here, and text from the database is never sent. A title that is
 * missing here gives the general text.
 */
const phoneCopyByEnglishTitle: ReadonlyMap<string, string> = new Map([
    ['New offer', 'Someone offered to help with your request.'],
    ['Someone asked for your offer', 'A neighbor asked for what you offered. Their identity stays private until you accept.'],
    ['Offer accepted', 'Your offer was accepted. Open coordination for next steps.'],
    ['Ask accepted', 'Your ask was accepted. Open coordination for next steps.'],
    ['Offer declined', 'Your offer was declined.'],
    ['Ask declined', 'Your ask was declined.'],
    ['Offer closed', 'This request no longer needs your offer.'],
    ['Ask closed', 'The poster accepted someone else for this offer.'],
    ['Offer expired', 'Your offer expired before it was accepted.'],
    ['Ask expired', 'Your ask expired before it was accepted.'],
    ['Connection started', 'Your mutual-aid connection is ready for coordination.'],
    ['Handoff completed', 'The mutual-aid handoff was marked complete.'],
    ['Connection closed', 'The mutual-aid connection is no longer active.'],
    ['Request status updated', 'Your request moved to a new lifecycle state.'],
    ['Verification submitted', 'Your private verification application was received.'],
    ['Verification expired', 'Your verification expired and may be renewed.'],
    ['Verification updated', 'A moderator updated your verification application.'],
    ['Appeal received', 'Your verification appeal is awaiting review.'],
    ['Appeal decided', 'A moderator resolved your verification appeal.'],
    ['Report status updated', 'A moderator updated the status of your report.'],
    ['Urgent moderation review', 'A high-risk submission is waiting for moderator review.'],
    ['Private attachment reviewed', 'A moderator updated one of your private attachments.'],
    ['Resource reconfirmation due', 'A stewarded resource requires reconfirmation.'],
    ['Your saved items have updates', 'Open My activity to review changes to your saved items.'],
    ['Coordination reminder', 'A confirmed coordination window begins soon.'],
    ['Coordination window expired', 'Open your connection to review the schedule status.'],
    ['Coordination schedule updated', 'Open your connection to review the schedule status.'],
    ['New message', 'Open Patchwork to read a new message.'],
    ['New group join request', 'Open Groups to review a private join request.'],
    ['Group join request updated', 'Open Groups to see the decision on your join request.'],
    ['Group invitation', 'You have a new group invitation.'],
    ['A member joined your group', 'Open the group to review its members.'],
    ['Group membership ended', 'You no longer have access to this group.'],
    ['Group role updated', 'Open the group to review your current role.'],
    ['Group closed', 'A group you belonged to has closed.'],
    ['Your gift was received', 'Thank you. Stripe emails your receipt. Your giving history is in Settings.'],
    ['Your gift could not be charged', 'Update your payment method in Stripe from Settings to keep your monthly gift going.'],
    ['Your monthly gift is ending', 'Your monthly gift will not renew. See the details in Settings.'],
    ['Your monthly gift is paused', 'The organization can no longer receive gifts through Patchwork. You will not be charged while it is paused.'],
]);

export const phoneNotificationCopy = (
    type: NotificationType,
    language: string,
    storedTitle: string,
): NotificationCopy => {
    const body = phoneCopyByEnglishTitle.get(storedTitle);
    const known = body === undefined ? undefined : { title: storedTitle, body };
    return language === 'es'
        ? localizedNotificationCopy(type, 'es', known ?? {
            title: 'Patchwork', body: 'Tienes una notificación nueva. Abre Patchwork para verla.',
        })
        : known ?? { title: 'Patchwork', body: 'You have a new notification. Open Patchwork to see it.' };
};

export interface NotificationListResult {
    items: Notification[];
    total: number;
    unread: number;
    nextCursor?: string;
}

export interface DeliveryProviderResult {
    accepted: boolean;
    delivered?: boolean;
    providerMessageId?: string;
    retryable?: boolean;
    invalidTarget?: boolean;
    errorCode?: string;
    /** The destination stopped being valid before anything was sent. */
    skipped?: boolean;
    /** The provider asked for at least this long before a retry of this message. */
    retryAfterSeconds?: number;
    /** With invalidTarget: keep a phone that registered again after this time. */
    invalidSince?: Date;
    /** Nothing else can be sent on this channel for this long. */
    pauseSeconds?: number;
}

/** Outbox channels for phones, as the view eligible_notification_targets names them. */
export type PhoneChannel = 'fcm' | 'apns-sandbox' | 'apns-production';

export interface PhoneMessage {
    /** The phone's token if it may still receive this message. Call it right before sending. */
    currentToken(): Promise<string | undefined>;
    /** The same for every attempt to reach one phone with one notification. */
    deliveryId: string;
    notificationId: string;
    type: NotificationType;
    title: string;
    body: string;
    ttlSeconds: number;
}

export interface PhoneSender {
    send(message: PhoneMessage): Promise<DeliveryProviderResult>;
}

export interface EmailProvider {
    readonly retryWindowMs?: number;
    send(input: {
        to: string;
        subject: string;
        text: string;
        idempotencyKey: string;
    }): Promise<DeliveryProviderResult>;
}

export interface PushProvider {
    send(input: {
        endpoint: string;
        p256dh: string;
        auth: string;
        payload: string;
        idempotencyKey: string;
    }): Promise<DeliveryProviderResult>;
}

export class HttpEmailProvider implements EmailProvider {
    constructor(
        private readonly endpoint: string,
        private readonly bearerToken: string,
        private readonly fromAddress: string,
        private readonly fetchImpl: typeof fetch = fetch,
    ) {}

    async send(input: {
        to: string;
        subject: string;
        text: string;
        idempotencyKey: string;
    }): Promise<DeliveryProviderResult> {
        try {
            const response = await this.fetchImpl(this.endpoint, {
                method: 'POST',
                headers: {
                    accept: 'application/json',
                    authorization: `Bearer ${this.bearerToken}`,
                    'content-type': 'application/json',
                    'idempotency-key': input.idempotencyKey,
                },
                body: JSON.stringify({
                    from: this.fromAddress,
                    to: input.to,
                    subject: input.subject,
                    text: input.text,
                }),
                signal: AbortSignal.timeout(10_000),
            });
            const payload = (await response.json().catch(() => null)) as Record<
                string,
                unknown
            > | null;
            const providerMessageId =
                typeof payload?.['id'] === 'string' ? payload['id'] : undefined;
            if (response.ok) {
                return { accepted: true, providerMessageId };
            }
            if (
                response.status === 400 ||
                response.status === 404 ||
                response.status === 422
            ) {
                return {
                    accepted: false,
                    invalidTarget: true,
                    errorCode: `email-http-${response.status}`,
                };
            }
            return {
                accepted: false,
                retryable:
                    response.status === 408 ||
                    response.status === 429 ||
                    response.status >= 500,
                errorCode: `email-http-${response.status}`,
            };
        } catch (error) {
            return {
                accepted: false,
                retryable: true,
                errorCode:
                    error instanceof Error && error.name === 'TimeoutError'
                        ? 'email-timeout'
                        : 'email-network',
            };
        }
    }
}

export class VapidPushProvider implements PushProvider {
    constructor(input: {
        subject: string;
        publicKey: string;
        privateKey: string;
    }) {
        webpush.setVapidDetails(
            input.subject,
            input.publicKey,
            input.privateKey,
        );
    }

    async send(input: {
        endpoint: string;
        p256dh: string;
        auth: string;
        payload: string;
        idempotencyKey: string;
    }): Promise<DeliveryProviderResult> {
        try {
            const response = await webpush.sendNotification(
                {
                    endpoint: input.endpoint,
                    keys: { p256dh: input.p256dh, auth: input.auth },
                },
                input.payload,
                {
                    TTL: 300,
                    urgency: 'normal',
                    topic: createHash('sha256')
                        .update(input.idempotencyKey)
                        .digest('base64url')
                        .slice(0, 32),
                },
            );
            return {
                accepted: true,
                providerMessageId:
                    response.headers.location ??
                    response.headers['x-request-id'],
            };
        } catch (error) {
            const statusCode =
                typeof error === 'object' &&
                error !== null &&
                'statusCode' in error &&
                typeof error.statusCode === 'number'
                    ? error.statusCode
                    : 0;
            if (statusCode === 404 || statusCode === 410) {
                return {
                    accepted: false,
                    invalidTarget: true,
                    errorCode: `push-http-${statusCode}`,
                };
            }
            return {
                accepted: false,
                retryable:
                    statusCode === 0 ||
                    statusCode === 408 ||
                    statusCode === 429 ||
                    statusCode >= 500,
                errorCode: statusCode
                    ? `push-http-${statusCode}`
                    : 'push-network',
            };
        }
    }
}

const phoneChannel = (platform: string, environment?: string | null): string =>
    environment ? `${platform}-${environment}` : platform;

export class DurableNotificationService {
    /** When a provider that asked us to stop can be used again, by channel. */
    private readonly pausedUntil = new Map<string, number>();

    constructor(
        private readonly pool: Pool,
        private readonly providers: {
            email?: EmailProvider;
            push?: PushProvider;
            phones?: Partial<Record<PhoneChannel, PhoneSender>>;
        } = {},
        private readonly options: {
            publicWebOrigin?: string;
        } = {},
    ) {}

    private phoneSender(channel: string): PhoneSender | undefined {
        const phones: Partial<Record<string, PhoneSender>> = this.providers.phones ?? {};
        return Object.hasOwn(phones, channel) ? phones[channel] : undefined;
    }

    /** Whether this server can send to a phone of this platform and APNs environment. */
    deliversToPhone(platform: string, environment?: string | null): boolean {
        return this.phoneSender(phoneChannel(platform, environment)) !== undefined;
    }

    async list(
        ownerDid: string,
        input: {
            filter?: string;
            type?: string;
            cursor?: string;
            limit?: number;
        } = {},
    ): Promise<NotificationListResult> {
        const filter =
            input.filter && notificationFilters.has(input.filter)
                ? (input.filter as NotificationFilter)
                : 'all';
        if (input.filter && !notificationFilters.has(input.filter)) {
            throw new Error('INVALID_NOTIFICATION_FILTER');
        }
        if (input.type && !notificationTypes.has(input.type)) {
            throw new Error('INVALID_NOTIFICATION_TYPE');
        }
        if (input.cursor && !UUID_PATTERN.test(input.cursor)) {
            throw new Error('INVALID_NOTIFICATION_CURSOR');
        }
        const limit = Math.min(
            MAX_PAGE_SIZE,
            Math.max(1, Math.trunc(input.limit ?? DEFAULT_PAGE_SIZE)),
        );
        const predicates = ['recipient_did = $1'];
        const parameters: unknown[] = [ownerDid];
        if (filter === 'all') predicates.push('archived_at IS NULL');
        if (filter === 'unread') {
            predicates.push('archived_at IS NULL', 'read_at IS NULL');
        }
        if (filter === 'read') {
            predicates.push('archived_at IS NULL', 'read_at IS NOT NULL');
        }
        if (filter === 'archived') predicates.push('archived_at IS NOT NULL');
        if (input.type) {
            parameters.push(input.type);
            predicates.push(`notification_type = $${parameters.length}`);
        }
        if (input.cursor) {
            parameters.push(input.cursor);
            predicates.push(
                `(occurred_at, notification_id) < (
                    SELECT occurred_at, notification_id
                      FROM notification_intents
                     WHERE notification_id = $${parameters.length}
                       AND recipient_did = $1
                )`,
            );
        }
        parameters.push(limit + 1);
        const rows = await this.pool.query<NotificationRow>(
            `SELECT notification_id, recipient_did, notification_type,
                    template_version, title, body, priority, action_url,
                    metadata, deduplication_key, occurred_at, updated_at,
                    read_at, archived_at,
                    COALESCE((SELECT language FROM account_preferences
                              WHERE did = $1), 'en') AS language
               FROM notification_intents
              WHERE ${predicates.join(' AND ')}
              ORDER BY occurred_at DESC, notification_id DESC
              LIMIT $${parameters.length}`,
            parameters,
        );
        const page = rows.rows.slice(0, limit);
        const counts = await this.pool.query<{
            total: string;
            unread: string;
        }>(
            `SELECT
                COUNT(*) FILTER (WHERE archived_at IS NULL)::text AS total,
                COUNT(*) FILTER (
                    WHERE archived_at IS NULL AND read_at IS NULL
                )::text AS unread
               FROM notification_intents
              WHERE recipient_did = $1`,
            [ownerDid],
        );
        return {
            items: page.map((row) => this.render(row, row.language ?? 'en')),
            total: Number(counts.rows[0]?.total ?? 0),
            unread: Number(counts.rows[0]?.unread ?? 0),
            ...(rows.rows.length > limit && page.length
                ? { nextCursor: page[page.length - 1]!.notification_id }
                : {}),
        };
    }

    async markRead(ownerDid: string, notificationId: string, read: boolean) {
        const result = await this.pool.query(
            `UPDATE notification_intents
                SET read_at = CASE WHEN $3 THEN NOW() ELSE NULL END,
                    updated_at = NOW()
              WHERE recipient_did = $1 AND notification_id = $2
                AND archived_at IS NULL`,
            [ownerDid, notificationId, read],
        );
        return result.rowCount === 1;
    }

    async markAllRead(ownerDid: string): Promise<number> {
        const result = await this.pool.query(
            `UPDATE notification_intents
                SET read_at = NOW(), updated_at = NOW()
              WHERE recipient_did = $1 AND archived_at IS NULL
                AND read_at IS NULL`,
            [ownerDid],
        );
        return result.rowCount ?? 0;
    }

    async archive(ownerDid: string, notificationId: string) {
        const result = await this.pool.query(
            `UPDATE notification_intents
                SET archived_at = NOW(), updated_at = NOW()
              WHERE recipient_did = $1 AND notification_id = $2
                AND archived_at IS NULL`,
            [ownerDid, notificationId],
        );
        return result.rowCount === 1;
    }

    async getChannelState(ownerDid: string) {
        const [preferences, email, push, phones] = await Promise.all([
            this.pool.query<{ notifications: unknown }>(
                `SELECT notifications
                   FROM account_preferences
                  WHERE did = $1`,
                [ownerDid],
            ),
            this.pool.query<{
                email_address: string;
                verified_at: Date | string | null;
                disabled_at: Date | string | null;
            }>(
                `SELECT email_address, verified_at, disabled_at
                   FROM notification_email_endpoints
                  WHERE owner_did = $1`,
                [ownerDid],
            ),
            this.pool.query<{ count: string }>(
                `SELECT COUNT(*)::text AS count
                   FROM notification_push_subscriptions
                  WHERE owner_did = $1 AND revoked_at IS NULL`,
                [ownerDid],
            ),
            this.pool.query<{
                id: string; platform: string; environment: string | null; expires_at: Date;
            }>(
                `SELECT id, platform, environment, expires_at
                   FROM notification_installations
                  WHERE owner_did = $1 AND expires_at > NOW()
                  ORDER BY created_at, id`,
                [ownerDid],
            ),
        ]);
        const configured = this.parsePreferences(
            preferences.rows[0]?.notifications,
        );
        return {
            preferences: configured,
            email: email.rows[0]
                ? {
                      address: email.rows[0].email_address,
                      verified: Boolean(
                          email.rows[0].verified_at &&
                          !email.rows[0].disabled_at,
                      ),
                  }
                : null,
            push: {
                supported: Boolean(this.providers.push),
                publicKey: process.env['NOTIFICATION_VAPID_PUBLIC_KEY'] ?? null,
                activeSubscriptions: Number(push.rows[0]?.count ?? 0),
            },
            phones: phones.rows.map(row => ({
                id: row.id,
                platform: row.platform,
                environment: row.environment,
                expiresAt: iso(row.expires_at),
                deliveryAvailable: this.deliversToPhone(row.platform, row.environment),
            })),
        };
    }

    async requestEmailVerification(
        ownerDid: string,
        emailAddress: string,
        now = new Date(),
    ) {
        const email = emailAddress.trim().toLowerCase();
        if (!EMAIL_PATTERN.test(email) || email.length > 320) {
            throw new Error('INVALID_NOTIFICATION_EMAIL');
        }
        if (!this.providers.email || !this.options.publicWebOrigin) {
            throw new Error('EMAIL_DELIVERY_UNAVAILABLE');
        }
        const token = randomBytes(32).toString('base64url');
        const expiresAt = new Date(now.getTime() + EMAIL_VERIFICATION_TTL_MS);
        try {
            await this.pool.query(
                `INSERT INTO notification_email_endpoints (
                    endpoint_id, owner_did, email_address,
                    verification_token_hash, verification_expires_at,
                    verified_at, disabled_at, created_at, updated_at
                 ) VALUES (
                    gen_random_uuid(), $1, $2, $3, $4, NULL, NULL, $5, $5
                 )
                 ON CONFLICT (owner_did) DO UPDATE SET
                    email_address = EXCLUDED.email_address,
                    verification_token_hash =
                        EXCLUDED.verification_token_hash,
                    verification_expires_at =
                        EXCLUDED.verification_expires_at,
                    verified_at = NULL,
                    disabled_at = NULL,
                    updated_at = EXCLUDED.updated_at`,
                [ownerDid, email, tokenHash(token), expiresAt, now],
            );
        } catch (error) {
            if (
                typeof error === 'object' &&
                error !== null &&
                'code' in error &&
                error.code === '23505'
            ) {
                throw new Error('NOTIFICATION_EMAIL_ALREADY_REGISTERED');
            }
            throw error;
        }
        const result = await this.providers.email.send({
            to: email,
            subject: 'Confirm Patchwork notification email',
            text:
                'Confirm this address while signed in to Patchwork: ' +
                `${this.options.publicWebOrigin}/notifications?emailToken=${encodeURIComponent(token)}`,
            idempotencyKey: `email-verification:${ownerDid}:${tokenHash(token)}`,
        });
        if (!result.accepted) {
            throw new Error(
                result.errorCode ?? 'EMAIL_VERIFICATION_DELIVERY_FAILED',
            );
        }
        return { expiresAt: expiresAt.toISOString() };
    }

    async confirmEmail(ownerDid: string, token: string, now = new Date(), db: PoolClient | Pool = this.pool) {
        const result = await db.query(
            `UPDATE notification_email_endpoints
                SET verified_at = $3, verification_token_hash = NULL,
                    verification_expires_at = NULL, disabled_at = NULL,
                    updated_at = $3
              WHERE owner_did = $1
                AND verification_token_hash = $2
                AND verification_expires_at > $3`,
            [ownerDid, tokenHash(token), now],
        );
        return result.rowCount === 1;
    }

    async disableEmail(ownerDid: string, db: PoolClient | Pool = this.pool) {
        const result = await db.query(
            `UPDATE notification_email_endpoints
                SET disabled_at = NOW(), verification_token_hash = NULL,
                    verification_expires_at = NULL, updated_at = NOW()
              WHERE owner_did = $1 AND disabled_at IS NULL`,
            [ownerDid],
        );
        return result.rowCount === 1;
    }

    async registerPush(
        ownerDid: string,
        input: {
            endpoint: string;
            p256dh: string;
            auth: string;
            userAgent?: string;
        },
        now = new Date(),
        db: PoolClient | Pool = this.pool,
    ) {
        if (!this.providers.push) throw new Error('PUSH_DELIVERY_UNAVAILABLE');
        if (
            !input.endpoint.startsWith('https://') ||
            input.endpoint.length > 2048 ||
            input.p256dh.length < 20 ||
            input.p256dh.length > 200 ||
            input.auth.length < 8 ||
            input.auth.length > 200
        ) {
            throw new Error('INVALID_PUSH_SUBSCRIPTION');
        }
        const preferences = await db.query<{ notifications: unknown }>(
            'SELECT notifications FROM account_preferences WHERE did = $1',
            [ownerDid],
        );
        if (!this.parsePreferences(preferences.rows[0]?.notifications).push) {
            throw new Error('PUSH_OPT_IN_REQUIRED');
        }
        const userAgentHash = input.userAgent
            ? createHash('sha256').update(input.userAgent).digest('hex')
            : null;
        const result = await db.query<{ subscription_id: string }>(
            `INSERT INTO notification_push_subscriptions (
                subscription_id, owner_did, endpoint, p256dh, auth_secret,
                user_agent_hash, created_at, updated_at, revoked_at,
                invalid_reason_code
             ) VALUES (
                gen_random_uuid(), $1, $2, $3, $4, $5, $6, $6, NULL, NULL
             )
             ON CONFLICT (endpoint) DO UPDATE SET
                p256dh = EXCLUDED.p256dh,
                auth_secret = EXCLUDED.auth_secret,
                user_agent_hash = EXCLUDED.user_agent_hash,
                updated_at = EXCLUDED.updated_at,
                revoked_at = NULL,
                invalid_reason_code = NULL
             WHERE notification_push_subscriptions.owner_did =
                   EXCLUDED.owner_did
             RETURNING subscription_id`,
            [
                ownerDid,
                input.endpoint,
                input.p256dh,
                input.auth,
                userAgentHash,
                now,
            ],
        );
        if (!result.rows[0]) {
            throw new Error('PUSH_SUBSCRIPTION_OWNERSHIP_CONFLICT');
        }
        return { id: result.rows[0]!.subscription_id };
    }

    async revokePush(ownerDid: string, endpoint?: string, db: PoolClient | Pool = this.pool) {
        const result = await db.query(
            `UPDATE notification_push_subscriptions
                SET revoked_at = NOW(), invalid_reason_code = 'user-revoked',
                    updated_at = NOW()
              WHERE owner_did = $1 AND revoked_at IS NULL
                AND ($2::text IS NULL OR endpoint = $2)`,
            [ownerDid, endpoint ?? null],
        );
        return result.rowCount ?? 0;
    }

    async materializeChannels(batchSize = 100): Promise<number> {
        const channels = [
            ...(this.providers.email ? ['email'] : []),
            ...(this.providers.push ? ['push'] : []),
            ...Object.keys(this.providers.phones ?? {}),
        ];
        const client = await this.pool.connect();
        try {
            await client.query('BEGIN');
            const intents = await client.query<{
                notification_id: string;
                recipient_did: string;
            }>(
                `SELECT n.notification_id, n.recipient_did
                   FROM notification_intents n
                  WHERE n.channels_materialized_at IS NULL
                  ORDER BY n.created_at, n.notification_id
                  FOR UPDATE OF n SKIP LOCKED
                  LIMIT $1`,
                [batchSize],
            );
            for (const intent of intents.rows) {
                await client.query(
                    `INSERT INTO notification_delivery_attempts (
                        delivery_id, notification_id, channel, target_id, target_version,
                        provider_idempotency_key, status, attempt_count,
                        next_attempt_at, created_at, updated_at
                     )
                     SELECT gen_random_uuid(), $1::uuid, channel, target_id, target_version,
                            $1::text || ':' || channel || ':' || target_id::text,
                            'pending', 0, NOW(), NOW(), NOW()
                       FROM eligible_notification_targets
                      WHERE owner_did = $2 AND channel = ANY($3::text[])
                     ON CONFLICT (notification_id, channel, target_id) DO NOTHING`,
                    [intent.notification_id, intent.recipient_did, channels],
                );
                await client.query(
                    `UPDATE notification_intents
                        SET channels_materialized_at = NOW(), updated_at = NOW()
                      WHERE notification_id = $1`,
                    [intent.notification_id],
                );
            }
            await client.query('COMMIT');
            return intents.rowCount ?? 0;
        } catch (error) {
            await client.query('ROLLBACK');
            throw error;
        } finally {
            client.release();
        }
    }

    async ingestModerationUrgentEvents(batchSize = 100): Promise<number> {
        const client = await this.pool.connect();
        try {
            await client.query('BEGIN');
            const available = await client.query<{ table_name: string | null }>(
                `SELECT to_regclass('moderation_notification_events')::text
                        AS table_name`,
            );
            if (!available.rows[0]?.table_name) {
                await client.query('COMMIT');
                return 0;
            }
            const moderators = await client.query<{ did: string }>(
                `SELECT did FROM platform_roles
                  WHERE role IN ('moderator', 'admin')
                  ORDER BY did`,
            );
            if (moderators.rows.length === 0) {
                await client.query('COMMIT');
                return 0;
            }
            const events = await client.query<{
                event_id: string;
                deduplication_key: string;
                created_at: Date | string;
            }>(
                `SELECT event_id, deduplication_key, created_at
                   FROM moderation_notification_events
                  WHERE consumed_at IS NULL
                  ORDER BY created_at, event_id
                  FOR UPDATE SKIP LOCKED
                  LIMIT $1`,
                [batchSize],
            );
            for (const event of events.rows) {
                for (const moderator of moderators.rows) {
                    await client.query(
                        `SELECT patchwork_enqueue_notification(
                            $1, 'moderation_action',
                            'Urgent moderation review',
                            'A high-risk submission is waiting for moderator review.',
                            'urgent', '/moderation', '{}'::jsonb,
                            $2, $3
                         )`,
                        [
                            moderator.did,
                            `${event.deduplication_key}:${moderator.did}`,
                            event.created_at,
                        ],
                    );
                }
                await client.query(
                    `UPDATE moderation_notification_events
                        SET consumed_at = NOW()
                      WHERE event_id = $1`,
                    [event.event_id],
                );
            }
            await client.query('COMMIT');
            return events.rowCount ?? 0;
        } catch (error) {
            await client.query('ROLLBACK');
            throw error;
        } finally {
            client.release();
        }
    }

    async runDeliverySweep(
        batchSize = 50,
        signal?: AbortSignal,
    ): Promise<{ processed: number; delivered: number; failed: number; lostLeases: number }> {
        await this.ingestModerationUrgentEvents();
        await this.materializeChannels();
        await this.pool.query(
            `UPDATE notification_delivery_attempts
                SET status = 'retry', locked_at = NULL,
                    next_attempt_at = NOW(), updated_at = NOW(),
                    last_error_code = 'worker-lock-expired'
              WHERE status = 'processing'
                AND locked_at <= NOW() - $1 * INTERVAL '1 millisecond'`,
            [DELIVERY_LOCK_TIMEOUT_MS],
        );
        let processed = 0;
        let delivered = 0;
        let failed = 0;
        let lostLeases = 0;
        while (!signal?.aborted && processed < batchSize) {
            const delivery = await this.claimDelivery();
            if (!delivery) break;
            processed++;
            const result = delivery.eligible ? await this.sendClaim(delivery)
                : { accepted: false, errorCode: 'target-ineligible' };
            if (!await this.finishClaim(delivery, result)) lostLeases++;
            else if (result.accepted) delivered++;
            else if (delivery.eligible && !result.skipped) failed++;
        }
        return { processed, delivered, failed, lostLeases };
    }

    private async claimDelivery() {
        const paused = [...this.pausedUntil].filter(([, until]) => until > Date.now()).map(([channel]) => channel);
        const claimed = await this.pool.query<DeliveryRow>(
            `WITH candidates AS (
                SELECT delivery_id
                  FROM notification_delivery_attempts
                 WHERE status IN ('pending', 'retry')
                   AND next_attempt_at <= NOW()
                   AND channel <> ALL($1::text[])
                 ORDER BY next_attempt_at, created_at, delivery_id
                 FOR UPDATE SKIP LOCKED
                 LIMIT 1
             ),
             claimed AS (
                UPDATE notification_delivery_attempts d
                   SET status = 'processing', locked_at = NOW(),
                       attempt_count = attempt_count + 1,
                       updated_at = NOW()
                  FROM candidates c
                 WHERE d.delivery_id = c.delivery_id
                 RETURNING d.*
             )
             SELECT c.delivery_id, c.notification_id, c.channel, c.target_id,
                    c.target_version, t.target_id IS NOT NULL AS eligible,
                    c.provider_idempotency_key, c.attempt_count, c.created_at,
                    n.title, n.body, n.action_url, n.notification_type,
                    COALESCE(pref.language, 'en') AS language,
                    e.email_address, p.endpoint, p.p256dh,
                    p.auth_secret
               FROM claimed c
               JOIN notification_intents n
                 ON n.notification_id = c.notification_id
               LEFT JOIN account_preferences pref
                 ON pref.did = n.recipient_did
               LEFT JOIN eligible_notification_targets t
                 ON t.owner_did = n.recipient_did AND t.channel = c.channel
                AND t.target_id = c.target_id AND t.target_version = c.target_version
               LEFT JOIN notification_email_endpoints e
                 ON c.channel = 'email' AND e.endpoint_id = c.target_id
               LEFT JOIN notification_push_subscriptions p
                 ON c.channel = 'push' AND p.subscription_id = c.target_id`,
            [paused],
        );
        return claimed.rows[0];
    }

    private async sendClaim(delivery: DeliveryRow): Promise<DeliveryProviderResult> {
        if (delivery.channel !== 'email' && delivery.channel !== 'push') return this.sendToPhone(delivery);
        const retryWindow = delivery.channel === 'email'
            ? this.providers.email?.retryWindowMs : undefined;
        const retryExpired = retryWindow !== undefined && delivery.attempt_count > 1 &&
            Date.now() - new Date(delivery.created_at).getTime() >= retryWindow;
        return retryExpired
            ? { accepted: false, retryable: false, errorCode: 'provider-retry-window-closed' }
            : await this.deliver(delivery);
    }

    private async sendToPhone(delivery: DeliveryRow): Promise<DeliveryProviderResult> {
        const sender = this.phoneSender(delivery.channel);
        // Turned off after the message was queued. The phone stays registered.
        if (!sender) return { accepted: false, skipped: true, errorCode: 'sender-off' };
        const result = await sender.send({
            currentToken: async () => (await this.pool.query<{ token: string }>(
                `SELECT i.token
                   FROM notification_intents n
                   JOIN eligible_notification_targets t ON t.owner_did = n.recipient_did
                   JOIN notification_installations i
                     ON i.id = t.target_id AND i.target_version = t.target_version
                  WHERE n.notification_id = $1 AND t.channel = $2
                    AND t.target_id = $3 AND t.target_version = $4`,
                [delivery.notification_id, delivery.channel, delivery.target_id, delivery.target_version],
            )).rows[0]?.token,
            deliveryId: delivery.delivery_id,
            notificationId: delivery.notification_id,
            type: delivery.notification_type,
            ...phoneNotificationCopy(delivery.notification_type, delivery.language, delivery.title),
            ttlSeconds: PHONE_MESSAGE_TTL_SECONDS,
        });
        if (result.pauseSeconds) {
            this.pausedUntil.set(delivery.channel, Date.now() + result.pauseSeconds * 1_000);
        }
        return result;
    }

    private async finishClaim(delivery: DeliveryRow, result: DeliveryProviderResult) {
        const invalidate = delivery.eligible && !result.accepted && !!result.invalidTarget;
        const retry = result.retryable && delivery.attempt_count < MAX_DELIVERY_ATTEMPTS;
        const status = !delivery.eligible || invalidate || result.skipped ? 'skipped'
            : result.accepted ? (result.delivered ? 'delivered' : 'sent')
            : retry ? 'retry' : 'dead-letter';
        const error = result.accepted ? null : result.errorCode ??
            (invalidate ? 'invalid-target' : 'provider-rejected');
        // attempt_count advances on every claim, even when a worker dies mid-send.
        const completed = await this.pool.query(
            `WITH finished AS (
                UPDATE notification_delivery_attempts
                   SET status = $4, locked_at = NULL, updated_at = NOW(),
                       provider_message_id = $5, last_error_code = $6,
                       sent_at = CASE WHEN $4 IN ('sent', 'delivered') THEN NOW() END,
                       delivered_at = CASE WHEN $4 = 'delivered' THEN NOW() END,
                       next_attempt_at = CASE WHEN $4 = 'retry'
                           THEN NOW() + $7 * INTERVAL '1 second' ELSE next_attempt_at END,
                       dead_lettered_at = CASE WHEN $4 = 'dead-letter' THEN NOW() END
                 WHERE delivery_id = $1 AND status = 'processing' AND attempt_count = $2
                   AND locked_at > clock_timestamp() - $3 * INTERVAL '1 millisecond'
                 RETURNING channel, target_id, target_version
             ), disabled AS (
                UPDATE notification_email_endpoints e
                   SET disabled_at = NOW(), updated_at = NOW()
                  FROM finished f
                 WHERE $8 AND f.channel = 'email' AND e.endpoint_id = f.target_id
                   AND e.target_version = f.target_version
             ), revoked AS (
                UPDATE notification_push_subscriptions p
                   SET revoked_at = NOW(), invalid_reason_code = $6, updated_at = NOW()
                  FROM finished f
                 WHERE $8 AND f.channel = 'push' AND p.subscription_id = f.target_id
                   AND p.target_version = f.target_version
             ), removed AS (
                DELETE FROM notification_installations i
                 USING finished f
                 WHERE $8 AND f.channel NOT IN ('email', 'push') AND i.id = f.target_id
                   AND i.target_version = f.target_version
                   AND ($9::timestamptz IS NULL OR i.updated_at <= $9)
             )
             SELECT 1 FROM finished`,
            [delivery.delivery_id, delivery.attempt_count, DELIVERY_LOCK_TIMEOUT_MS,
                status, result.accepted ? result.providerMessageId ?? null : null, error,
                Math.max(result.retryAfterSeconds ?? 0, Math.min(3600, 30 * 2 ** (delivery.attempt_count - 1))),
                invalidate, result.invalidSince ?? null],
        );
        return completed.rowCount === 1;
    }

    async recordProviderFeedback(input: {
        channel: 'email' | 'push';
        providerMessageId: string;
        event: 'delivered' | 'bounced' | 'invalid';
    }) {
        const client = await this.pool.connect();
        try {
            await client.query('BEGIN');
            const delivery = await client.query<{
                delivery_id: string;
                target_id: string;
                target_version: string | null;
            }>(
                `SELECT delivery_id, target_id, target_version
                   FROM notification_delivery_attempts
                  WHERE channel = $1 AND provider_message_id = $2
                  FOR UPDATE`,
                [input.channel, input.providerMessageId],
            );
            const row = delivery.rows[0];
            if (!row) {
                await client.query('ROLLBACK');
                return false;
            }
            if (input.event === 'delivered') {
                await client.query(
                    `UPDATE notification_delivery_attempts
                        SET status = 'delivered', delivered_at = NOW(),
                            updated_at = NOW()
                      WHERE delivery_id = $1`,
                    [row.delivery_id],
                );
            } else {
                if (input.channel === 'email') {
                    await client.query(
                        `UPDATE notification_email_endpoints
                            SET disabled_at = NOW(),
                                updated_at = NOW()
                          WHERE endpoint_id = $1 AND target_version = $2`,
                        [row.target_id, row.target_version],
                    );
                } else {
                    await client.query(
                        `UPDATE notification_push_subscriptions
                            SET revoked_at = NOW(),
                                invalid_reason_code = $2,
                                updated_at = NOW()
                          WHERE subscription_id = $1 AND target_version = $3`,
                        [row.target_id, input.event, row.target_version],
                    );
                }
                await client.query(
                    `UPDATE notification_delivery_attempts
                        SET status = 'skipped', last_error_code = $2,
                            updated_at = NOW()
                      WHERE delivery_id = $1`,
                    [row.delivery_id, `provider-${input.event}`],
                );
            }
            await client.query('COMMIT');
            return true;
        } catch (error) {
            await client.query('ROLLBACK');
            throw error;
        } finally {
            client.release();
        }
    }

    async getOperatorMetrics() {
        const result = await this.pool.query<{
            active: string;
            pending: string;
            retrying: string;
            dead_letter: string;
            setup_failures: string;
            oldest_pending_seconds: string;
        }>(
            `SELECT
                COUNT(*) FILTER (WHERE status = 'processing'
                    AND locked_at > NOW() - $1 * INTERVAL '1 millisecond') AS active,
                COUNT(*) FILTER (
                    WHERE status = 'pending'
                )::text AS pending,
                COUNT(*) FILTER (
                    WHERE status = 'retry'
                )::text AS retrying,
                COUNT(*) FILTER (
                    WHERE status = 'dead-letter'
                )::text AS dead_letter,
                COUNT(*) FILTER (
                    WHERE status IN ('retry', 'dead-letter')
                      AND last_error_code LIKE '%-setup-%'
                      AND updated_at > NOW() - INTERVAL '1 hour'
                )::text AS setup_failures,
                COALESCE(EXTRACT(EPOCH FROM (
                    NOW() - MIN(created_at) FILTER (
                        WHERE status IN ('pending', 'retry', 'processing')
                    )
                )), 0)::text AS oldest_pending_seconds
               FROM notification_delivery_attempts`, [DELIVERY_LOCK_TIMEOUT_MS],
        );
        const row = result.rows[0]!;
        return {
            activeClaims: Number(row.active),
            pending: Number(row.pending),
            retrying: Number(row.retrying),
            deadLetter: Number(row.dead_letter),
            setupFailures: Number(row.setup_failures),
            oldestPendingSeconds: Number(row.oldest_pending_seconds),
        };
    }

    async runRetentionSweep(now = new Date()) {
        const result = await this.pool.query(
            `DELETE FROM notification_intents WHERE retention_until <= $1`,
            [now],
        );
        await this.pool.query(
            `DELETE FROM notification_email_endpoints
              WHERE verified_at IS NULL
                AND verification_expires_at <= $1`,
            [now],
        );
        await this.pool.query(
            'DELETE FROM notification_installations WHERE expires_at <= $1',
            [now],
        );
        return result.rowCount ?? 0;
    }

    private readonly render = (
        row: NotificationRow,
        locale = 'en',
    ): Notification => {
        const copy = localizedNotificationCopy(row.notification_type, locale, {
            title: row.title,
            body: row.body,
        });
        return {
            id: row.notification_id,
            type: row.notification_type,
            recipientDid: row.recipient_did,
            title: copy.title,
            body: copy.body,
            priority: row.priority,
            read: Boolean(row.read_at),
            archived: Boolean(row.archived_at),
            actionUrl: row.action_url,
            metadata: safeMetadata(row.metadata) ? row.metadata : {},
            templateVersion: row.template_version,
            deduplicationKey: row.deduplication_key,
            createdAt: iso(row.occurred_at),
            updatedAt: iso(row.updated_at),
        };
    };

    private parsePreferences(value: unknown): {
        inApp: boolean;
        email: boolean;
        push: boolean;
    } {
        if (!value || typeof value !== 'object' || Array.isArray(value)) {
            return { inApp: true, email: false, push: false };
        }
        const record = value as Record<string, unknown>;
        return {
            inApp: record['inApp'] !== false,
            email: record['email'] === true,
            push: record['push'] === true,
        };
    }

    private async deliver(
        delivery: DeliveryRow,
    ): Promise<DeliveryProviderResult> {
        const copy = localizedNotificationCopy(
            delivery.notification_type,
            delivery.language,
            { title: delivery.title, body: delivery.body },
        );
        if (delivery.channel === 'email') {
            if (!this.providers.email || !delivery.email_address) {
                return {
                    accepted: false,
                    invalidTarget: true,
                    errorCode: 'email-target-unavailable',
                };
            }
            return this.providers.email.send({
                to: delivery.email_address,
                subject: copy.title,
                text: `${copy.body}\n\n${this.options.publicWebOrigin ?? ''}${delivery.action_url}`,
                idempotencyKey: delivery.provider_idempotency_key,
            });
        }
        if (
            !this.providers.push ||
            !delivery.endpoint ||
            !delivery.p256dh ||
            !delivery.auth_secret
        ) {
            return {
                accepted: false,
                invalidTarget: true,
                errorCode: 'push-target-unavailable',
            };
        }
        return this.providers.push.send({
            endpoint: delivery.endpoint,
            p256dh: delivery.p256dh,
            auth: delivery.auth_secret,
            idempotencyKey: delivery.provider_idempotency_key,
            payload: JSON.stringify({
                title: copy.title,
                body: copy.body,
                actionUrl: delivery.action_url,
            }),
        });
    }
}
