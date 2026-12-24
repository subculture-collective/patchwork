import { describe, expect, it, vi } from 'vitest';
import {
    loadApiConfig,
    loadIndexerConfig,
    validateProductionConfig,
    validateProductionServiceConfig,
    validateAtAuthRuntimeConfig,
    validateModerationWorkerRuntimeConfig,
    checkServiceHealth,
} from './config.js';

const productionAttachmentConfig = {
    ATTACHMENT_OBJECT_ENDPOINT: 'http://objects:9000',
    ATTACHMENT_OBJECT_ACCESS_KEY: 'attachment-access',
    ATTACHMENT_OBJECT_SECRET_KEY: 'attachment-secret',
    ATTACHMENT_OBJECT_BUCKET: 'private-attachments',
    ATTACHMENT_SIGNING_KEY: 'attachment-signing-key-at-least-32-characters',
    ATTACHMENT_CLAMD_HOST: 'clamav',
};

const productionNotificationConfig = {
    NOTIFICATION_EMAIL_PROVIDER_URL: 'https://email.example.test/send',
    NOTIFICATION_EMAIL_PROVIDER_TOKEN: 'email-provider-secret',
    NOTIFICATION_EMAIL_FROM: 'notifications@example.test',
    NOTIFICATION_VAPID_SUBJECT: 'mailto:security@example.test',
    NOTIFICATION_VAPID_PUBLIC_KEY: 'test-vapid-public-key',
    NOTIFICATION_VAPID_PRIVATE_KEY: 'test-vapid-private-key',
    NOTIFICATION_PROVIDER_WEBHOOK_TOKEN: 'provider-webhook-secret',
};

