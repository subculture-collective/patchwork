import { z } from 'zod';
import { DID_PATTERN } from './schemas.js';

const nodeEnvSchema = z
    .enum(['development', 'test', 'production'])
    .default('development');

const baseSchema = z.object({
    NODE_ENV: nodeEnvSchema,
    LOG_LEVEL: z.enum(['debug', 'info', 'warn', 'error']).default('info'),
});

const atprotoSchema = z.object({
    ATPROTO_SERVICE_DID: z
        .string()
        .regex(DID_PATTERN, 'ATPROTO_SERVICE_DID must be a valid DID string.'),
    ATPROTO_PDS_URL: z.string().url().default('https://bsky.social'),
});

const webSchema = baseSchema.extend({
    VITE_APP_NAME: z.string().min(1).default('Patchwork'),
    VITE_API_BASE_URL: z.string().url().default('http://localhost:4000'),
});

const optionalUrlField = z
    .preprocess(
        (value: unknown) =>
            typeof value === 'string' && value.trim() === '' ?
                undefined
            :   value,
        z.string().url().optional(),
    )
    .optional();

const optionalSecretField = z
    .preprocess(
        (value: unknown) =>
            typeof value === 'string' && value.trim() === '' ?
                undefined
            :   value,
        z.string().min(1).optional(),
    )
    .optional();

/** A PEM key, also on one line with \\n between its lines, as provider key files write it. */
const optionalPemField = optionalSecretField.transform(value => value?.replaceAll('\\n', '\n').trim());
const PEM_PRIVATE_KEY = /^-----BEGIN PRIVATE KEY-----\n[A-Za-z0-9+/=\s]+\n-----END PRIVATE KEY-----$/u;

const blankAsDefault = <T extends z.ZodTypeAny>(schema: T) =>
    z.preprocess(
        (value: unknown) =>
            typeof value === 'string' && value.trim() === '' ? undefined : value,
        schema,
    );

