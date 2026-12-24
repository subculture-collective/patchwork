import type { Pool, PoolClient } from 'pg';
import { z } from 'zod';
import { PublicHttpError } from './http/error-response.js';
import type { ModerationMark } from '@patchwork/shared';
import type { IdempotentCommand, IdempotentResponse } from './http/idempotency-store.js';

const sourceResult = z.object({
    uri: z.string(), cid: z.string().min(1),
    record: z.object({ title: z.string().min(1).max(140), status: z.enum(['open', 'in-progress', 'resolved', 'closed']),
        postType: z.enum(['request', 'offer']).default('request') }),
});
const sourcePaths = new Set(['/at/aid-posts', '/at/aid-posts/close', '/at/aid-posts/status/reconcile']);

/** Called inside the command transaction: a successful response and its receipt commit together. */
export async function recordAuthoringReceipt(client: PoolClient, command: IdempotentCommand, response: IdempotentResponse) {
    if (!sourcePaths.has(command.pathname) || response.statusCode < 200 || response.statusCode >= 300) return;
    if (command.method === 'DELETE') {
        const body = z.object({ uri: z.string() }).parse(command.body);
        await client.query('UPDATE aid_authoring_receipts SET deleted_at = NOW() WHERE post_uri = $1 AND owner_did = $2', [body.uri, command.actorDid]);
        return;
    }
    if (command.method !== 'POST' && command.method !== 'PUT') return;
    const result = sourceResult.parse(response.body);
    if (!result.uri.startsWith(`at://${command.actorDid}/app.patchwork.aid.post/`)) throw new Error('Authoring receipt owner mismatch');
    if (command.pathname === '/at/aid-posts/status/reconcile') {
        // Another reconciliation can finish between the checkpoint and this transaction.
        const current = await client.query(
            `SELECT 1 FROM request_workflows WHERE post_uri = $1 AND public_cid = $2
             AND public_status = $3 AND public_sync_state = 'synced' FOR UPDATE`,
            [result.uri, result.cid, result.record.status],
        );
        if (!current.rowCount) return;
    }
    if (command.method === 'POST' && command.pathname === '/at/aid-posts') {
        const privateStatus = { open: 'open', 'in-progress': 'in_progress', resolved: 'resolved', closed: 'archived' }[result.record.status];
        await client.query(`INSERT INTO request_workflows (post_uri, requester_did, current_status,
            create_command_id, retention_until, created_at, updated_at,
            public_status, public_cid, public_synced_at, public_sync_state, post_type)
            VALUES ($1, $2, $3, $4, NOW() + INTERVAL '365 days', NOW(), NOW(), $5, $6, NOW(), 'synced', $7)
            ON CONFLICT (post_uri) DO NOTHING`,
            [result.uri, command.actorDid, privateStatus, `authoring:${result.uri}`, result.record.status, result.cid, result.record.postType]);
    }
    await client.query(`INSERT INTO aid_authoring_receipts (post_uri, owner_did, title, source_cid, public_status)
        VALUES ($1, $2, $3, $4, $5) ON CONFLICT (post_uri) DO UPDATE SET
        title = EXCLUDED.title, source_cid = EXCLUDED.source_cid, public_status = EXCLUDED.public_status,
        source_written_at = NOW(), deleted_at = NULL, retention_until = NOW() + INTERVAL '365 days'`,
        [result.uri, command.actorDid, result.record.title, result.cid, result.record.status]);
}

export class AuthoringReceiptService {
    constructor(private readonly pool: Pool) {}