describe('config schema', () => {
    it('fails fast with a clear message for invalid DID', () => {
        const previous = process.env.ATPROTO_SERVICE_DID;
        process.env.ATPROTO_SERVICE_DID = 'not-a-did';

        expect(() => loadApiConfig()).toThrowError(/ATPROTO_SERVICE_DID/);

        if (previous === undefined) {
            delete process.env.ATPROTO_SERVICE_DID;
        } else {
            process.env.ATPROTO_SERVICE_DID = previous;
        }
    });

    it('requires API_DATABASE_URL (or DATABASE_URL) when API_DATA_SOURCE is postgres', () => {
        const previousSource = process.env.API_DATA_SOURCE;
        const previousApiDatabaseUrl = process.env.API_DATABASE_URL;
        const previousDatabaseUrl = process.env.DATABASE_URL;
        const previousDid = process.env.ATPROTO_SERVICE_DID;

        process.env.API_DATA_SOURCE = 'postgres';
        process.env.API_DATABASE_URL = '';
        process.env.DATABASE_URL = '';
        process.env.ATPROTO_SERVICE_DID = 'did:example:test-service';

        expect(() => loadApiConfig()).toThrowError(
            /API_DATABASE_URL \(or DATABASE_URL\) is required/,
        );

        process.env.API_DATA_SOURCE = previousSource;

        if (previousApiDatabaseUrl === undefined) {
            delete process.env.API_DATABASE_URL;
        } else {
            process.env.API_DATABASE_URL = previousApiDatabaseUrl;
        }

        if (previousDatabaseUrl === undefined) {
            delete process.env.DATABASE_URL;
        } else {
            process.env.DATABASE_URL = previousDatabaseUrl;
        }

        if (previousDid === undefined) {
            delete process.env.ATPROTO_SERVICE_DID;
        } else {
            process.env.ATPROTO_SERVICE_DID = previousDid;
        }
    });

    it('loads push-only and email-only environments and rejects partial enabled channels', () => {
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'fixture');
            vi.stubEnv('API_DATABASE_URL', '');
            vi.stubEnv('DATABASE_URL', '');
            for (const [key, value] of Object.entries(productionNotificationConfig)) vi.stubEnv(key, value);
            for (const key of ['NOTIFICATION_EMAIL_PROVIDER_URL', 'NOTIFICATION_EMAIL_PROVIDER_TOKEN', 'NOTIFICATION_EMAIL_FROM', 'NOTIFICATION_PROVIDER_WEBHOOK_TOKEN']) vi.stubEnv(key, '');
            expect(loadApiConfig().NOTIFICATION_VAPID_PUBLIC_KEY).toBe('test-vapid-public-key');
            vi.stubEnv('NOTIFICATION_VAPID_PRIVATE_KEY', '');
            expect(() => loadApiConfig()).toThrow(/NOTIFICATION_VAPID_PRIVATE_KEY/);
            for (const [key, value] of Object.entries(productionNotificationConfig)) vi.stubEnv(key, key.startsWith('NOTIFICATION_VAPID_') ? '' : value);
            expect(loadApiConfig().NOTIFICATION_EMAIL_FROM).toBe('notifications@example.test');
            vi.stubEnv('NOTIFICATION_PROVIDER_WEBHOOK_TOKEN', '');
            expect(() => loadApiConfig()).toThrow(/NOTIFICATION_PROVIDER_WEBHOOK_TOKEN/);
        } finally { vi.unstubAllEnvs(); }
    });

    it('keeps payments off by default and validates Stripe credentials as a set', () => {
        const testStripe = {
            STRIPE_SECRET_KEY: 'sk_test_patchwork',
            STRIPE_WEBHOOK_SECRET: 'whsec_platform',
            STRIPE_CONNECT_WEBHOOK_SECRET: 'whsec_connect',
        };
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'postgres');
            vi.stubEnv('API_DATABASE_URL', 'postgresql://patchwork@localhost:5432/patchwork');
            for (const key of [...Object.keys(testStripe), 'PATCHWORK_PAYMENTS_MODE', 'PATCHWORK_GENERAL_FUND_RECEIPT_MODE', 'PATCHWORK_GENERAL_FUND_LEGAL_NAME', 'PATCHWORK_GENERAL_FUND_EIN']) vi.stubEnv(key, '');
            expect(loadApiConfig()).toMatchObject({
                PATCHWORK_PAYMENTS_MODE: 'off',
                PATCHWORK_GENERAL_FUND_RECEIPT_MODE: 'non-deductible',
            });

            vi.stubEnv('PATCHWORK_PAYMENTS_MODE', 'test');
            expect(() => loadApiConfig()).toThrow(/STRIPE_SECRET_KEY, STRIPE_WEBHOOK_SECRET, STRIPE_CONNECT_WEBHOOK_SECRET/);
            for (const [key, value] of Object.entries(testStripe)) vi.stubEnv(key, value);
            expect(loadApiConfig().PATCHWORK_PAYMENTS_MODE).toBe('test');

            vi.stubEnv('STRIPE_CONNECT_WEBHOOK_SECRET', '');
            vi.stubEnv('PATCHWORK_PAYMENTS_MODE', 'off');
            expect(() => loadApiConfig()).toThrow(/STRIPE_CONNECT_WEBHOOK_SECRET/);
            vi.stubEnv('STRIPE_CONNECT_WEBHOOK_SECRET', 'connect-secret');
            expect(() => loadApiConfig()).toThrow(/webhook signing secret/);
            vi.stubEnv('STRIPE_CONNECT_WEBHOOK_SECRET', 'whsec_connect');
            vi.stubEnv('STRIPE_SECRET_KEY', 'pk_test_publishable');
            expect(() => loadApiConfig()).toThrow(/secret or restricted key/);

            vi.stubEnv('STRIPE_SECRET_KEY', 'sk_test_patchwork');
            vi.stubEnv('API_DATA_SOURCE', 'fixture');
            expect(() => loadApiConfig()).toThrow(/API_DATA_SOURCE=postgres/);
        } finally { vi.unstubAllEnvs(); }
    });

    it.each([
        ['FCM', {
            NOTIFICATION_FCM_PROJECT_ID: 'fictional-project',
            NOTIFICATION_FCM_CLIENT_EMAIL: 'sender@fictional-project.iam.gserviceaccount.com',
            NOTIFICATION_FCM_PRIVATE_KEY: '-----BEGIN PRIVATE KEY-----\\nZmljdGlvbmFs\\n-----END PRIVATE KEY-----\\n',
        }],
        ['APNs', {
            NOTIFICATION_APNS_KEY_ID: 'FICTKEY001',
            NOTIFICATION_APNS_TEAM_ID: 'FICTTEAM01',
            NOTIFICATION_APNS_PRIVATE_KEY: '-----BEGIN PRIVATE KEY-----\\nZmljdGlvbmFs\\n-----END PRIVATE KEY-----\\n',
            NOTIFICATION_APNS_TOPIC: 'org.example.patchwork',
            NOTIFICATION_APNS_ENVIRONMENT: 'sandbox',
        }],
    ])('takes the %s settings as a whole and never prints their values', (sender, values: Record<string, string>) => {
        const load = (changed: Record<string, string> = {}) => {
            for (const [key, value] of Object.entries({ ...values, ...changed })) vi.stubEnv(key, value);
            return loadApiConfig() as unknown as Record<string, unknown>;
        };
        const key = `NOTIFICATION_${sender.toUpperCase()}_PRIVATE_KEY`;
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'postgres');
            vi.stubEnv('API_DATABASE_URL', 'postgresql://patchwork:fictional@db.example.test/patchwork');
            // Provider key files write the line breaks as \\n.
            expect(load()[key]).toBe('-----BEGIN PRIVATE KEY-----\nZmljdGlvbmFs\n-----END PRIVATE KEY-----');
            const off = load(Object.fromEntries(Object.keys(values).map(name => [name, ''])));
            expect(off[key]).toBeUndefined();
            for (const name of Object.keys(values)) {
                for (const bad of ['', 'canary value/../elsewhere']) {
                    let message = '';
                    try { load({ [name]: bad }); } catch (error) { message = (error as Error).message; }
                    expect(message).toContain(name);
                    expect(message).not.toMatch(/canary|ZmljdGlvbmFs|sender@|FICT|org\.example/u);
                }
            }
        } finally { vi.unstubAllEnvs(); }
    });

    it('takes the app link identifiers in pairs and checks their form', () => {
        const certificate = Array(32).fill('AB').join(':');
        const values = {
            API_NATIVE_ANDROID_APP_ID: 'org.example.app', API_NATIVE_ANDROID_CERT_SHA256: `${certificate},${certificate}`,
            API_NATIVE_IOS_TEAM_ID: 'ABCDE12345', API_NATIVE_IOS_BUNDLE_ID: 'org.example.app',
        };
        const load = (changed: Partial<typeof values> = {}) => {
            for (const [key, value] of Object.entries({ ...values, ...changed })) vi.stubEnv(key, value);
            return loadApiConfig();
        };
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'fixture');
            expect(load()).toMatchObject(values);
            expect(load({ API_NATIVE_IOS_TEAM_ID: '', API_NATIVE_IOS_BUNDLE_ID: ' ' }).API_NATIVE_IOS_TEAM_ID).toBeUndefined();
            for (const key of Object.keys(values)) {
                expect(() => load({ [key]: '' })).toThrow(key);
                expect(() => load({ [key]: 'not valid' })).toThrow(key);
            }
        } finally { vi.unstubAllEnvs(); }
    });

    it('takes the location relay as a whole and never prints its values', () => {
        const urls = 'turn:relay.example.org:3478?transport=udp, turns:relay.example.org:443?transport=tcp';
        const secret = 'fictional-relay-secret-for-tests-only';
        const load = (relayUrls: string, relaySecret: string) => {
            vi.stubEnv('LOCATION_RELAY_URLS', relayUrls);
            vi.stubEnv('LOCATION_RELAY_SECRET', relaySecret);
            return loadApiConfig();
        };
        const refusal = (relayUrls: string, relaySecret: string): string => {
            try { load(relayUrls, relaySecret); } catch (error) { return (error as Error).message; }
            throw new Error('The configuration was accepted.');
        };
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'fixture');
            expect(load(' ', '')).toMatchObject({ LOCATION_RELAY_URLS: [] });
            expect(load(' ', '').LOCATION_RELAY_SECRET).toBeUndefined();
            expect(load(urls, secret)).toMatchObject({
                LOCATION_RELAY_URLS: [
                    'turn:relay.example.org:3478?transport=udp',
                    'turns:relay.example.org:443?transport=tcp',
                ],
                LOCATION_RELAY_SECRET: secret,
            });
            expect(load('turn:[2001:db8::1]:3478', secret).LOCATION_RELAY_URLS).toHaveLength(1);

            expect(refusal(urls, '')).toMatch(/requires LOCATION_RELAY_SECRET/);
            const withoutUrls = refusal('', secret);
            expect(withoutUrls).toMatch(/requires LOCATION_RELAY_URLS/);
            expect(withoutUrls).not.toContain(secret);
            for (const bad of [
                `${urls},`, 'https://relay.example.org', 'stun:relay.example.org',
                'turn:?transport=udp', 'turn:member:hidden@relay.example.org', 'turn:relay.example.org:70000',
                'turn:relay.example.org?transport=tls',
            ]) {
                const message = refusal(bad, secret);
                expect(message).toMatch(/LOCATION_RELAY_URLS must be/);
                expect(message).not.toContain(bad);
                expect(message).not.toContain(secret);
            }
            for (const bad of ['too-short', `${secret} with spaces`]) {
                const message = refusal(urls, bad);
                expect(message).toMatch(/LOCATION_RELAY_SECRET must be/);
                expect(message).not.toContain(bad);
            }
        } finally { vi.unstubAllEnvs(); }
    });

    it('allows live payments only in production with a live key', () => {
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'postgres');
            vi.stubEnv('API_DATABASE_URL', 'postgresql://patchwork@localhost:5432/patchwork');
            vi.stubEnv('STRIPE_WEBHOOK_SECRET', 'whsec_platform');
            vi.stubEnv('STRIPE_CONNECT_WEBHOOK_SECRET', 'whsec_connect');
            vi.stubEnv('PATCHWORK_PAYMENTS_MODE', 'live');
            vi.stubEnv('STRIPE_SECRET_KEY', 'sk_test_patchwork');
            vi.stubEnv('NODE_ENV', 'production');
            expect(() => loadApiConfig()).toThrow(/live-mode Stripe key/);
            vi.stubEnv('STRIPE_SECRET_KEY', 'rk_live_patchwork');
            expect(loadApiConfig().PATCHWORK_PAYMENTS_MODE).toBe('live');
            vi.stubEnv('NODE_ENV', 'development');
            expect(() => loadApiConfig()).toThrow(/only allowed when NODE_ENV=production/);
            vi.stubEnv('PATCHWORK_PAYMENTS_MODE', 'test');
            expect(() => loadApiConfig()).toThrow(/test-mode Stripe key/);
        } finally { vi.unstubAllEnvs(); }
    });

    it('requires a legal name and EIN before issuing charitable receipts', () => {
        try {
            vi.stubEnv('ATPROTO_SERVICE_DID', 'did:web:patchwork-test.example.com');
            vi.stubEnv('API_DATA_SOURCE', 'fixture');
            vi.stubEnv('PATCHWORK_GENERAL_FUND_RECEIPT_MODE', 'charitable');
            vi.stubEnv('PATCHWORK_GENERAL_FUND_LEGAL_NAME', '');
            vi.stubEnv('PATCHWORK_GENERAL_FUND_EIN', '');
            expect(() => loadApiConfig()).toThrow(/LEGAL_NAME and PATCHWORK_GENERAL_FUND_EIN/);
            vi.stubEnv('PATCHWORK_GENERAL_FUND_LEGAL_NAME', 'Subcult Example Fund');
            vi.stubEnv('PATCHWORK_GENERAL_FUND_EIN', '123456789');
            expect(() => loadApiConfig()).toThrow(/NN-NNNNNNN/);
            vi.stubEnv('PATCHWORK_GENERAL_FUND_EIN', '12-3456789');
            expect(loadApiConfig().PATCHWORK_GENERAL_FUND_EIN).toBe('12-3456789');
        } finally { vi.unstubAllEnvs(); }
    });

    it('requires an API key only for Jetstream v2 replay', () => {
        const previousVersion = process.env.INDEXER_JETSTREAM_VERSION;
        const previousKey = process.env.JETSTREAM_API_KEY;
        const previousDid = process.env.ATPROTO_SERVICE_DID;

        try {
            process.env.ATPROTO_SERVICE_DID = 'did:example:test-service';
            process.env.INDEXER_JETSTREAM_VERSION = 'v1';
            delete process.env.JETSTREAM_API_KEY;
            expect(() => loadIndexerConfig()).not.toThrow();

            process.env.INDEXER_JETSTREAM_VERSION = 'v2';
            expect(() => loadIndexerConfig()).toThrow(/JETSTREAM_API_KEY/);

            process.env.JETSTREAM_API_KEY = 'test-replay-key';
            expect(loadIndexerConfig().JETSTREAM_API_KEY).toBe(
                'test-replay-key',
            );
        } finally {
            if (previousVersion === undefined) {
                delete process.env.INDEXER_JETSTREAM_VERSION;
            } else {
                process.env.INDEXER_JETSTREAM_VERSION = previousVersion;
            }
            if (previousKey === undefined) {
                delete process.env.JETSTREAM_API_KEY;
            } else {
                process.env.JETSTREAM_API_KEY = previousKey;
            }
            if (previousDid === undefined) {
                delete process.env.ATPROTO_SERVICE_DID;
            } else {
                process.env.ATPROTO_SERVICE_DID = previousDid;
            }
        }
    });
});