const apiSchema = baseSchema.merge(atprotoSchema).extend({
    API_HOST: z.string().min(1).default('0.0.0.0'),
    API_PORT: z.coerce.number().int().min(1).max(65535).default(4000),
    API_PUBLIC_ORIGIN: z.string().url().default('http://localhost:5173'),
    API_NATIVE_CALLBACK_URLS: z.string().default(''),
    API_NATIVE_ANDROID_APP_ID: optionalSecretField,
    API_NATIVE_ANDROID_CERT_SHA256: optionalSecretField,
    API_NATIVE_IOS_TEAM_ID: optionalSecretField,
    API_NATIVE_IOS_BUNDLE_ID: optionalSecretField,
    ATPROTO_ACCOUNT_PDS_URL: z.string().url().default('http://localhost:3000'),
    ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: optionalSecretField,
    API_TRUSTED_PROXIES: z
        .string()
        .default('')
        .transform(value =>
            value
                .split(',')
                .map(entry => entry.trim())
                .filter(Boolean),
        ),
    API_MAX_PROJECTION_LAG_SECONDS: z.coerce
        .number()
        .int()
        .min(1)
        .max(86_400)
        .default(300),
    API_RETENTION_INTERVAL_SECONDS: z.coerce
        .number()
        .int()
        .min(60)
        .max(86_400)
        .default(3_600),
    API_ATTACHMENT_INTERVAL_SECONDS: z.coerce
        .number()
        .int()
        .min(10)
        .max(3_600)
        .default(30),
    API_NOTIFICATION_INTERVAL_SECONDS: z.coerce
        .number()
        .int()
        .min(5)
        .max(3_600)
        .default(15),
    API_MODERATION_SERVICE_URL: optionalUrlField,
    API_ROUTING_SERVICE_URL: optionalUrlField,
    MODERATION_SERVICE_TOKEN: optionalSecretField,
    ATTACHMENT_OBJECT_ENDPOINT: optionalUrlField,
    ATTACHMENT_OBJECT_ACCESS_KEY: optionalSecretField,
    ATTACHMENT_OBJECT_SECRET_KEY: optionalSecretField,
    ATTACHMENT_OBJECT_BUCKET: optionalSecretField,
    ATTACHMENT_SIGNING_KEY: optionalSecretField,
    ATTACHMENT_CLAMD_HOST: optionalSecretField,
    ATTACHMENT_CLAMD_PORT: z.coerce
        .number()
        .int()
        .min(1)
        .max(65_535)
        .default(3310),
    NOTIFICATION_EMAIL_PROVIDER_KIND: z.enum(['http', 'brevo']).default('http'),
    NOTIFICATION_EMAIL_REPLY_TO: optionalSecretField,
    NOTIFICATION_EMAIL_PROVIDER_URL: optionalUrlField,
    NOTIFICATION_EMAIL_PROVIDER_TOKEN: optionalSecretField,
    NOTIFICATION_EMAIL_FROM: optionalSecretField,
    NOTIFICATION_VAPID_SUBJECT: optionalSecretField,
    NOTIFICATION_VAPID_PUBLIC_KEY: optionalSecretField,
    NOTIFICATION_VAPID_PRIVATE_KEY: optionalSecretField,
    NOTIFICATION_FCM_PROJECT_ID: optionalSecretField,
    NOTIFICATION_FCM_CLIENT_EMAIL: optionalSecretField,
    NOTIFICATION_FCM_PRIVATE_KEY: optionalPemField,
    NOTIFICATION_APNS_KEY_ID: optionalSecretField,
    NOTIFICATION_APNS_TEAM_ID: optionalSecretField,
    NOTIFICATION_APNS_PRIVATE_KEY: optionalPemField,
    NOTIFICATION_APNS_TOPIC: optionalSecretField,
    NOTIFICATION_APNS_ENVIRONMENT: optionalSecretField,
    NOTIFICATION_PROVIDER_WEBHOOK_TOKEN: optionalSecretField,
    API_DATA_SOURCE: z.enum(['fixture', 'postgres']).default('fixture'),
    API_DATABASE_URL: optionalUrlField,
    DATABASE_URL: optionalUrlField,
    ATPROTO_OAUTH_CLIENT_ID: optionalUrlField,
    ATPROTO_OAUTH_REDIRECT_URI: optionalUrlField,
    ATPROTO_SESSION_ENCRYPTION_KEY: optionalSecretField,
    LOCATION_RELAY_URLS: z
        .string()
        .default('')
        .transform(value =>
            value.trim() === '' ? []
            :   value.split(',').map(entry => entry.trim()),
        ),
    LOCATION_RELAY_SECRET: optionalSecretField,
    PATCHWORK_PAYMENTS_MODE: blankAsDefault(
        z.enum(['off', 'test', 'live']).default('off'),
    ),
    STRIPE_SECRET_KEY: optionalSecretField,
    STRIPE_WEBHOOK_SECRET: optionalSecretField,
    STRIPE_CONNECT_WEBHOOK_SECRET: optionalSecretField,
    API_PAYMENT_WEBHOOK_INTERVAL_SECONDS: z.coerce
        .number()
        .int()
        .min(5)
        .max(3_600)
        .default(30),
    PATCHWORK_GENERAL_FUND_RECEIPT_MODE: blankAsDefault(
        z.enum(['non-deductible', 'charitable']).default('non-deductible'),
    ),
    PATCHWORK_GENERAL_FUND_LEGAL_NAME: optionalSecretField,
    PATCHWORK_GENERAL_FUND_EIN: z
        .preprocess(
            (value: unknown) =>
                typeof value === 'string' && value.trim() === '' ?
                    undefined
                :   value,
            z
                .string()
                .regex(/^\d{2}-\d{7}$/u, 'PATCHWORK_GENERAL_FUND_EIN must use the NN-NNNNNNN form.')
                .optional(),
        )
        .optional(),
});

const stripeKeyMode = (key: string): 'test' | 'live' | undefined =>
    /^(sk|rk)_test_/u.test(key) ? 'test'
    : /^(sk|rk)_live_/u.test(key) ? 'live'
    : undefined;

