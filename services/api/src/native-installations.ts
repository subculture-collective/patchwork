import { createHash } from 'node:crypto';
import type { Pool, PoolClient } from 'pg';
import type {
    NativeInstallationRegistered,
    NativeInstallationRegistration,
} from '@patchwork/shared';
import { PublicHttpError } from './http/error-response.js';

/** A phone that has not registered again for this long stops being a delivery target. */
export const INSTALLATION_TTL_MS = 30 * 24 * 60 * 60_000;
export const MAX_INSTALLATIONS_PER_ACCOUNT = 10;

const sha256 = (value: string): string =>
    createHash('sha256').update(value, 'utf8').digest('hex');

/** Matches patchwork_browser_sessions.session_id_hash. */
export const installationSessionHash = sha256;

const ownershipConflict = () => new PublicHttpError(
    409,
    'INSTALLATION_OWNERSHIP_CONFLICT',
    'That device token is registered to another account.',
);

/**
 * Registers a phone for the account, replacing whatever the phone registered before.
 *
 * The installation ID is a random secret that only the app on that phone holds, so
 * presenting it moves the phone to the caller's account. A device token alone does
 * not: it is refused while another account holds it.
 */
export async function registerInstallation(
    client: PoolClient,
    ownerDid: string,
    sessionToken: string,
    input: NativeInstallationRegistration,
    now = new Date(),
): Promise<NativeInstallationRegistered> {
    const sessionHash = installationSessionHash(sessionToken);
    // Holds the session row, so a sign-out either comes first and is seen here,
    // or waits and then removes the new registration.
    const session = await client.query(
        `SELECT 1 FROM patchwork_browser_sessions
          WHERE session_id_hash = $1 AND did = $2
            AND revoked_at IS NULL AND expires_at > $3
          FOR SHARE`,
        [sessionHash, ownerDid, now],
    );
    if (!session.rowCount) {
        throw new PublicHttpError(
            401, 'SESSION_EXPIRED', 'The Patchwork session is missing or expired.',
        );
    }
    const optIn = await client.query(
        `SELECT 1 FROM account_preferences
          WHERE did = $1 AND notifications::jsonb->'push' = 'true'::jsonb`,
        [ownerDid],
    );
    if (!optIn.rowCount) {
        throw new PublicHttpError(
            409,
            'PUSH_OPT_IN_REQUIRED',
            'Turn on push in notification preferences before registering this phone.',
        );
    }

    const installationHash = sha256(input.installationId);
    const tokenHash = sha256(input.token);
    // A reinstalled app has a new ID and can keep its token.
    await client.query(
        `DELETE FROM notification_installations
          WHERE token_hash = $1 AND installation_id_hash <> $2
            AND (owner_did = $3 OR expires_at <= $4)`,
        [tokenHash, installationHash, ownerDid, now],
    );
    let registered: { id: string; expires_at: Date };
    try {
        // A change of owner also changes the row ID, so nothing queued for the
        // earlier account can match the new registration.
        const result = await client.query<{ id: string; expires_at: Date }>(
            `INSERT INTO notification_installations AS existing (
                owner_did, installation_id_hash, platform, environment, token,
                token_hash, session_id_hash, created_at, updated_at, expires_at
             ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $8, $9)
             ON CONFLICT (installation_id_hash) DO UPDATE SET
                id = CASE WHEN existing.owner_did = EXCLUDED.owner_did
                    THEN existing.id ELSE EXCLUDED.id END,
                created_at = CASE WHEN existing.owner_did = EXCLUDED.owner_did
                    THEN existing.created_at ELSE EXCLUDED.created_at END,
                owner_did = EXCLUDED.owner_did,
                platform = EXCLUDED.platform,
                environment = EXCLUDED.environment,
                token = EXCLUDED.token,
                token_hash = EXCLUDED.token_hash,
                session_id_hash = EXCLUDED.session_id_hash,
                updated_at = EXCLUDED.updated_at,
                expires_at = EXCLUDED.expires_at
             RETURNING id, expires_at`,
            [
                ownerDid, installationHash, input.platform,
                input.platform === 'apns' ? input.environment : null,
                input.token, tokenHash, sessionHash, now,
                new Date(now.getTime() + INSTALLATION_TTL_MS),
            ],
        );
        registered = result.rows[0]!;
    } catch (error) {
        // The installation ID conflict is handled above, so this is the token.
        if ((error as { code?: unknown }).code === '23505') throw ownershipConflict();
        throw error;
    }
    await client.query(
        `DELETE FROM notification_installations WHERE id IN (
            SELECT id FROM notification_installations WHERE owner_did = $1
             ORDER BY id = $2 DESC, updated_at DESC, id
            OFFSET $3
         )`,
        [ownerDid, registered.id, MAX_INSTALLATIONS_PER_ACCOUNT],
    );
    return {
        id: registered.id,
        expiresAt: registered.expires_at.toISOString(),
        // No APNs or FCM sender exists yet (#294, #295).
        deliveryAvailable: false,
    };
}

/** Removes one phone, or all of the account's phones when no installation ID is given. */
export async function removeInstallations(
    client: PoolClient,
    ownerDid: string,
    installationId?: string,
): Promise<number> {
    const result = await client.query(
        `DELETE FROM notification_installations
          WHERE owner_did = $1 AND ($2::text IS NULL OR installation_id_hash = $2)`,
        [ownerDid, installationId ? sha256(installationId) : null],
    );
    return result.rowCount ?? 0;
}

/**
 * Ends what a session registered, even when that session has already expired and its
 * row is gone. Native sessions last an hour, so a sign-out often comes after expiry.
 */
export async function endInstallationsForSession(
    pool: Pool,
    sessionToken: string,
): Promise<void> {
    await pool.query(
        'DELETE FROM notification_installations WHERE session_id_hash = $1',
        [installationSessionHash(sessionToken)],
    );
}