describe('validateModerationWorkerRuntimeConfig', () => {
    it('requires a service credential in production', () => {
        expect(() =>
            validateModerationWorkerRuntimeConfig({ NODE_ENV: 'production' }),
        ).toThrow(/MODERATION_SERVICE_TOKEN/);
        expect(() =>
            validateModerationWorkerRuntimeConfig({
                NODE_ENV: 'production',
                MODERATION_SERVICE_TOKEN: 'configured-secret',
            }),
        ).not.toThrow();
    });
});

describe('validateAtAuthRuntimeConfig', () => {
    it('allows fixture auth only in test mode', () => {
        expect(() =>
            validateAtAuthRuntimeConfig({
                NODE_ENV: 'test',
                ATPROTO_SERVICE_DID: 'did:example:test-service',
                API_DATA_SOURCE: 'fixture',
            }),
        ).not.toThrow();
    });

    it('rejects fixture auth outside tests', () => {
        expect(() =>
            validateAtAuthRuntimeConfig({
                NODE_ENV: 'development',
                ATPROTO_SERVICE_DID: 'did:example:test-service',
                API_DATA_SOURCE: 'fixture',
            }),
        ).toThrow(/API_DATA_SOURCE=postgres/);
    });

    it('requires OAuth metadata and encryption configuration', () => {
        expect(() =>
            validateAtAuthRuntimeConfig({
                NODE_ENV: 'development',
                ATPROTO_SERVICE_DID: 'did:example:test-service',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
                API_MODERATION_SERVICE_URL: 'http://moderation:4200',
                MODERATION_SERVICE_TOKEN: 'service-secret',
                ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret',
            }),
        ).toThrow(/ATPROTO_OAUTH_CLIENT_ID/);
    });

    it('accepts a complete persistent OAuth configuration', () => {
        expect(() =>
            validateAtAuthRuntimeConfig({
                NODE_ENV: 'development',
                ATPROTO_SERVICE_DID: 'did:example:test-service',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
                ATPROTO_OAUTH_CLIENT_ID:
                    'https://patchwork.example/oauth/client-metadata.json',
                ATPROTO_OAUTH_REDIRECT_URI:
                    'https://patchwork.example/oauth/callback',
                ATPROTO_SESSION_ENCRYPTION_KEY: 'encoded-key',
            }),
        ).not.toThrow();
    });
});