// Checked here because a browser refuses a malformed relay address only when two
// people try to connect.
const isRelayUrl = (value: string): boolean => {
    const match =
        /^turns?:(?:[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?|\[[0-9a-f:.]+\])(?::(\d{1,5}))?(?:\?transport=(?:udp|tcp))?$/iu.exec(
            value,
        );
    if (!match) return false;
    const port = Number(match[1] ?? 3478);
    return port >= 1 && port <= 65_535;
};

const apiSchemaWithRefinements = apiSchema.superRefine((value, context) => {
    if (
        value.API_DATA_SOURCE === 'postgres' &&
        !value.API_DATABASE_URL &&
        !value.DATABASE_URL
    ) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['API_DATABASE_URL'],
            message:
                'API_DATABASE_URL (or DATABASE_URL) is required when API_DATA_SOURCE=postgres.',
        });
    }
    const attachmentFields = [
        'ATTACHMENT_OBJECT_ENDPOINT',
        'ATTACHMENT_OBJECT_ACCESS_KEY',
        'ATTACHMENT_OBJECT_SECRET_KEY',
        'ATTACHMENT_OBJECT_BUCKET',
        'ATTACHMENT_SIGNING_KEY',
        'ATTACHMENT_CLAMD_HOST',
    ] as const;
    const configured = attachmentFields.filter(field => Boolean(value[field]));
    if (
        configured.length > 0 &&
        configured.length !== attachmentFields.length
    ) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['ATTACHMENT_OBJECT_ENDPOINT'],
            message:
                'All private attachment object-store, signing, and ClamAV fields are required together.',
        });
    }
    if (
        value.ATTACHMENT_SIGNING_KEY &&
        value.ATTACHMENT_SIGNING_KEY.length < 32
    ) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['ATTACHMENT_SIGNING_KEY'],
            message: 'ATTACHMENT_SIGNING_KEY must be at least 32 characters.',
        });
    }
    if (value.NOTIFICATION_EMAIL_PROVIDER_KIND === 'brevo' &&
        value.NOTIFICATION_EMAIL_PROVIDER_URL !== 'https://api.brevo.com/v3/smtp/email') {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['NOTIFICATION_EMAIL_PROVIDER_URL'],
            message: 'Brevo delivery requires its official SMTP email API URL.',
        });
    }
    const relayUrls = value.LOCATION_RELAY_URLS;
    if (relayUrls.length > 0 !== Boolean(value.LOCATION_RELAY_SECRET)) {
        const missing =
            relayUrls.length > 0 ?
                'LOCATION_RELAY_SECRET'
            :   'LOCATION_RELAY_URLS';
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: [missing],
            message: `The location relay also requires ${missing}.`,
        });
    }
    if (!relayUrls.every(isRelayUrl)) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['LOCATION_RELAY_URLS'],
            message:
                'LOCATION_RELAY_URLS must be a comma-separated list of turn: or turns: URLs.',
        });
    }
    if (
        value.LOCATION_RELAY_SECRET &&
        !/^\S{32,}$/u.test(value.LOCATION_RELAY_SECRET)
    ) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['LOCATION_RELAY_SECRET'],
            message:
                'LOCATION_RELAY_SECRET must be at least 32 characters without spaces.',
        });
    }
    const stripeFields = [
        'STRIPE_SECRET_KEY',
        'STRIPE_WEBHOOK_SECRET',
        'STRIPE_CONNECT_WEBHOOK_SECRET',
    ] as const;
    const configuredStripe = stripeFields.filter(field => Boolean(value[field]));
    if (
        (configuredStripe.length > 0 || value.PATCHWORK_PAYMENTS_MODE !== 'off') &&
        configuredStripe.length !== stripeFields.length
    ) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['STRIPE_SECRET_KEY'],
            message: `Stripe payments require ${stripeFields.filter(field => !value[field]).join(', ')}.`,
        });
    }
    if (value.STRIPE_SECRET_KEY) {
        const keyMode = stripeKeyMode(value.STRIPE_SECRET_KEY);
        if (!keyMode) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: ['STRIPE_SECRET_KEY'],
                message: 'STRIPE_SECRET_KEY must be a Stripe secret or restricted key.',
            });
        } else if (
            value.PATCHWORK_PAYMENTS_MODE !== 'off' &&
            keyMode !== value.PATCHWORK_PAYMENTS_MODE
        ) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: ['STRIPE_SECRET_KEY'],
                message: `PATCHWORK_PAYMENTS_MODE=${value.PATCHWORK_PAYMENTS_MODE} requires a ${value.PATCHWORK_PAYMENTS_MODE}-mode Stripe key.`,
            });
        }
    }
    for (const field of ['STRIPE_WEBHOOK_SECRET', 'STRIPE_CONNECT_WEBHOOK_SECRET'] as const) {
        if (value[field] && !value[field].startsWith('whsec_')) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: [field],
                message: `${field} must be a Stripe webhook signing secret.`,
            });
        }
    }
    if (configuredStripe.length > 0 && value.API_DATA_SOURCE !== 'postgres') {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['API_DATA_SOURCE'],
            message: 'Stripe payments require API_DATA_SOURCE=postgres.',
        });
    }
    if (value.PATCHWORK_PAYMENTS_MODE === 'live' && value.NODE_ENV !== 'production') {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['PATCHWORK_PAYMENTS_MODE'],
            message: 'PATCHWORK_PAYMENTS_MODE=live is only allowed when NODE_ENV=production.',
        });
    }
    if (
        value.PATCHWORK_GENERAL_FUND_RECEIPT_MODE === 'charitable' &&
        (!value.PATCHWORK_GENERAL_FUND_LEGAL_NAME || !value.PATCHWORK_GENERAL_FUND_EIN)
    ) {
        context.addIssue({
            code: z.ZodIssueCode.custom,
            path: ['PATCHWORK_GENERAL_FUND_RECEIPT_MODE'],
            message: 'Charitable receipts require PATCHWORK_GENERAL_FUND_LEGAL_NAME and PATCHWORK_GENERAL_FUND_EIN.',
        });
    }
    const notificationChannels = [
        ['NOTIFICATION_EMAIL_PROVIDER_URL', 'NOTIFICATION_EMAIL_PROVIDER_TOKEN', 'NOTIFICATION_EMAIL_FROM', 'NOTIFICATION_PROVIDER_WEBHOOK_TOKEN'],
        ['NOTIFICATION_VAPID_SUBJECT', 'NOTIFICATION_VAPID_PUBLIC_KEY', 'NOTIFICATION_VAPID_PRIVATE_KEY'],
        ['NOTIFICATION_FCM_PROJECT_ID', 'NOTIFICATION_FCM_CLIENT_EMAIL', 'NOTIFICATION_FCM_PRIVATE_KEY'],
        ['NOTIFICATION_APNS_KEY_ID', 'NOTIFICATION_APNS_TEAM_ID', 'NOTIFICATION_APNS_PRIVATE_KEY', 'NOTIFICATION_APNS_TOPIC', 'NOTIFICATION_APNS_ENVIRONMENT'],
    ] as const;
    for (const fields of notificationChannels) {
        const configured = fields.filter(field => Boolean(value[field]));
        if (configured.length > 0 && configured.length !== fields.length) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: [fields[0]],
                message: `Enabled notification channel requires ${fields.filter(field => !value[field]).join(', ')}.`,
            });
        }
    }
    for (const fields of [
        ['API_NATIVE_ANDROID_APP_ID', 'API_NATIVE_ANDROID_CERT_SHA256'],
        ['API_NATIVE_IOS_TEAM_ID', 'API_NATIVE_IOS_BUNDLE_ID'],
    ] as const) {
        const missing = fields.filter(field => !value[field]);
        if (missing.length === 1) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: [missing[0]!],
                message: `App links also require ${missing[0]}.`,
            });
        }
    }
    const phoneSettings = [
        ['API_NATIVE_ANDROID_APP_ID', /^[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+$/iu, 'an Android application ID'],
        ['API_NATIVE_ANDROID_CERT_SHA256', /^(?:[0-9A-F]{2}:){31}[0-9A-F]{2}(?:,(?:[0-9A-F]{2}:){31}[0-9A-F]{2})*$/u, 'SHA-256 certificate fingerprints such as AB:CD:…, separated by commas'],
        ['API_NATIVE_IOS_TEAM_ID', /^[A-Z0-9]{10}$/u, 'a ten-character Apple team ID'],
        ['API_NATIVE_IOS_BUNDLE_ID', /^[a-z0-9-]+(?:\.[a-z0-9-]+)+$/iu, 'an iOS bundle ID'],
        ['NOTIFICATION_FCM_PROJECT_ID', /^[a-z][a-z0-9-]{4,28}[a-z0-9]$/u, 'a Firebase project ID'],
        ['NOTIFICATION_FCM_CLIENT_EMAIL', /^[a-z0-9.-]+@[a-z0-9.-]+\.gserviceaccount\.com$/u, 'a Google service account address'],
        ['NOTIFICATION_FCM_PRIVATE_KEY', PEM_PRIVATE_KEY, 'a PEM private key'],
        ['NOTIFICATION_APNS_KEY_ID', /^[A-Z0-9]{10}$/u, 'the 10-character key ID'],
        ['NOTIFICATION_APNS_TEAM_ID', /^[A-Z0-9]{10}$/u, 'the 10-character team ID'],
        ['NOTIFICATION_APNS_PRIVATE_KEY', PEM_PRIVATE_KEY, 'a PEM private key'],
        ['NOTIFICATION_APNS_TOPIC', /^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$/u, "the app's bundle ID"],
        ['NOTIFICATION_APNS_ENVIRONMENT', /^(sandbox|production)$/u, 'sandbox or production'],
    ] as const;
    for (const [field, pattern, expected] of phoneSettings) {
        if (value[field] && !pattern.test(value[field])) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: [field],
                message: `${field} must be ${expected}.`,
            });
        }
    }
});

