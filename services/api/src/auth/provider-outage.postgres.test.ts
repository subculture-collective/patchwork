import { randomBytes } from 'node:crypto';
import type { ApiConfig } from '@patchwork/shared';
import { Pool } from 'pg';
import { afterAll, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    json,
    lost,
    providerDid,
    providerFetch,
    savedProviderSession,
    workingProvider,
} from './provider-fixtures.js';
import { createAtAuthRuntime } from './runtime.js';
import {
    AesGcmJsonCipher,
    PostgresBrowserSessionRepository,
    PostgresOAuthSessionStore,
} from './session-repository.js';

describe('a provider outage with stored sessions', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
    const key = randomBytes(32);
    let answers = workingProvider();
    // The OAuth library keeps the fetch it finds when it is created.
    vi.stubGlobal('fetch', providerFetch(() => answers));
    const auth = createAtAuthRuntime(
        {
            ATPROTO_OAUTH_CLIENT_ID: 'https://patchwork.example/client.json',
            ATPROTO_OAUTH_REDIRECT_URI: 'https://patchwork.example/oauth/callback',
            ATPROTO_SESSION_ENCRYPTION_KEY: key.toString('base64'),
            API_PUBLIC_ORIGIN: 'https://patchwork.example',
            API_NATIVE_CALLBACK_URLS: '',
        } as ApiConfig,
        pool,
    );
    vi.unstubAllGlobals();
    let token: string;

    const clean = async () => {
        await pool.query('DELETE FROM patchwork_browser_sessions WHERE did = $1', [providerDid]);
        await pool.query('DELETE FROM at_oauth_sessions WHERE did = $1', [providerDid]);
        await pool.query(
            `DELETE FROM account_deactivations WHERE command_id = 'provider-outage-test'`,
        );
    };
    const row = async () =>
        (
            await pool.query(
                `SELECT session_id_hash, expires_at, created_at, revoked_at
                 FROM patchwork_browser_sessions WHERE did = $1`,
                [providerDid],
            )
        ).rows;

    beforeEach(async () => {
        await clean();
        answers = workingProvider();
        await new PostgresOAuthSessionStore(pool, new AesGcmJsonCipher(key)).set(
            providerDid,
            await savedProviderSession(),
        );
        token = await new PostgresBrowserSessionRepository(pool).create(
            providerDid,
            new Date(Date.now() + 60_000),
        );
    });
    afterAll(async () => {
        await clean();
        await pool.end();
    });

    it('refuses writes while the provider is unreachable and leaves the session as it was', async () => {
        const before = await row();
        answers.token = lost('ECONNREFUSED');

        for (const write of [
            auth.aidPostClient,
            auth.directoryResourceClient,
            auth.volunteerProfileClient,
            (value: string) => auth.service.refresh(value),
        ]) {
            await expect(write(token)).rejects.toMatchObject({
                code: 'PDS_UNAVAILABLE',
                retryable: true,
            });
        }
        expect(before).toHaveLength(1);
        expect(await row()).toEqual(before);

        answers = workingProvider();
        await expect(auth.aidPostClient(token)).resolves.toBeDefined();
        expect(await row()).toEqual(before);
    });

    it('still ends a kept session at its time, on revocation and on deactivation', async () => {
        answers.token = json(503, {});
        const unavailable = { code: 'PDS_UNAVAILABLE' };
        const ended = { code: 'SESSION_EXPIRED' };
        const sessions = new PostgresBrowserSessionRepository(pool);

        await expect(auth.aidPostClient(token)).rejects.toMatchObject(unavailable);
        await sessions.revoke(token);
        await expect(auth.aidPostClient(token)).rejects.toMatchObject(ended);

        token = await sessions.create(providerDid, new Date(Date.now() + 60_000));
        await expect(auth.aidPostClient(token)).rejects.toMatchObject(unavailable);
        await pool.query(
            `UPDATE patchwork_browser_sessions SET expires_at = NOW() WHERE did = $1`,
            [providerDid],
        );
        await expect(auth.aidPostClient(token)).rejects.toMatchObject(ended);

        token = await sessions.create(providerDid, new Date(Date.now() + 60_000));
        await expect(auth.aidPostClient(token)).rejects.toMatchObject(unavailable);
        await pool.query(
            `INSERT INTO account_deactivations (
                did_hash, command_id, result, requested_at, retention_until
             ) VALUES (encode(sha256($1::bytea), 'hex'), 'provider-outage-test',
                       '{"status":"deactivated"}', NOW(), NOW() + INTERVAL '1 year')`,
            [Buffer.from(providerDid)],
        );
        await expect(auth.aidPostClient(token)).rejects.toMatchObject(ended);
    });

    it('revokes the session when the provider rejects the refresh token', async () => {
        answers.token = json(400, { error: 'invalid_grant' });
        await expect(auth.aidPostClient(token)).rejects.toMatchObject({ retryable: false });
        expect((await row())[0].revoked_at).not.toBeNull();
    });
});