    async list(ownerDid: string, params: URLSearchParams) {
        const page = Number(params.get('page') ?? 1);
        if (!Number.isSafeInteger(page) || page < 1 || page > 10000) throw new PublicHttpError(400, 'INVALID_QUERY', 'Invalid request page.');
        const uri = params.get('uri');
        const result = await this.pool.query<{
            sync_state: string | null; sync_error: string | null;
            total: string; uri: string | null; title: string | null; status: string | null;
            source_cid: string | null; projected_cid: string | null; source_written_at: Date | null; post_type: 'request' | 'offer' | null;
            moderation_visibility: ModerationMark | null;
        }>(`WITH owned AS (
            SELECT r.post_uri AS uri, r.title, COALESCE(w.current_status, r.public_status) AS status,
                r.source_cid, p.cid AS projected_cid, r.source_written_at,
                COALESCE(p.post_type, w.post_type) AS post_type, w.public_sync_state AS sync_state, w.public_sync_error_code AS sync_error
            FROM aid_authoring_receipts r
            LEFT JOIN request_workflows w ON w.post_uri = r.post_uri
            LEFT JOIN indexer_aid_post_projections p ON p.uri = r.post_uri
            WHERE r.owner_did = $1 AND r.deleted_at IS NULL AND r.retention_until > NOW()
            UNION ALL
            SELECT p.uri, p.title, COALESCE(w.current_status, p.status), p.cid, p.cid, p.record_updated_at, p.post_type, w.public_sync_state, w.public_sync_error_code
            FROM indexer_aid_post_projections p LEFT JOIN request_workflows w ON w.post_uri = p.uri
            WHERE split_part(p.uri, '/', 3) = $1
                AND NOT EXISTS (SELECT 1 FROM aid_authoring_receipts r WHERE r.post_uri = p.uri)
            UNION ALL
            SELECT w.post_uri, CASE w.post_type WHEN 'offer' THEN 'Offer' ELSE 'Request' END, w.current_status, w.public_cid, NULL, w.updated_at, w.post_type, w.public_sync_state, w.public_sync_error_code
            FROM request_workflows w
            WHERE w.requester_did = $1 AND (w.retention_until IS NULL OR w.retention_until > NOW())
                AND NOT EXISTS (SELECT 1 FROM aid_authoring_receipts r WHERE r.post_uri = w.post_uri)
                AND NOT EXISTS (SELECT 1 FROM indexer_aid_post_projections p WHERE p.uri = w.post_uri)
        ), filtered AS (SELECT * FROM owned WHERE ($2::text IS NULL OR uri = $2)),
        page AS (SELECT * FROM filtered ORDER BY source_written_at DESC, uri LIMIT 20 OFFSET $3)
        SELECT totals.total, page.*, m.visibility AS moderation_visibility FROM (SELECT COUNT(*) AS total FROM filtered) totals LEFT JOIN page ON TRUE
        LEFT JOIN moderation_queue_items m ON m.subject_uri = page.uri AND m.visibility <> 'visible'
        ORDER BY page.source_written_at DESC, page.uri`,
        [ownerDid, uri, (page - 1) * 20]);
        const total = Number(result.rows[0]?.total ?? 0);
        return { page, pageSize: 20, total, hasNextPage: page * 20 < total,
            requests: result.rows.filter(row => row.uri).map(row => ({
                uri: row.uri!, title: row.title!, status: row.status!, postType: row.post_type ?? 'request', sourceCid: row.source_cid,
                sourceWrittenAt: row.source_written_at?.toISOString(),
                publicationState: row.sync_state === 'failed'
                    ? (row.sync_error === 'REVISION_CONFLICT' ? 'conflict' : 'failed')
                    : row.sync_state === 'pending' ? 'sync_pending'
                    : row.source_cid && row.source_cid === row.projected_cid ? 'projected' : 'indexing',
                publication: !['failed', 'pending'].includes(row.sync_state ?? '') && row.source_cid && row.source_cid === row.projected_cid ? 'projected' as const : 'pending' as const,
                ...(row.moderation_visibility ? { moderationVisibility: row.moderation_visibility } : {}),
            })),
        };
    }

    async projection(postUri: string, sourceCid?: string) {
        const result = await this.pool.query<{ expected_cid: string | null; cid: string | null; projected_at: Date | null }>(
            `SELECT expected.expected_cid, p.cid, p.projected_at FROM
                (SELECT COALESCE((SELECT source_cid FROM aid_authoring_receipts WHERE post_uri = $1 AND deleted_at IS NULL), $2) AS expected_cid) expected
                LEFT JOIN indexer_aid_post_projections p ON p.uri = $1 AND p.cid = expected.expected_cid`, [postUri, sourceCid ?? null]);
        const row = result.rows[0];
        return { sourceUri: postUri, ...(row?.expected_cid ? { sourceCid: row.expected_cid } : {}),
            ...(row?.cid && row.projected_at ? { state: 'projected' as const, projectedAt: row.projected_at.toISOString() }
                : { state: 'pending' as const, retryAfterSeconds: 5 }),
        };
    }
}