const indexerSchema = baseSchema
    .merge(atprotoSchema)
    .extend({
        INDEXER_PORT: z.coerce.number().int().min(1).max(65535).default(4100),
        INDEXER_FIREHOSE_URL: z
            .string()
            .url()
            .default('https://jetstream.us-east.bsky.network'),
        INDEXER_JETSTREAM_VERSION: z.enum(['v1', 'v2']).default('v2'),
        INDEXER_PROJECTION_MODE: z
            .enum(['live', 'v2-shadow', 'v2-live'])
            .default('v2-live'),
        JETSTREAM_API_KEY: optionalSecretField,
    })
    .superRefine((value, context) => {
        if (
            value.INDEXER_JETSTREAM_VERSION === 'v2' &&
            !value.JETSTREAM_API_KEY
        ) {
            context.addIssue({
                code: z.ZodIssueCode.custom,
                path: ['JETSTREAM_API_KEY'],
                message:
                    'JETSTREAM_API_KEY is required for Jetstream v2 replay.',
            });
        }
    });

const moderationWorkerSchema = baseSchema.merge(atprotoSchema).extend({
    MODERATION_PORT: z.coerce.number().int().min(1).max(65535).default(4200),
    MODERATION_WORKER_CONCURRENCY: z.coerce
        .number()
        .int()
        .min(1)
        .max(64)
        .default(2),
    MODERATION_RETENTION_INTERVAL_SECONDS: z.coerce
        .number()
        .int()
        .min(60)
        .max(86_400)
        .default(3_600),
    MODERATION_SERVICE_TOKEN: optionalSecretField,
});