describe('validateProductionConfig', () => {
    it('does nothing when NODE_ENV is not production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'development',
                ATPROTO_SERVICE_DID: 'did:example:test-service',
                API_DATA_SOURCE: 'fixture',
            }),
        ).not.toThrow();
    });

    it('throws when fixture mode is used in production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:prod.example.com',
                API_DATA_SOURCE: 'fixture',
                DATABASE_URL: 'postgresql://localhost/db',
            }),
        ).toThrowError(/API_DATA_SOURCE=fixture is not allowed in production/);
    });

    it('throws when no DATABASE_URL is set in production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:prod.example.com',
                API_DATA_SOURCE: 'postgres',
            }),
        ).toThrowError(
            /DATABASE_URL or API_DATABASE_URL must be set in production/,
        );
    });

    it('throws when ATPROTO_SERVICE_DID uses did:example: in production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:example:test-service',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/db',
            }),
        ).toThrowError(
            /ATPROTO_SERVICE_DID must not use a did:example: value in production/,
        );
    });

    it('passes with valid production config', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
                API_MODERATION_SERVICE_URL: 'http://moderation:4200',
                MODERATION_SERVICE_TOKEN: 'service-secret',
                ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret',
                ...productionAttachmentConfig,
                ...productionNotificationConfig,
            }),
        ).not.toThrow();
    });

    it('requires the moderation service boundary in production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
            }),
        ).toThrow(/API_MODERATION_SERVICE_URL/);
    });

    it('accepts API_DATABASE_URL as alternative to DATABASE_URL', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
                API_DATA_SOURCE: 'postgres',
                API_DATABASE_URL: 'postgresql://localhost/patchwork',
                API_MODERATION_SERVICE_URL: 'http://moderation:4200',
                MODERATION_SERVICE_TOKEN: 'service-secret',
                ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret',
                ...productionAttachmentConfig,
                ...productionNotificationConfig,
            }),
        ).not.toThrow();
    });

    it('requires the private object store and malware scanner in production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
                API_MODERATION_SERVICE_URL: 'http://moderation:4200',
                MODERATION_SERVICE_TOKEN: 'service-secret',
                ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret',
            }),
        ).toThrow(/private attachment runtime requires/);
    });

    it('allows a complete email channel independently of push and vice versa', () => {
        const base = {
            NODE_ENV: 'production', ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
            API_DATA_SOURCE: 'postgres', DATABASE_URL: 'postgresql://localhost/patchwork',
            API_MODERATION_SERVICE_URL: 'http://moderation:4200', MODERATION_SERVICE_TOKEN: 'service-secret',
            ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret', ...productionAttachmentConfig,
        };
        expect(() => validateProductionConfig({ ...base, ...productionNotificationConfig,
            NOTIFICATION_VAPID_SUBJECT: '', NOTIFICATION_VAPID_PUBLIC_KEY: '', NOTIFICATION_VAPID_PRIVATE_KEY: '',
        })).not.toThrow();
        expect(() => validateProductionConfig({ ...base, ...productionNotificationConfig,
            NOTIFICATION_EMAIL_PROVIDER_URL: '', NOTIFICATION_EMAIL_PROVIDER_TOKEN: '', NOTIFICATION_EMAIL_FROM: '', NOTIFICATION_PROVIDER_WEBHOOK_TOKEN: '',
        })).not.toThrow();
    });

    it('requires complete email, push, and feedback configuration in production', () => {
        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
                API_MODERATION_SERVICE_URL: 'http://moderation:4200',
                MODERATION_SERVICE_TOKEN: 'service-secret',
                ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret',
                ...productionAttachmentConfig,
            }),
        ).toThrow(/durable notification delivery requires/);

        expect(() =>
            validateProductionConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:patchwork.example.com',
                API_DATA_SOURCE: 'postgres',
                DATABASE_URL: 'postgresql://localhost/patchwork',
                API_MODERATION_SERVICE_URL: 'http://moderation:4200',
                MODERATION_SERVICE_TOKEN: 'service-secret',
                ATPROTO_ACCOUNT_PDS_ADMIN_PASSWORD: 'pds-admin-secret',
                ...productionAttachmentConfig,
                ...productionNotificationConfig,
                NOTIFICATION_VAPID_PRIVATE_KEY: '',
            }),
        ).toThrow(/durable notification delivery requires/);
    });
});