type AnySchema = z.ZodTypeAny;

const formatZodErrors = (error: z.ZodError): string => {
    return error.issues
        .map(issue => {
            const path =
                issue.path.length === 0 ? '<root>' : issue.path.join('.');
            return `${path}: ${issue.message}`;
        })
        .join('; ');
};

/**
 * Dynamically load workspace .env files in Node.js environments only.
 * Uses createRequire so the static import graph stays browser-safe for Vite/Rollup.
 */
const loadEnvFiles = (): void => {
    if (typeof globalThis.process?.versions?.node !== 'string') return;
    try {
        // eslint-disable-next-line @typescript-eslint/no-var-requires
        const { createRequire } = globalThis.process.getBuiltinModule?.('node:module')
            ?? { createRequire: undefined };
        if (createRequire) {
            const req = createRequire(import.meta.url);
            req('./env-file.js').loadWorkspaceEnvFiles();
        }
    } catch { /* not available in this runtime */ }
};

const parseEnv = <T extends AnySchema>(
    scope: string,
    schema: T,
): z.infer<T> => {
    loadEnvFiles();
    const result = schema.safeParse(process.env);

    if (!result.success) {
        throw new Error(
            `Invalid ${scope} configuration: ${formatZodErrors(result.error)}`,
        );
    }

    return result.data;
};

export type WebConfig = z.infer<typeof webSchema>;
export type ApiConfig = z.infer<typeof apiSchemaWithRefinements>;
export type IndexerConfig = z.infer<typeof indexerSchema>;
export type ModerationWorkerConfig = z.infer<typeof moderationWorkerSchema>;

export const loadWebConfig = (): WebConfig => parseEnv('web', webSchema);
export const loadApiConfig = (): ApiConfig =>
    parseEnv('api', apiSchemaWithRefinements);
export const loadIndexerConfig = (): IndexerConfig =>
    parseEnv('indexer', indexerSchema);
export const loadModerationWorkerConfig = (): ModerationWorkerConfig =>
    parseEnv('moderation-worker', moderationWorkerSchema);

// ---------------------------------------------------------------------------
// Production startup guards
// ---------------------------------------------------------------------------

export interface ProductionConfigBase {
    NODE_ENV: string;
    ATPROTO_SERVICE_DID: string;
}

export interface ProductionApiConfig extends ProductionConfigBase {
    API_DATA_SOURCE?: string;
    API_DATABASE_URL?: string;
    DATABASE_URL?: string;
    ATPROTO_OAUTH_CLIENT_ID?: string;
    ATPROTO_OAUTH_REDIRECT_URI?: string;
    ATPROTO_SESSION_ENCRYPTION_KEY?: string;
    ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD?: string;
    API_MODERATION_SERVICE_URL?: string;
    API_ROUTING_SERVICE_URL?: string;
    MODERATION_SERVICE_TOKEN?: string;
    ATTACHMENT_OBJECT_ENDPOINT?: string;
    ATTACHMENT_OBJECT_ACCESS_KEY?: string;
    ATTACHMENT_OBJECT_SECRET_KEY?: string;
    ATTACHMENT_OBJECT_BUCKET?: string;
    ATTACHMENT_SIGNING_KEY?: string;
    ATTACHMENT_CLAMD_HOST?: string;
    NOTIFICATION_EMAIL_PROVIDER_KIND?: 'http' | 'brevo';
    NOTIFICATION_EMAIL_REPLY_TO?: string;
    NOTIFICATION_EMAIL_PROVIDER_URL?: string;
    NOTIFICATION_EMAIL_PROVIDER_TOKEN?: string;
    NOTIFICATION_EMAIL_FROM?: string;
    NOTIFICATION_VAPID_SUBJECT?: string;
    NOTIFICATION_VAPID_PUBLIC_KEY?: string;
    NOTIFICATION_VAPID_PRIVATE_KEY?: string;
    NOTIFICATION_PROVIDER_WEBHOOK_TOKEN?: string;
}

export interface AtAuthRuntimeConfig extends ProductionApiConfig {
    API_DATA_SOURCE?: string;
}

export const validateAtAuthRuntimeConfig = (
    config: AtAuthRuntimeConfig,
): void => {
    if (config.NODE_ENV === 'test') {
        return;
    }

    if (config.API_DATA_SOURCE !== 'postgres') {
        throw new Error(
            'FATAL: real AT OAuth requires API_DATA_SOURCE=postgres outside tests.',
        );
    }

    const required: Array<keyof AtAuthRuntimeConfig> = [
        'ATPROTO_OAUTH_CLIENT_ID',
        'ATPROTO_OAUTH_REDIRECT_URI',
        'ATPROTO_SESSION_ENCRYPTION_KEY',
    ];
    const missing = required.filter(key => !config[key]);
    if (missing.length > 0) {
        throw new Error(
            `FATAL: real AT OAuth requires ${missing.join(', ')}.`,
        );
    }
};

/**
 * Validate that a config is safe for production use.
 * Throws with an actionable message if any guard fails.
 */