describe('validateProductionServiceConfig', () => {
    it('does nothing when NODE_ENV is not production', () => {
        expect(() =>
            validateProductionServiceConfig({
                NODE_ENV: 'development',
                ATPROTO_SERVICE_DID: 'did:example:test',
            }),
        ).not.toThrow();
    });

    it('throws for did:example: in production', () => {
        expect(() =>
            validateProductionServiceConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:example:bad',
            }),
        ).toThrowError(/did:example:/);
    });

    it('passes with valid production DID', () => {
        expect(() =>
            validateProductionServiceConfig({
                NODE_ENV: 'production',
                ATPROTO_SERVICE_DID: 'did:web:indexer.example.com',
            }),
        ).not.toThrow();
    });
});

describe('checkServiceHealth', () => {
    it('returns ok when all checks pass', async () => {
        const result = await checkServiceHealth([
            { name: 'db', check: () => ({ status: 'ok' }) },
            { name: 'cache', check: () => ({ status: 'ok' }) },
        ]);
        expect(result.status).toBe('ok');
        expect(result.checks['db']?.status).toBe('ok');
        expect(result.checks['cache']?.status).toBe('ok');
    });

    it('returns degraded when any check is degraded', async () => {
        const result = await checkServiceHealth([
            { name: 'db', check: () => ({ status: 'ok' }) },
            {
                name: 'cache',
                check: () => ({
                    status: 'degraded',
                    message: 'high latency',
                }),
            },
        ]);
        expect(result.status).toBe('degraded');
    });

    it('returns not_ready when any check is not_ready', async () => {
        const result = await checkServiceHealth([
            {
                name: 'db',
                check: () => ({
                    status: 'not_ready',
                    message: 'connecting',
                }),
            },
            { name: 'cache', check: () => ({ status: 'degraded' }) },
        ]);
        expect(result.status).toBe('not_ready');
    });

    it('handles async checks', async () => {
        const result = await checkServiceHealth([
            {
                name: 'db',
                check: async () => ({ status: 'ok' as const }),
            },
        ]);
        expect(result.status).toBe('ok');
    });

    it('catches errors in checks and marks them degraded', async () => {
        const result = await checkServiceHealth([
            {
                name: 'db',
                check: () => {
                    throw new Error('connection refused');
                },
            },
        ]);
        expect(result.status).toBe('degraded');
        expect(result.checks['db']?.message).toBe('connection refused');
    });

    it('returns ok for empty checks array', async () => {
        const result = await checkServiceHealth([]);
        expect(result.status).toBe('ok');
    });
});