export const validateProductionConfig = (
    config: ProductionApiConfig,
): void => {
    if (config.NODE_ENV !== 'production') {
        return; // Guards only apply in production
    }

    if (config.API_DATA_SOURCE === 'fixture') {
        throw new Error(
            'FATAL: API_DATA_SOURCE=fixture is not allowed in production. ' +
                'Set API_DATA_SOURCE=postgres and provide a DATABASE_URL.',
        );
    }

    if (!config.API_DATABASE_URL && !config.DATABASE_URL) {
        throw new Error(
            'FATAL: DATABASE_URL or API_DATABASE_URL must be set in production. ' +
                'Provide a valid PostgreSQL connection string.',
        );
    }

    if (
        config.ATPROTO_SERVICE_DID === 'did:example:test-service' ||
        config.ATPROTO_SERVICE_DID.startsWith('did:example:')
    ) {
        throw new Error(
            'FATAL: ATPROTO_SERVICE_DID must not use a did:example: value in production. ' +
                'Set it to your real service DID (e.g. did:web:your-domain.com).',
        );
    }

    if (!config.API_MODERATION_SERVICE_URL || !config.MODERATION_SERVICE_TOKEN) {
        throw new Error(
            'FATAL: API_MODERATION_SERVICE_URL and MODERATION_SERVICE_TOKEN are required in production.',
        );
    }

    if (!config.ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD) {
        throw new Error(
            'FATAL: ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD is required in production.',
        );
    }

    const attachmentRequired: Array<keyof ProductionApiConfig> = [
        'ATTACHMENT_OBJECT_ENDPOINT',
        'ATTACHMENT_OBJECT_ACCESS_KEY',
        'ATTACHMENT_OBJECT_SECRET_KEY',
        'ATTACHMENT_OBJECT_BUCKET',
        'ATTACHMENT_SIGNING_KEY',
        'ATTACHMENT_CLAMD_HOST',
    ];
    const missingAttachments = attachmentRequired.filter(
        key => !config[key],
    );
    if (missingAttachments.length > 0) {
        throw new Error(
            `FATAL: private attachment runtime requires ${missingAttachments.join(', ')}.`,
        );
    }
    const emailKeys: Array<keyof ProductionApiConfig> = [
        'NOTIFICATION_EMAIL_PROVIDER_URL', 'NOTIFICATION_EMAIL_PROVIDER_TOKEN', 'NOTIFICATION_EMAIL_FROM',
    ];
    const pushKeys: Array<keyof ProductionApiConfig> = [
        'NOTIFICATION_VAPID_SUBJECT', 'NOTIFICATION_VAPID_PUBLIC_KEY', 'NOTIFICATION_VAPID_PRIVATE_KEY',
    ];
    const emailEnabled = emailKeys.some(key => Boolean(config[key]));
    const pushEnabled = pushKeys.some(key => Boolean(config[key]));
    const required = [
        ...(emailEnabled ? [...emailKeys, 'NOTIFICATION_PROVIDER_WEBHOOK_TOKEN' as const] : []),
        ...(pushEnabled ? pushKeys : []),
    ];
    const missing = required.filter(key => !config[key]);
    if ((!emailEnabled && !pushEnabled) || missing.length > 0) {
        throw new Error(`FATAL: durable notification delivery requires ${missing.length ? missing.join(', ') : 'at least one complete email or push channel'}.`);
    }

};

/**
 * Validate production config for services that lack API_DATA_SOURCE
 * (indexer, moderation-worker).
 */
export const validateProductionServiceConfig = (
    config: ProductionConfigBase,
): void => {
    if (config.NODE_ENV !== 'production') {
        return;
    }

    if (
        config.ATPROTO_SERVICE_DID === 'did:example:test-service' ||
        config.ATPROTO_SERVICE_DID.startsWith('did:example:')
    ) {
        throw new Error(
            'FATAL: ATPROTO_SERVICE_DID must not use a did:example: value in production. ' +
                'Set it to your real service DID (e.g. did:web:your-domain.com).',
        );
    }
};

export const validateModerationWorkerRuntimeConfig = (config: {
    NODE_ENV: string;
    MODERATION_SERVICE_TOKEN?: string;
}): void => {
    if (config.NODE_ENV === 'production' && !config.MODERATION_SERVICE_TOKEN) {
        throw new Error(
            'FATAL: MODERATION_SERVICE_TOKEN is required in production.',
        );
    }
};

// ---------------------------------------------------------------------------
// Health-check utilities
// ---------------------------------------------------------------------------

import type { HealthStatus } from './contracts.js';

export interface HealthCheck {
    name: string;
    check: () => Promise<{ status: HealthStatus; message?: string }> | { status: HealthStatus; message?: string };
}

/**
 * Run all health checks and compute an aggregate status.
 * Returns 'ok' if all pass, 'degraded' if any are degraded, 'not_ready' if any are not_ready.
 */
export const checkServiceHealth = async (
    checks: HealthCheck[],
): Promise<{
    status: HealthStatus;
    checks: Record<string, { status: HealthStatus; message?: string }>;
}> => {
    const results: Record<string, { status: HealthStatus; message?: string }> =
        {};
    let aggregate: HealthStatus = 'ok';

    for (const { name, check } of checks) {
        try {
            const result = await check();
            results[name] = result;
            if (result.status === 'not_ready') {
                aggregate = 'not_ready';
            } else if (result.status === 'degraded' && aggregate !== 'not_ready') {
                aggregate = 'degraded';
            }
        } catch (error) {
            results[name] = {
                status: 'degraded',
                message:
                    error instanceof Error ?
                        error.message
                    :   'Health check failed',
            };
            if (aggregate !== 'not_ready') {
                aggregate = 'degraded';
            }
        }
    }

    return { status: aggregate, checks: results };
};
